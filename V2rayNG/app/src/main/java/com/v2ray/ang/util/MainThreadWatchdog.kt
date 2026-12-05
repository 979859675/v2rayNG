package com.v2ray.ang.util

import android.os.Handler
import android.os.Looper

/**
 * Catches the case where the main thread stops responding.
 *
 * A frozen UI is usually the last thing seen before the system kills the app for not answering,
 * and by then nothing in the app runs any more. A background thread therefore posts a heartbeat to
 * the main thread on a fixed interval; when a beat goes unanswered for long enough, the stacks of
 * every thread are written to disk while the process is still alive. That dump is what turns an
 * "app just closed" report into an answer.
 */
object MainThreadWatchdog {

    private const val INTERVAL_MS = 2_000L

    /**
     * How long one beat may stay unanswered. The system itself complains after 5 s for input and
     * 10 s for broadcasts, so this sits deliberately below those: the app should have its own
     * evidence before an ANR dialog or a kill appears.
     */
    private const val TIMEOUT_MS = 4_000L

    private const val COOLDOWN_MS = 30_000L

    @Volatile
    private var started = false

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /**
     * When the beat that is currently posted was sent, or 0 when the main thread has answered and
     * no beat is outstanding.
     */
    @Volatile
    private var beatSentAt = 0L

    @Volatile
    private var lastDumpAt = 0L

    fun start() {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
        }
        val thread = Thread(::runLoop, "crash-watchdog")
        thread.isDaemon = true
        thread.start()
    }

    private fun runLoop() {
        while (true) {
            try {
                Thread.sleep(INTERVAL_MS)
            } catch (ignored: InterruptedException) {
                return
            }

            val now = System.currentTimeMillis()
            val sentAt = beatSentAt
            if (sentAt == 0L) {
                // No beat outstanding: send one and note when it left.
                beatSentAt = now
                mainHandler.post { beatSentAt = 0L }
                continue
            }

            if (now - sentAt < TIMEOUT_MS) continue
            if (now - lastDumpAt < COOLDOWN_MS) continue

            lastDumpAt = now
            CrashLog.event("main thread has not answered for ${now - sentAt} ms, dumping stacks")
            CrashLog.recordThreadDump()
            CrashLog.flush()
            // Treat the beat as still outstanding so a frozen thread keeps being sampled no faster
            // than the cooldown allows, while the callback below clears it once things recover.
            beatSentAt = now
            mainHandler.post { beatSentAt = 0L }
        }
    }
}
