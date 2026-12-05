package com.v2ray.ang.util

import com.v2ray.ang.AppConfig
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Streams this process' logcat into [CrashLog] while the app runs.
 *
 * The in-app viewer asks logcat for a snapshot when it is opened, which is useless after a crash:
 * by the time the app is restarted, the buffer that held the interesting lines has been recycled.
 * Reading continuously and keeping the tail on disk means the evidence is already written before
 * the process dies, including for faults that leave no chance to run any code.
 *
 * One reader thread does nothing but read lines and append them, so the cost is small and the file
 * is bounded by [CrashLog].
 */
object LogcatMonitor {

    private const val RESTART_DELAY_MS = 1_000L

    @Volatile
    private var started = false

    @Volatile
    private var reader: Thread? = null

    /**
     * Starts the reader thread. Safe to call more than once; only the first call has an effect.
     */
    fun start() {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
        }
        val thread = Thread(::runLoop, "crash-logcat")
        thread.isDaemon = true
        thread.priority = Thread.MIN_PRIORITY
        reader = thread
        thread.start()
    }

    fun isRunning(): Boolean = reader?.isAlive == true

    private fun runLoop() {
        while (true) {
            val stream = try {
                openLogcat()
            } catch (error: Throwable) {
                CrashLog.event("logcat unavailable: ${error.javaClass.simpleName}: ${error.message}")
                return
            } ?: return

            try {
                pump(stream)
            } catch (ignored: Throwable) {
            } finally {
                try {
                    stream.process.destroy()
                } catch (ignored: Throwable) {
                }
            }

            CrashLog.event("logcat stream ended, restarting")
            try {
                Thread.sleep(RESTART_DELAY_MS)
            } catch (ignored: InterruptedException) {
                return
            }
        }
    }

    private class Stream(val process: java.lang.Process, val filtered: Boolean)

    private fun openLogcat(): Stream? {
        // `-v threadtime` keeps the pid, tid, level and tag on every line, so a report shows which
        // thread logged what without any reformatting.
        val narrowed = listOf(
            "logcat", "-v", "threadtime", "-b", "main", "-b", "system", "-b", "crash",
            "--pid=${android.os.Process.myPid()}"
        )
        startChecked(narrowed, filtered = false)?.let { return it }

        // Some vendor shells reject --pid even on recent releases. Reading everything and
        // filtering here is slower, but it still only keeps lines that belong to this app.
        CrashLog.event("logcat --pid rejected, falling back to a filtered stream")
        return startChecked(
            listOf("logcat", "-v", "threadtime", "-b", "main", "-b", "system", "-b", "crash"),
            filtered = true
        )
    }

    private fun startChecked(command: List<String>, filtered: Boolean): Stream? {
        return try {
            val builder = ProcessBuilder(command)
            builder.redirectErrorStream(true)
            val process = builder.start()
            // A rejected flag makes logcat exit almost immediately; give it a moment to fail.
            Thread.sleep(120)
            if (!process.isAlive) {
                val error = try {
                    BufferedReader(InputStreamReader(process.inputStream)).readText().trim()
                } catch (ignored: Throwable) {
                    ""
                }
                if (error.isNotEmpty()) {
                    CrashLog.event("logcat exited immediately: ${error.take(200)}")
                }
                null
            } else {
                Stream(process, filtered)
            }
        } catch (error: Throwable) {
            CrashLog.event("logcat start failed: ${error.javaClass.simpleName}: ${error.message}")
            null
        }
    }

    private fun pump(stream: Stream) {
        BufferedReader(InputStreamReader(stream.process.inputStream)).use { input ->
            var line = input.readLine()
            while (line != null) {
                if (!stream.filtered || belongsToUs(line)) {
                    CrashLog.appendRaw(line)
                }
                line = input.readLine()
            }
        }
    }

    /**
     * Keeps lines that mention this app: either from our pid, or from a platform tag talking about
     * our package, which is how ANR and kill notices appear.
     */
    private fun belongsToUs(line: String): Boolean {
        if (line.contains(AppConfig.ANG_PACKAGE)) return true
        // threadtime layout: `07-12 10:00:00.000  1234  1256 E Tag     : message`
        if (line.length < 18) return false
        val pid = line.substring(13, 18).trim()
        return pid == android.os.Process.myPid().toString()
    }
}
