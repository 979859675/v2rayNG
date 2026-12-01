package com.v2ray.ang.util

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.Log
import com.v2ray.ang.AppConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Persists crashes and the breadcrumbs leading to them under `filesDir/crash`.
 *
 * A Java crash is caught by the thread handler below. A native crash (the core, or a vendor
 * library) never reaches Java, so those entries are pulled from the system crash buffer on the
 * next launch instead. The foreground marker additionally reports a run that disappeared
 * without a Java exception at all.
 */
object CrashLogStore {
    private const val DIR_NAME = "crash"
    private const val FILE_NAME = "crashes.txt"
    private const val MARKER_FILE = "notified.txt"
    private const val LOCK_FILE = "write.lock"
    private const val TRACE_FILE = "trace.txt"
    private const val MAX_TRACE_LINES = 300
    /** Compact after this many appends instead of rewriting the file on every line. */
    private const val TRACE_COMPACT_EVERY = 200
    private const val FOREGROUND_FILE = "foreground.txt"
    private const val MAX_ENTRIES = 20
    private const val MAX_ENTRY_CHARS = 12_000
    private const val MAX_STACK_CHARS = 6_000
    private const val END = "=== end"
    private const val KIND_ABRUPT = "abrupt-exit"

    /** Appears in `logcat -s GoLog`, so breadcrumbs survive a native crash. */
    private const val CORE_TAG = "GoLog"

    @Volatile
    private var crashDir: File? = null

    @Volatile
    private var abruptExitReported = false

    @Volatile
    private var mainProcess = true

    @Volatile
    private var processLabel = "unknown"

    /** Application context, kept only so the exit probe can reach ActivityManager. */
    private var currentContext: Context? = null

    private val dirLock = Any()
    private val startedActivities = AtomicInteger(0)

    /** Single worker so trail lines stay in the order the app produced them. */
    private val traceExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "crash-trace").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }
    private const val TRACE_FLUSH_TIMEOUT_MS = 300L

    /** Appends since the last compaction; guarded by [dirLock]. */
    private var traceWriteCount = 0

    /** Must run in [Application.onCreate] so the handler exists before any screen is drawn. */
    fun install(application: Application) {
        if (crashDir != null) return
        val dir = File(application.filesDir, DIR_NAME)
        crashDir = dir

        // Every app process shares filesDir. Secondary processes (:daemon runs the VPN service,
        // :tasks runs ping workers) start while the UI is alive, so only the main process may
        // write or interpret the foreground marker. Otherwise a healthy session looks crashed.
        val processName = currentProcessName()
        val isMainProcess = isMainProcessName(processName, application.packageName)
        mainProcess = isMainProcess
        processLabel = processName ?: "unknown"
        currentContext = application.applicationContext
        if (isMainProcess) {
            reportAbruptExit(dir, processName == null)
        }

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // The failing thread dies right after this handler returns; write before delegating.
            appendTraceLine(dir, "${now()} [${processShortName()}] uncaught on ${thread.name}: ${error.javaClass.name}")
            record(dir, "uncaught", error, crashedProcess = true)
            flushTrace()
            previous?.uncaughtException(thread, error)
        }

        if (isMainProcess) application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                if (startedActivities.incrementAndGet() == 1) markForeground(dir)
            }

            override fun onActivityStopped(activity: Activity) {
                if (startedActivities.decrementAndGet() == 0) clearForeground(dir)
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })

        event("app start $processLabel ${Build.VERSION.RELEASE} (sdk ${Build.VERSION.SDK_INT})")
    }

    /** Marks a startup or lifecycle step, so the last line names the step that killed a process. */
    fun step(name: String) = event("step: $name")

    /**
     * Records what the app was doing. The line goes to logcat and, more importantly, to a
     * rolling file: logcat rotates and may even be unreadable for a native crash, so the file is
     * the only trail that survives the process.
     *
     * The file work happens on a dedicated thread. Three processes share one `write.lock`, so a
     * synchronous write here could park the main thread behind `:daemon` while the user is
     * tapping through the UI.
     */
    fun event(message: String) {
        runCatching { Log.println(Log.INFO, CORE_TAG, message) }
        queueTraceLine(message)
    }

    /**
     * Appends one already-timestamped line to the trail. Used for the crash handler, which must
     * flush before the process dies rather than waiting for the queue.
     */
    private fun appendTraceLine(dir: File, line: String) {
        runCatching {
            synchronized(dirLock) {
                withProcessLock(dir) {
                    traceWriteCount += 1
                    // Rewriting the whole file on every line is what made a 500-callback burst
                    // expensive. Append instead, then compact only when the file has grown well
                    // past the line cap.
                    dir.resolve(TRACE_FILE).appendText(line + "\n")
                    if (traceWriteCount >= TRACE_COMPACT_EVERY) {
                        traceWriteCount = 0
                        compactTraceFile(dir.resolve(TRACE_FILE))
                    }
                }
            }
        }
    }

    /** Keeps the newest [MAX_TRACE_LINES] lines; called rarely, never per write. */
    private fun compactTraceFile(file: File) {
        runCatching {
            if (!file.exists()) return
            val lines = file.readLines()
            if (lines.size <= MAX_TRACE_LINES) return
            file.writeText(lines.takeLast(MAX_TRACE_LINES).joinToString("\n") + "\n")
        }
    }

    /** Serializes trail writes off the calling thread; ordering is preserved by the single worker. */
    private fun queueTraceLine(message: String) {
        val dir = crashDir ?: return
        // Three processes append to this file; without a label their lines are indistinguishable
        // and a UI stall reads like a worker event.
        val line = "${now()} [${processShortName()}] $message"
        runCatching {
            traceExecutor.execute { appendTraceLine(dir, line) }
        }.onFailure {
            // A rejected task during shutdown must not lose the line silently.
            appendTraceLine(dir, line)
        }
    }

    /**
     * Blocks briefly so a dying process still gets its trail written. The latch is queued behind
     * every line already submitted, so it completes only once those are on disk.
     */
    internal fun flushTrace(timeoutMs: Long = TRACE_FLUSH_TIMEOUT_MS) {
        runCatching {
            val done = java.util.concurrent.CountDownLatch(1)
            traceExecutor.execute { done.countDown() }
            done.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    /** The tail of the activity trail, oldest first, for the Logcat screen. */
    fun readTrace(context: Context, maxLines: Int = 120): List<String> {
        val file = dirOf(context).resolve(TRACE_FILE)
        if (!file.exists()) return emptyList()
        val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
        return lines.takeLast(maxLines)
    }

    /** Records an exception that was caught; otherwise it would vanish in a release build. */
    fun record(context: Context, kind: String, error: Throwable) {
        record(dirOf(context), kind, error, crashedProcess = false)
    }

    /** Stored entries, newest first, one string per entry. */
    fun readEntries(context: Context): List<String> =
        readEntries(dirOf(context).resolve(FILE_NAME))

    /**
     * Native crashes never reach the Java handler, so read them from the system buffer. Only
     * lines that belong to this app or a fatal signal are kept.
     */
    fun readSystemCrashBuffer(packageName: String, maxLines: Int = 400): List<String> {
        val text = runCatching {
            val process = Runtime.getRuntime().exec(
                arrayOf("logcat", "-b", "crash", "-d", "-v", "time")
            )
            process.inputStream.bufferedReader().use { it.readLines() }
        }.getOrElse {
            // Older releases merge crash into the main buffer and reject "-b crash".
            runCatching {
                val process = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "time"))
                process.inputStream.bufferedReader().use { it.readLines() }
            }.getOrDefault(emptyList())
        }
        return selectCrashBufferLines(text, packageName).takeLast(maxLines).asReversed()
    }

    /** Drops every stored entry and the "already reported" marker. */
    fun clear(context: Context) {
        val dir = dirOf(context)
        synchronized(dirLock) {
            runCatching { dir.resolve(FILE_NAME).delete() }
            runCatching { dir.resolve(MARKER_FILE).delete() }
            runCatching { dir.resolve(TRACE_FILE).delete() }
            traceWriteCount = 0
        }
        abruptExitReported = false
    }

    /** True when the stored entries have changed since the last report. */
    fun hasUnreported(context: Context): Boolean {
        val dir = dirOf(context)
        synchronized(dirLock) {
            val file = dir.resolve(FILE_NAME)
            if (!file.exists()) return false
            val marker = runCatching { dir.resolve(MARKER_FILE).readText() }.getOrDefault("")
            return marker != fileState(file)
        }
    }

    /** Marks the current file state as reported; returns false if it already was. */
    fun markReported(context: Context): Boolean {
        val dir = dirOf(context)
        synchronized(dirLock) {
            val file = dir.resolve(FILE_NAME)
            if (!file.exists()) return false
            val state = fileState(file)
            return runCatching {
                dir.mkdirs()
                dir.resolve(MARKER_FILE).writeText(state)
                true
            }.getOrDefault(false)
        }
    }

    private fun dirOf(context: Context): File =
        crashDir ?: File(context.filesDir, DIR_NAME).also { crashDir = it }

    /**
     * The foreground marker only exists while an activity is started. Surviving a launch means
     * the previous run vanished without a Java exception: a native crash, or the system killing
     * the process. Both are worth reporting, since Java cannot log them.
     */
    private fun reportAbruptExit(dir: File, pidUnknown: Boolean) {
        val marker = dir.resolve(FOREGROUND_FILE)
        if (!marker.exists()) return
        val text = runCatching { marker.readText() }.getOrDefault("")
        runCatching { marker.delete() }
        val parsed = parseForegroundMarker(text)
        // The marker only proves the session vanished. Ask the platform why it died.
        val exit = ProcessExitProbe.latest(currentContext)
        val explanation = describeAbruptExit(parsed, pidUnknown, exit) ?: return
        abruptExitReported = true
        record(
            dir,
            KIND_ABRUPT,
            IllegalStateException(explanation),
            crashedProcess = true,
        )
    }

    private fun markForeground(dir: File) {
        runCatching {
            dir.mkdirs()
            // Only the main process reaches here, so the pid identifies the instance that died.
            dir.resolve(FOREGROUND_FILE).writeText("${android.os.Process.myPid()}\n${now()}")
        }
    }

    /** ":daemon", ":tasks", ":bg" or "main"; keeps each trail line short. */
    private fun processShortName(): String {
        val label = processLabel
        val colon = label.indexOf(':')
        return if (colon >= 0) label.substring(colon) else "main"
    }

    /** Best-effort current process name; null when the platform does not expose it. */
    internal fun currentProcessName(): String? = runCatching {
        // /proc/<pid>/cmdline is readable by the app on every supported release and needs no
        // version check; the platform helper is a fallback for odd vendors.
        val fromProc = File("/proc/${android.os.Process.myPid()}/cmdline")
            .readText()
            .trimEnd('\u0000')
            .takeIf { it.isNotEmpty() }
        fromProc ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()
        } else {
            null
        }
    }.getOrNull()

    private fun clearForeground(dir: File) {
        runCatching { dir.resolve(FOREGROUND_FILE).delete() }
    }

    /** Size plus the newest entry hash; a rewritten or truncated file changes at least one. */
    private fun fileState(file: File): String {
        val text = runCatching { file.readText() }.getOrDefault("")
        val newest = splitCrashEntries(text).lastOrNull().orEmpty()
        return "${text.length}:${newest.hashCode()}"
    }

    private fun readEntries(file: File): List<String> {
        if (!file.exists()) return emptyList()
        // The lock helper yields null when locking or reading fails; a missing log is not fatal.
        val text = withProcessLock(file.parentFile) { file.readText() }.orEmpty()
        return splitCrashEntries(text).asReversed()
    }

    /**
     * The VPN and worker processes write the same file as the UI, and `synchronized` only guards
     * one process. A file lock keeps a concurrent append from truncating another process's entry.
     */
    private fun <T> withProcessLock(dir: File, block: () -> T): T? = runCatching {
        dir.mkdirs()
        java.io.RandomAccessFile(dir.resolve(LOCK_FILE), "rw").use { lockFile ->
            val lock = lockFile.channel.lock()
            try {
                block()
            } finally {
                lock.release()
            }
        }
    }.getOrNull()

    private fun record(dir: File, kind: String, error: Throwable, crashedProcess: Boolean) {
        // Persist first: LogUtil reads MMKV, which is not initialized during an early startup crash.
        runCatching {
            val file = dir.resolve(FILE_NAME)
            synchronized(dirLock) {
                withProcessLock(dir) {
                    val entries = splitCrashEntries(if (file.exists()) file.readText() else "")
                    val next = (entries + formatEntry(kind, error, crashedProcess)).takeLast(MAX_ENTRIES)
                    file.writeText(next.joinToString("\n") + "\n")
                }
            }
        }
        runCatching { Log.e(CORE_TAG, "Crash recorded ($kind)", error) }
        runCatching { LogUtil.e(AppConfig.TAG, "Crash recorded ($kind)", error) }
    }

    private fun formatEntry(kind: String, error: Throwable, crashedProcess: Boolean): String =
        formatCrashEntry(
            kind = kind,
            error = error,
            crashedProcess = crashedProcess,
            time = now(),
            android = "${Build.VERSION.RELEASE} (sdk ${Build.VERSION.SDK_INT})",
            device = "${Build.MANUFACTURER} ${Build.MODEL}",
            maxStackChars = MAX_STACK_CHARS,
            maxEntryChars = MAX_ENTRY_CHARS,
        )

    private fun now(): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())

    /** True once when the previous launch ended abruptly; used to explain a silent restart. */
    fun consumedAbruptExit(): Boolean {
        if (!abruptExitReported) return false
        abruptExitReported = false
        return true
    }
}

/** Only the main process owns the UI; :daemon, :tasks and :bg start behind it. */
internal fun isMainProcessName(processName: String?, packageName: String): Boolean =
    processName == null || processName == packageName

/** What the foreground marker remembers about the session that wrote it. */
internal data class ForegroundMarker(val pid: Int?, val startedAt: String)

/**
 * Reads `"<pid>\n<date>"`. An older build wrote only the date, so a missing pid is valid and
 * simply means the session predates the format.
 */
internal fun parseForegroundMarker(text: String): ForegroundMarker {
    val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.isEmpty()) return ForegroundMarker(null, "")
    val firstAsPid = lines.first().toIntOrNull()
    val startedAt = if (firstAsPid == null) lines.first() else lines.getOrElse(1) { "" }
    return ForegroundMarker(firstAsPid, startedAt)
}

/**
 * The explanation shown for a session that never closed cleanly, or null when the marker
 * carries no usable time. Only the main process reaches this code, so the session really was
 * the UI and it really did disappear.
 */
internal fun describeAbruptExit(
    marker: ForegroundMarker,
    pidUnknown: Boolean,
    exit: ProcessExit? = null,
): String? {
    if (marker.startedAt.isEmpty()) return null
    val opening = when {
        pidUnknown -> "The previous session never recorded how it ended."
        marker.pid == null || marker.pid <= 0 ->
            "Last session started at ${marker.startedAt} and never returned to the\nbackground."
        else -> "Last session started at ${marker.startedAt} in pid ${marker.pid} and never\n" +
            "returned to the background."
    }
    if (exit == null) {
        // Android 10 and older have no exit history; say so instead of guessing.
        return "$opening No Java exception was caught, and this Android version does not\n" +
            "report the kill reason."
    }
    val reason = "${exit.label} (${ProcessExitProbe.reasonHint(exit.label)})"
    val memory = exit.rssBytes.takeIf { it > 0 }?.let { "\nRSS at death: ${it / (1024 * 1024)} MB." }.orEmpty()
    val detail = exit.description?.let { "\nSystem said: $it" }.orEmpty()
    return "$opening No Java exception was caught. The system recorded:\n$reason$detail$memory"
}

/** One stored entry; the trailing marker lets the next write split the file without parsing it. */
internal fun formatCrashEntry(
    kind: String,
    error: Throwable,
    crashedProcess: Boolean,
    time: String,
    android: String,
    device: String,
    maxStackChars: Int = 6_000,
    maxEntryChars: Int = 12_000,
): String = buildString {
    append("=== crash").append("\n")
    append("kind: ").append(kind).append("\n")
    append("time: ").append(time).append("\n")
    append("fatal: ").append(crashedProcess).append("\n")
    append("android: ").append(android).append("\n")
    append("device: ").append(device).append("\n")
    append("\n").append(error.stackTraceToString().take(maxStackChars)).append("\n")
    append("=== end")
}.let { if (it.length <= maxEntryChars) it else it.take(maxEntryChars - "=== end".length - 1).trimEnd() + "\n=== end" }

/**
 * Splits the stored file into entries. Each entry keeps its own `=== end` line, so a record
 * truncated mid-stack is returned as written instead of swallowing the entry after it.
 */
internal fun splitCrashEntries(text: String): List<String> {
    val entries = mutableListOf<String>()
    val current = StringBuilder()
    text.lineSequence().forEach { line ->
        if (line.isEmpty() && current.isEmpty()) return@forEach
        current.append(line).append('\n')
        if (line == "=== end") {
            entries += current.trimEnd('\n').toString()
            current.clear()
        }
    }
    // A write cut off before its terminator is still kept; losing it would hide the crash.
    val tail = current.trimEnd('\n').toString()
    if (tail.isNotBlank()) entries += tail
    return entries
}

/**
 * Keeps the blocks that describe this app crashing: either a native tombstone
 * (`*** *** ***` dump with our package) or the Java `FATAL EXCEPTION` report. Blocks from
 * other apps are dropped so the log stays readable.
 */
internal fun selectCrashBufferLines(lines: List<String>, packageName: String): List<String> {
    val blocks = mutableListOf<MutableList<String>>()
    var current: MutableList<String>? = null
    lines.forEach { line ->
        val startsBlock = line.contains("*** *** ***") ||
            line.contains("Fatal signal") ||
            line.contains("FATAL EXCEPTION") ||
            line.startsWith("--------- beginning")
        if (startsBlock) {
            current = mutableListOf<String>().also { blocks += it }
        }
        current?.add(line) ?: run {
            // Leading lines before the first marker are still worth keeping when they name us.
            if (line.contains(packageName)) {
                current = mutableListOf(line).also { blocks += it }
            }
        }
    }
    return blocks
        .filter { block -> block.any { it.contains(packageName) } }
        .flatten()
}
