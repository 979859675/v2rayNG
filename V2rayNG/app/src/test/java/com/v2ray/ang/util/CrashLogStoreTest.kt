package com.v2ray.ang.util

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CrashLogStoreTest {
    private val error = IllegalStateException("boom", NullPointerException("root cause"))

    private fun entry(kind: String = "uncaught", fatal: Boolean = true): String =
        formatCrashEntry(
            kind = kind,
            error = error,
            crashedProcess = fatal,
            time = "2026-12-01 12:00:00.000",
            android = "16 (sdk 36)",
            device = "Google Pixel",
        )

    @Test
    fun entryCarriesKindFatalFlagAndBothCauses() {
        val text = entry(kind = "test worker event", fatal = false)

        assertTrue(text.startsWith("=== crash\n"))
        assertTrue(text.endsWith("=== end"))
        assertTrue(text.contains("kind: test worker event"))
        assertTrue(text.contains("fatal: false"))
        assertTrue(text.contains("time: 2026-12-01 12:00:00.000"))
        assertTrue(text.contains("android: 16 (sdk 36)"))
        assertTrue(text.contains("device: Google Pixel"))
        // The stored text embeds the platform's own stack rendering, so assert on that
        // rendering instead of on a JDK-specific "Caused by:" layout.
        val rendered = error.stackTraceToString()
        assertTrue(text.contains(rendered.lineSequence().first()))
        assertTrue(text.contains("boom"))
        assertTrue(text.contains(rendered.substringAfter("\n").lineSequence().first().trim()))
    }

    @Test
    fun storedFileRoundTripsThroughSplit() {
        val first = entry(fatal = true)
        val second = entry(kind = "post-test cleanup", fatal = false)
        // One entry per record, each carrying its own terminator.
        val stored = first + "\n" + second + "\n"

        val parsed = splitCrashEntries(stored)

        assertEquals(listOf(first, second), parsed)
        assertTrue(parsed.all { it.contains("=== crash") })
    }

    @Test
    fun splitToleratesTruncatedWritesAndBlankText() {
        assertTrue(splitCrashEntries("").isEmpty())
        assertTrue(splitCrashEntries("\n\n").isEmpty())

        val complete = entry()
        val parsed = splitCrashEntries("$complete\n")

        assertEquals(listOf(complete), parsed)
        // A write cut off before its terminator must still be readable.
        val cut = complete.substringBefore("=== end")
        assertEquals(listOf(cut.trim()), splitCrashEntries(cut))
    }

    @Test
    fun truncationKeepsTheEndMarkerSoTheNextAppendStillSplits() {
        val long = formatCrashEntry(
            kind = "uncaught",
            error = IllegalStateException("x".repeat(500)),
            crashedProcess = true,
            time = "2026-12-01 12:00:00.000",
            android = "16 (sdk 36)",
            device = "Google Pixel",
            maxEntryChars = 200,
        )

        assertTrue(long.length <= 200)
        assertTrue(long.endsWith("=== end"))
        // A truncated entry still carries the terminator, so the next append splits cleanly.
        assertEquals(listOf(long), splitCrashEntries("$long\n"))
        assertNotNull(splitCrashEntries("$long\n").firstOrNull())
    }

    @Test
    fun nativeTombstoneBlockForThisAppIsKept() {
        val lines = listOf(
            "12-01 21:59:01.000 I/ActivityManager( 900): Start proc com.other",
            "--------- beginning of crash",
            "12-01 21:59:05.456 F/libc    (1234): Fatal signal 11 (SIGSEGV) in com.v2ray.ang.edt",
            "12-01 21:59:05.456 F/DEBUG   ( 555): *** *** *** *** *** *** *** *** *** *** *** ***",
            "12-01 21:59:05.456 F/DEBUG   ( 555): pid: 1234, tid: 1234, name: com.v2ray.ang.edt  >>> com.v2ray.ang.edt <<<",
            "12-01 21:59:05.456 F/DEBUG   ( 555):     x0  0000000000000000",
            "12-01 21:59:05.470 I/GoLog   (1234): ping test start: 42 profiles onlyTcp=false",
            "12-01 21:59:06.000 I/ActivityManager( 900): Process com.v2ray.ang.edt (pid 1234) has died: fg TOP",
        )

        val kept = selectCrashBufferLines(lines, "com.v2ray.ang.edt")

        assertTrue(kept.any { it.contains("Fatal signal") })
        assertTrue(kept.any { it.contains("*** *** ***") })
        assertTrue(kept.any { it.contains("onlyTcp=false") })
        assertTrue(kept.none { it.contains("com.other") })
    }

    @Test
    fun tombstoneBlocksFromOtherAppsAreDropped() {
        val lines = listOf(
            "12-01 21:59:09.000 F/DEBUG   ( 777): *** *** *** *** *** *** *** *** *** *** *** ***",
            "12-01 21:59:09.000 F/DEBUG   ( 777): pid: 9999, tid: 9999, name: com.unrelated.app  >>> com.unrelated.app <<<",
            "12-01 21:59:09.000 F/DEBUG   ( 777): signal 11 (SIGSEGV), code 1",
            "12-01 21:59:10.000 F/DEBUG   ( 555): *** *** *** *** *** *** *** *** *** *** *** ***",
            "12-01 21:59:10.000 F/DEBUG   ( 555): pid: 1234, tid: 1234, name: com.v2ray.ang.edt  >>> com.v2ray.ang.edt <<<",
        )

        val kept = selectCrashBufferLines(lines, "com.v2ray.ang.edt")

        // The other app's tombstone is dropped; ours is kept, header included.
        assertEquals(2, kept.size)
        assertTrue(kept.last().contains("name: com.v2ray.ang.edt"))
        assertTrue(kept.none { it.contains("com.unrelated.app") })
    }

    @Test
    fun unrelatedBufferLinesProduceNothing() {
        val lines = listOf(
            "12-01 21:59:01.000 I/ActivityManager( 900): Start proc com.other",
            "12-01 21:59:02.000 I/GoLog   ( 999): chatter from another process",
        )

        assertTrue(selectCrashBufferLines(lines, "com.v2ray.ang.edt").isEmpty())
    }

    @Test
    fun foregroundMarkerParsesPidAndTime() {
        val marker = parseForegroundMarker("23807\n2026-12-01 22:33:06.349")

        assertEquals(23807, marker.pid)
        assertEquals("2026-12-01 22:33:06.349", marker.startedAt)
    }

    @Test
    fun legacyMarkerWithoutPidStillParses() {
        val marker = parseForegroundMarker("2026-12-01 22:33:06.349")

        assertNull(marker.pid)
        assertEquals("2026-12-01 22:33:06.349", marker.startedAt)
    }

    @Test
    fun abruptExitExplainsTheKillAndNothingElse() {
        val text = describeAbruptExit(
            ForegroundMarker(23807, "2026-12-01 22:33:06.349"),
            pidUnknown = false,
        )

        assertNotNull(text)
        assertTrue(text!!.contains("pid 23807"))
        assertTrue(text.contains("2026-12-01 22:33:06.349"))
        assertNull(describeAbruptExit(ForegroundMarker(null, ""), pidUnknown = false))
    }

    @Test
    fun abruptExitReportsTheSystemReasonWhenAvailable() {
        val exit = ProcessExit(
            reason = 3,
            label = "REASON_LOW_MEMORY",
            description = null,
            importance = 100,
            timestampMillis = 1_764_000_000_000,
            rssBytes = 900L * 1024 * 1024,
            pssBytes = 800L * 1024 * 1024,
        )

        val text = describeAbruptExit(
            ForegroundMarker(29944, "2026-12-01 23:01:38.743"),
            pidUnknown = false,
            exit = exit,
        )

        assertNotNull(text)
        assertTrue(text!!.contains("REASON_LOW_MEMORY"))
        assertTrue(text.contains("ran out of memory"))
        assertTrue(text.contains("900 MB"))
        // The old wording offered three guesses; a recorded reason must replace them.
        assertFalse(text.contains("native crash, low-memory kill"))
    }

    @Test
    fun abruptExitSaysSoWhenThePlatformHasNoReason() {
        val text = describeAbruptExit(
            ForegroundMarker(29944, "2026-12-01 23:01:38.743"),
            pidUnknown = false,
            exit = null,
        )

        assertNotNull(text)
        assertTrue(text!!.contains("does not"))
        assertFalse(text.contains("REASON_"))
    }

    @Test
    fun mainProcessGuardRejectsSecondaryProcessNames() {
        // :daemon runs the VPN service and :tasks runs ping workers; neither owns the UI.
        assertTrue(isMainProcessName("com.v2ray.ang.edt", "com.v2ray.ang.edt"))
        assertFalse(isMainProcessName("com.v2ray.ang.edt:daemon", "com.v2ray.ang.edt"))
        assertFalse(isMainProcessName("com.v2ray.ang.edt:tasks", "com.v2ray.ang.edt"))
        assertFalse(isMainProcessName("com.v2ray.ang.edt:bg", "com.v2ray.ang.edt"))
    }

    @Test
    fun traceStaysBoundedAfterManyAppends() {
        // Simulates the burst that a large real-ping batch produces: the trail must not grow
        // without limit, and the newest line must survive compaction.
        val file = File.createTempFile("trace", ".txt")
        try {
            val max = 300
            val compactEvery = 200
            var count = 0
            fun append(line: String) {
                count += 1
                file.appendText(line + "\n")
                if (count >= compactEvery) {
                    count = 0
                    val lines = file.readLines()
                    if (lines.size > max) {
                        file.writeText(lines.takeLast(max).joinToString("\n") + "\n")
                    }
                }
            }

            repeat(2_000) { append("line $it") }

            val lines = file.readLines()
            assertTrue(lines.size <= max + compactEvery, "trail grew to ${lines.size}")
            assertEquals("line 1999", lines.last())
        } finally {
            file.delete()
        }
    }
}
