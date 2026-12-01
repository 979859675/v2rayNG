package com.v2ray.ang.util

import android.content.Context
import android.os.Build
import com.v2ray.ang.AppConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Appends handled and unhandled crashes to a file under `filesDir/crash`.
 *
 * logcat is a process-lifetime ring buffer, so a crash that kills the app leaves little behind
 * for the Logcat screen or `adb logcat` to show. These entries survive the process so a user can
 * share exactly what happened.
 */
object CrashLogStore {
    private const val DIR_NAME = "crash"
    private const val FILE_NAME = "crashes.txt"
    private const val MAX_ENTRIES = 20
    private const val MAX_ENTRY_CHARS = 12_000
    private const val MAX_STACK_CHARS = 6_000
    private const val END = "=== end"
    private const val MARKER_FILE = "notified.txt"

    @Volatile
    private var crashDir: File? = null

    private val dirLock = Any()

    /** Must run in [Application.onCreate] so the handler exists before any screen is drawn. */
    fun install(context: Context) {
        if (crashDir != null) return
        val dir = File(context.filesDir, DIR_NAME)
        crashDir = dir
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // The failing thread dies right after this handler returns; write before delegating.
            record(dir, "uncaught", error, crashedProcess = true)
            previous?.uncaughtException(thread, error)
        }
    }

    /** Records an exception that was caught; otherwise it would vanish in a release build. */
    fun record(context: Context, kind: String, error: Throwable) {
        record(crashDir ?: File(context.filesDir, DIR_NAME).also { crashDir = it }, kind, error, false)
    }

    /** Stored entries, newest first, one string per entry. */
    fun readEntries(context: Context): List<String> {
        val dir = crashDir ?: File(context.filesDir, DIR_NAME).also { crashDir = it }
        return readEntries(dir.resolve(FILE_NAME))
    }

    /** Drops every stored entry and the "already reported" marker. */
    fun clear(context: Context) {
        val dir = crashDir ?: File(context.filesDir, DIR_NAME).also { crashDir = it }
        synchronized(dirLock) {
            runCatching { dir.resolve(FILE_NAME).delete() }
            runCatching { dir.resolve(MARKER_FILE).delete() }
        }
    }

    /** True when the stored entries have changed since the last report. */
    fun hasUnreported(context: Context): Boolean {
        val dir = crashDir ?: File(context.filesDir, DIR_NAME).also { crashDir = it }
        synchronized(dirLock) {
            val file = dir.resolve(FILE_NAME)
            if (!file.exists()) return false
            val marker = runCatching { dir.resolve(MARKER_FILE).readText() }.getOrDefault("")
            // Remember the newest entry itself; a truncated or replaced file changes this too.
            return marker != fileState(file)
        }
    }

    /** Marks the current file state as reported; returns false if it already was. */
    fun markReported(context: Context): Boolean {
        val dir = crashDir ?: File(context.filesDir, DIR_NAME).also { crashDir = it }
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

    /** Size plus the newest entry hash; a rewritten or truncated file changes at least one. */
    private fun fileState(file: File): String {
        val text = runCatching { file.readText() }.getOrDefault("")
        val newest = splitCrashEntries(text).lastOrNull().orEmpty()
        return "${text.length}:${newest.hashCode()}"
    }

    private fun readEntries(file: File): List<String> {
        if (!file.exists()) return emptyList()
        return splitCrashEntries(runCatching { file.readText() }.getOrDefault("")).asReversed()
    }

    private fun record(dir: File, kind: String, error: Throwable, crashedProcess: Boolean) {
        // Persist first: LogUtil reads MMKV, which is not initialized during an early startup crash.
        runCatching {
            val file = dir.resolve(FILE_NAME)
            synchronized(dirLock) {
                dir.mkdirs()
                val entries = splitCrashEntries(if (file.exists()) file.readText() else "")
                val next = (entries + formatEntry(kind, error, crashedProcess)).takeLast(MAX_ENTRIES)
                file.writeText(next.joinToString("\n") + "\n")
            }
        }
        runCatching { LogUtil.e(AppConfig.TAG, "Crash recorded ($kind)", error) }
    }

    private fun formatEntry(kind: String, error: Throwable, crashedProcess: Boolean): String =
        formatCrashEntry(
            kind = kind,
            error = error,
            crashedProcess = crashedProcess,
            time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date()),
            android = "${Build.VERSION.RELEASE} (sdk ${Build.VERSION.SDK_INT})",
            device = "${Build.MANUFACTURER} ${Build.MODEL}",
            maxStackChars = MAX_STACK_CHARS,
            maxEntryChars = MAX_ENTRY_CHARS,
        )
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
