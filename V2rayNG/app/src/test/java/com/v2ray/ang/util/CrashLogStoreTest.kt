package com.v2ray.ang.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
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
}
