package com.v2ray.ang.util

import android.content.Context
import android.os.Build
import android.os.Process
import android.system.Os
import android.system.OsConstants
import com.v2ray.ang.BuildConfig
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Continuous on-disk record of what the app was doing.
 *
 * The process can disappear for reasons that never run a handler: a native fault inside the Xray
 * core, a low-memory kill, or the system stopping it outright. A log that is only written when
 * something fails is empty in exactly those cases, which is why the earlier attempts caught
 * nothing. Every process therefore appends to its own session file from the moment it starts, and
 * the tail of that file is attached to the report produced for the next unexpected exit.
 */
object CrashLog {

    private const val DIR_NAME = "crash"
    private const val REPORT_DIR_NAME = "reports"
    private const val SESSION_PREFIX = "session-"
    private const val SESSION_SUFFIX = ".log"
    private const val MARKER_LAST_HARVEST = ".last-harvest"
    private const val MARKER_LAST_CAPTURED = ".last-captured"

    private const val MAX_SESSION_BYTES = 4L * 1024L * 1024L
    private const val TRIM_TO_BYTES = 1536
    private const val MAX_REPORTS = 20
    private const val MAX_REPORT_CHARS = 512 * 1024

    private val lock = Any()
    private val stampClock = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private val fileClock = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)

    @Volatile
    private var root: File? = null

    @Volatile
    private var reportRoot: File? = null

    @Volatile
    private var session: File? = null

    private var writer: BufferedWriter? = null
    private var trimNoted = false

    /**
     * Starts the session file for the current process. Safe to call more than once.
     */
    /**
     * Set when setup failed, so the reason can be shown instead of an empty screen.
     */
    @Volatile
    var failureReason: String? = null
        private set

    fun install(context: Context) {
        synchronized(lock) {
            if (writer != null) return
            val appContext = context.applicationContext ?: context
            try {
                val base = File(appContext.filesDir, DIR_NAME)
                if (!base.exists() && !base.mkdirs()) {
                    failureReason = "could not create ${base.absolutePath}"
                    return
                }
                val reports = File(base, REPORT_DIR_NAME)
                if (!reports.exists() && !reports.mkdirs()) {
                    failureReason = "could not create ${reports.absolutePath}"
                    return
                }
                root = base
                reportRoot = reports
                pruneReportsLocked(reports)

                val file = File(base, sessionNameLocked())
                session = file
                openLocked(file)
                if (writer == null) {
                    failureReason = "could not open ${file.absolutePath}"
                    return
                }
                appendLocked(banner(appContext))
                appendLocked("#SESSION start")
            } catch (error: Throwable) {
                // Swallowing this silently is what made the screen look empty with no clue why.
                failureReason = "${error.javaClass.simpleName}: ${error.message}"
                writer = null
            }
        }
    }

    val isReady: Boolean
        get() = synchronized(lock) { writer != null }

    fun directoryPath(): String = root?.absolutePath ?: "not initialised"

    fun sessionFileName(): String? = session?.name

    fun sessionSizeBytes(): Long = session?.length() ?: 0L

    /**
     * Every session file present, whether its process is still running or not. Used only by the
     * diagnostics line, which must show files that exist rather than files that are collectable.
     */
    fun allSessionFiles(): List<File> {
        val base = root ?: return emptyList()
        return (base.listFiles() ?: emptyArray())
            .filter { it.isFile && it.name.startsWith(SESSION_PREFIX) && it.name.endsWith(SESSION_SUFFIX) }
    }

    /**
     * Appends a raw line exactly as captured, used for logcat output which already carries its
     * own timestamp and level.
     */
    fun appendRaw(line: String) {
        synchronized(lock) {
            if (writer == null) return
            appendLocked(line)
            guardSizeLocked()
        }
    }

    /**
     * Appends a line stamped with the current time, used for events the app reports itself.
     */
    fun event(message: String) {
        synchronized(lock) {
            if (writer == null) return
            appendLocked("${stampClock.format(Date())} $message")
            guardSizeLocked()
        }
    }

    /**
     * Appends a throwable with its full stack trace.
     */
    fun record(prefix: String, throwable: Throwable) {
        synchronized(lock) {
            if (writer == null) return
            appendLocked("${stampClock.format(Date())} $prefix: ${throwable.javaClass.name}: ${throwable.message}")
            throwable.stackTrace.forEach { appendLocked("    at $it") }
            var cause = throwable.cause
            var depth = 0
            while (cause != null && depth < 5) {
                appendLocked("  caused by ${cause.javaClass.name}: ${cause.message}")
                cause.stackTrace.take(20).forEach { appendLocked("    at $it") }
                cause = cause.cause
                depth++
            }
            guardSizeLocked()
        }
    }

    /**
     * Appends the stacks of every live thread, used when the main thread stops answering.
     */
    fun recordThreadDump() {
        val stacks = Thread.getAllStackTraces()
        synchronized(lock) {
            if (writer == null) return
            appendLocked("${stampClock.format(Date())} thread dump (${stacks.size} threads)")
            stacks.entries.sortedBy { it.key.name }.forEach { (thread, stack) ->
                appendLocked("  \"${thread.name}\" state=${thread.state} priority=${thread.priority}")
                stack.take(40).forEach { appendLocked("    at $it") }
            }
            guardSizeLocked()
        }
    }

    /**
     * Flushes whatever is buffered so that it survives the process going away.
     */
    fun flush() {
        synchronized(lock) {
            try {
                writer?.flush()
            } catch (ignored: Throwable) {
            }
        }
    }

    /**
     * Writes the buffered lines out and closes the session file.
     */
    fun close() {
        synchronized(lock) {
            try {
                writer?.flush()
                writer?.close()
            } catch (ignored: Throwable) {
            }
            writer = null
        }
    }

    /**
     * Session files left behind by processes that are no longer running, newest first.
     *
     * The app runs several processes at once (`:daemon`, `:tasks`, `:bg`), and a file belonging to
     * one of those must never be mistaken for the remains of a dead one: doing so would delete a
     * live log and invent a crash at the same time. Liveness is therefore checked against the
     * kernel rather than against this process' own pid.
     */
    fun staleSessions(): List<File> {
        val base = root ?: return emptyList()
        val current = session?.name
        val inDir = base.listFiles() ?: return emptyList()
        return inDir
            .filter { it.isFile && it.name.startsWith(SESSION_PREFIX) && it.name.endsWith(SESSION_SUFFIX) }
            .filter { it.name != current }
            .filter { !isProcessAlive(pidOfSession(it)) }
            .sortedByDescending { it.lastModified() }
    }

    /**
     * True while a process with this id still exists. `/proc/<pid>` is present for as long as the
     * kernel keeps the task, which is exactly the condition needed here.
     */
    internal fun isProcessAlive(pid: Int): Boolean {
        if (pid <= 0) return false
        return try {
            if (!File("/proc/$pid").exists()) return false
            // A dead process can linger in /proc as a zombie while its parent has not reaped it,
            // and a logged crash of a service process (":tasks") is exactly where that happens.
            // Reading the state letter is the difference between collecting that log and leaving
            // it on disk forever.
            val stat = File("/proc/$pid/stat").readText()
            // Format: "pid (comm) S ..." - comm may contain spaces and parentheses, so the state
            // is taken from after the last ')'.
            val stateIndex = stat.lastIndexOf(')') + 2
            if (stateIndex <= 0 || stateIndex >= stat.length) return true
            stat[stateIndex] != 'Z'
        } catch (ignored: Throwable) {
            false
        }
    }

    internal fun pidOfSession(file: File): Int =
        file.name.removePrefix(SESSION_PREFIX).substringBefore('-').toIntOrNull() ?: -1

    /**
     * The last [maxLines] lines of a session file.
     */
    fun tailOf(file: File, maxLines: Int): String {
        val keep = ArrayDeque<String>()
        try {
            file.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    if (keep.size >= maxLines) keep.removeFirst()
                    keep.addLast(line)
                }
            }
        } catch (ignored: Throwable) {
            return ""
        }
        return keep.joinToString("\n")
    }

    /**
     * Writes a report and returns the file that now holds it.
     *
     * [kind] only prefixes the file name so the list stays readable; the body is stored as given.
     */
    fun writeReport(kind: String, body: String): File? {
        val dir = reportRoot ?: return null
        val trimmed = if (body.length > MAX_REPORT_CHARS) {
            "# report truncated to the last $MAX_REPORT_CHARS characters\n" +
                body.substring(body.length - MAX_REPORT_CHARS)
        } else {
            body
        }
        synchronized(lock) {
            var candidate = File(dir, "${fileClock.format(Date())}-$kind.txt")
            var index = 1
            while (candidate.exists()) {
                candidate = File(dir, "${fileClock.format(Date())}-$kind-$index.txt")
                index++
            }
            return try {
                candidate.writeText(trimmed, Charsets.UTF_8)
                pruneReportsLocked(dir)
                candidate
            } catch (ignored: Throwable) {
                null
            }
        }
    }

    /**
     * Reports ordered newest first.
     */
    fun listReports(): List<File> {
        val dir = reportRoot ?: return emptyList()
        return (dir.listFiles() ?: emptyArray())
            .filter { it.isFile }
            .sortedByDescending { it.lastModified() }
    }

    fun deleteReports() {
        val dir = reportRoot ?: return
        synchronized(lock) {
            dir.listFiles()?.forEach { it.delete() }
        }
    }

    /**
     * Timestamp of the newest exit the platform was already asked about.
     */
    fun lastHarvest(): Long = readMarker(MARKER_LAST_HARVEST)

    fun markHarvest(timestamp: Long) {
        writeMarker(MARKER_LAST_HARVEST, timestamp)
    }

    /**
     * Timestamp of the newest failure this process already wrote a report for.
     */
    fun lastCaptured(): Long = readMarker(MARKER_LAST_CAPTURED)

    fun markCaptured(timestamp: Long) {
        writeMarker(MARKER_LAST_CAPTURED, timestamp)
    }

    /**
     * The header written at the top of every report: enough context to rule out the usual causes
     * without asking the user anything.
     */
    fun deviceHeader(context: Context): String = banner(context.applicationContext ?: context)

    private fun banner(context: Context): String {
        val pageSize = try {
            Os.sysconf(OsConstants._SC_PAGESIZE).toString()
        } catch (ignored: Throwable) {
            "unknown"
        }
        val abis = Build.SUPPORTED_ABIS.joinToString(",")
        return buildString {
            appendLine("# APP ${BuildConfig.APPLICATION_ID} ${BuildConfig.VERSION_NAME}")
            appendLine("# DEVICE ${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("# ABI $abis")
            appendLine("# PAGE_SIZE $pageSize")
            appendLine("# PROCESS ${currentProcessName()} pid=${Process.myPid()}")
            appendLine("# STARTED ${stampClock.format(Date())}")
        }
    }

    private fun readMarker(name: String): Long {
        val file = root?.let { File(it, name) } ?: return 0L
        return try {
            file.readText().trim().toLongOrNull() ?: 0L
        } catch (ignored: Throwable) {
            0L
        }
    }

    private fun writeMarker(name: String, value: Long) {
        val file = root?.let { File(it, name) } ?: return
        try {
            file.writeText(value.toString())
        } catch (ignored: Throwable) {
        }
    }

    private fun sessionNameLocked(): String {
        val proc = currentProcessName().map { if (it.isLetterOrDigit() || it == '.' || it == '_') it else '_' }
            .joinToString("")
            .takeLast(40)
        return "$SESSION_PREFIX${Process.myPid()}-$proc$SESSION_SUFFIX"
    }

    private fun openLocked(file: File) {
        writer = try {
            // A small buffer with a flush after every line is deliberate. A native fault runs no
            // Java code at all, so anything still buffered when the process dies is lost. The
            // write rate is one line per log entry, which is cheap enough to pay for durability.
            BufferedWriter(OutputStreamWriter(FileOutputStream(file, true), Charsets.UTF_8), 256)
        } catch (ignored: Throwable) {
            null
        }
    }

    private fun appendLocked(line: String) {
        val out = writer ?: return
        try {
            out.append(line)
            out.newLine()
            // Never leave a line in the buffer: the process may be gone a millisecond from now.
            out.flush()
        } catch (ignored: Throwable) {
        }
    }

    private fun guardSizeLocked() {
        val file = session ?: return
        if (file.length() <= MAX_SESSION_BYTES) return
        // Bound the file without losing the recent past: keep the tail, drop the head.
        //
        // This runs under memory pressure by definition - a runaway log means something is
        // looping - so it never loads the file: it streams the last chunk into a fixed buffer.
        try {
            writer?.flush()
            writer?.close()
        } catch (ignored: Throwable) {
        }
        writer = null
        val keep = StringBuilder(TRIM_TO_BYTES)
        try {
            RandomAccessFile(file, "r").use { raf ->
                val length = raf.length()
                val start = (length - TRIM_TO_BYTES).coerceAtLeast(0L)
                raf.seek(start)
                val buffer = ByteArray(8 * 1024)
                var read = raf.read(buffer)
                while (read > 0) {
                    keep.append(String(buffer, 0, read, Charsets.UTF_8))
                    read = raf.read(buffer)
                }
            }
        } catch (ignored: Throwable) {
        }
        // Drop the first, possibly partial, line.
        val firstBreak = keep.indexOf("\n")
        val body = if (firstBreak in 0 until keep.length) keep.substring(firstBreak + 1) else keep.toString()
        try {
            file.writeText(body, Charsets.UTF_8)
        } catch (ignored: Throwable) {
        }
        openLocked(file)
        if (!trimNoted) {
            trimNoted = true
            appendLocked("# (older entries were dropped to bound the file size)")
        }
    }

    private fun pruneReportsLocked(dir: File) {
        val files = (dir.listFiles() ?: emptyArray())
            .filter { it.isFile }
            .sortedByDescending { it.lastModified() }
        files.drop(MAX_REPORTS).forEach { it.delete() }
    }
}

/**
 * The name of the process this code is running in, including the `:tasks` and `:bg` suffixes.
 *
 * Reports are far easier to read when they say which process died, and a crash inside the test
 * process must not be mistaken for one in the UI process.
 */
internal fun currentProcessName(): String {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        try {
            // ActivityThread is hidden API but reading the name is not restricted, and it is the
            // only source that works before the Application object exists.
            val name = Class.forName("android.app.ActivityThread")
                .getMethod("currentProcessName")
                .invoke(null) as? String
            if (!name.isNullOrEmpty()) return name
        } catch (ignored: Throwable) {
        }
    }
    return try {
        File("/proc/self/cmdline").readText().trim('\u0000', '\n', ' ')
            .ifEmpty { "unknown" }
    } catch (ignored: Throwable) {
        "unknown"
    }
}
