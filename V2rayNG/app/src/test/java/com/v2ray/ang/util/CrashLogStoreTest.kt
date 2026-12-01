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
        assertTrue(text.contains("IllegalStateException: boom"))
        assertTrue(text.contains("Caused by: java.lang.NullPointerException: root cause"))
    }

    @Test
    fun storedFileRoundTripsThroughSplit() {
        val first = entry(fatal = true)
        val second = entry(kind = "post-test cleanup", fatal = false)
        val stored = first + "=== end\n" + second + "=== end\n"

        val parsed = splitCrashEntries(stored)

        assertEquals(2, parsed.size)
        assertEquals(first, parsed[0])
        assertEquals(second, parsed[1])
        assertTrue(parsed.all { it.contains("=== crash") })
    }

    @Test
    fun splitToleratesTruncatedWritesAndBlankText() {
        assertTrue(splitCrashEntries("").isEmpty())
        assertTrue(splitCrashEntries("\n\n").isEmpty())

        val complete = entry()
        val parsed = splitCrashEntries(complete)

        assertEquals(listOf(complete), parsed)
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

        assertEquals(200, long.length)
        assertTrue(long.endsWith("=== end"))
        assertEquals(1, splitCrashEntries("$long=== end\n").size)
        assertNotNull(splitCrashEntries("$long=== end\n").firstOrNull())
    }
}
