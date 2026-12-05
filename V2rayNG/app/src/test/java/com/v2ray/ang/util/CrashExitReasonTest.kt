package com.v2ray.ang.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The exit reason decides whether something is shown to the user as a failure, so the mapping has
 * to stay exact: treating a normal close as a crash would make the feature cry wolf, and missing a
 * real crash would make it useless.
 */
class CrashExitReasonTest {

    @Test
    fun `user closing the app is not a crash`() {
        assertFalse(isAbnormalExit(CrashExitReason.USER_REQUESTED))
        assertFalse(isAbnormalExit(CrashExitReason.USER_STOPPED))
    }

    @Test
    fun `reasons that mean the process died are crashes`() {
        assertTrue(isAbnormalExit(CrashExitReason.CRASH))
        assertTrue(isAbnormalExit(CrashExitReason.CRASH_NATIVE))
        assertTrue(isAbnormalExit(CrashExitReason.ANR))
        assertTrue(isAbnormalExit(CrashExitReason.SIGNALED))
        assertTrue(isAbnormalExit(CrashExitReason.LOW_MEMORY))
    }

    @Test
    fun `package updates and freezes are not crashes`() {
        assertFalse(isAbnormalExit(CrashExitReason.PACKAGE_UPDATED))
        assertFalse(isAbnormalExit(CrashExitReason.FREEZER))
        assertFalse(isAbnormalExit(CrashExitReason.EXIT_SELF))
        assertFalse(isAbnormalExit(CrashExitReason.OTHER))
    }

    @Test
    fun `names cover the documented reasons`() {
        assertEquals("CRASH_NATIVE", exitReasonName(CrashExitReason.CRASH_NATIVE))
        assertEquals("ANR", exitReasonName(CrashExitReason.ANR))
        assertEquals("LOW_MEMORY", exitReasonName(CrashExitReason.LOW_MEMORY))
        // Unknown values must still produce something readable rather than an exception.
        assertEquals("REASON_99", exitReasonName(99))
    }

    @Test
    fun `signal names match the numbers the platform reports`() {
        assertEquals("SIGSEGV", signalName(11))
        assertEquals("SIGABRT", signalName(6))
        assertEquals("SIGBUS", signalName(7))
        assertEquals("SIG_12", signalName(12))
    }
}
