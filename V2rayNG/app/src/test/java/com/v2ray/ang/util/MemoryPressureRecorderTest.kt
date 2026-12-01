package com.v2ray.ang.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MemoryPressureRecorderTest {

    @Test
    fun backgroundingTheUiIsNotPressure() {
        // TRIM_MEMORY_UI_HIDDEN fires on every app switch; recording it would bury the trail.
        assertNull(MemoryPressureRecorder.trimLevelName(MemoryPressureRecorder.TRIM_MEMORY_UI_HIDDEN))
    }

    @Test
    fun runningLevelsAreRecorded() {
        assertEquals("RUNNING_MODERATE", MemoryPressureRecorder.trimLevelName(MemoryPressureRecorder.TRIM_MEMORY_RUNNING_MODERATE))
        assertEquals("RUNNING_LOW", MemoryPressureRecorder.trimLevelName(MemoryPressureRecorder.TRIM_MEMORY_RUNNING_LOW))
        assertEquals("RUNNING_CRITICAL", MemoryPressureRecorder.trimLevelName(MemoryPressureRecorder.TRIM_MEMORY_RUNNING_CRITICAL))
        assertEquals("BACKGROUND", MemoryPressureRecorder.trimLevelName(MemoryPressureRecorder.TRIM_MEMORY_BACKGROUND))
    }

    @Test
    fun unknownLevelsStayReadable() {
        assertEquals("LEVEL_999", MemoryPressureRecorder.trimLevelName(999))
    }

    @Test
    fun mirroredConstantsMatchThePlatformValues() {
        // These numbers come from android.content.ComponentCallbacks2; a mismatch would label a
        // real pressure event with the wrong name.
        assertEquals(5, MemoryPressureRecorder.TRIM_MEMORY_RUNNING_MODERATE)
        assertEquals(10, MemoryPressureRecorder.TRIM_MEMORY_RUNNING_LOW)
        assertEquals(15, MemoryPressureRecorder.TRIM_MEMORY_RUNNING_CRITICAL)
        assertEquals(20, MemoryPressureRecorder.TRIM_MEMORY_UI_HIDDEN)
        assertEquals(40, MemoryPressureRecorder.TRIM_MEMORY_BACKGROUND)
        assertEquals(60, MemoryPressureRecorder.TRIM_MEMORY_MODERATE)
        assertEquals(80, MemoryPressureRecorder.TRIM_MEMORY_COMPLETE)
    }

    @Test
    fun heapUsageNamesUsedAndLimit() {
        val text = MemoryPressureRecorder.heapUsage()

        assertNotNull(text)
        assertTrue(text.endsWith("MB heap"), text)
        assertTrue(text.contains("/"), text)
    }

    @Test
    fun pressureCallbackFormatsTheReason() {
        val events = mutableListOf<String>()
        val recorder = MemoryPressureRecorder(
            onPressure = { events += it },
            heapUsage = { "100/256 MB heap" },
        )

        recorder.onTrimMemory(MemoryPressureRecorder.TRIM_MEMORY_RUNNING_CRITICAL)
        recorder.onLowMemory()

        assertEquals(2, events.size)
        assertEquals("memory RUNNING_CRITICAL: 100/256 MB heap", events[0])
        assertEquals("memory onLowMemory: 100/256 MB heap", events[1])
    }

    @Test
    fun hiddenUiLevelWritesNothing() {
        val events = mutableListOf<String>()
        val recorder = MemoryPressureRecorder(
            onPressure = { events += it },
            heapUsage = { "1/2 MB heap" },
        )

        recorder.onTrimMemory(MemoryPressureRecorder.TRIM_MEMORY_UI_HIDDEN)

        assertTrue(events.isEmpty())
    }
}
