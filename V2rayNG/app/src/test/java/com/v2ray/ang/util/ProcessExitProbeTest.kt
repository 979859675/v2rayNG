package com.v2ray.ang.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ProcessExitProbeTest {

    @Test
    fun reasonCodesMatchThePlatformValues() {
        // Values come from android.app.ApplicationExitInfo; they are inlined so this test runs
        // on the JVM, and a mismatch would produce a misleading crash report.
        assertEquals("REASON_UNKNOWN", ProcessExitProbe.reasonLabel(0))
        assertEquals("REASON_EXIT_SELF", ProcessExitProbe.reasonLabel(1))
        assertEquals("REASON_SIGNALED", ProcessExitProbe.reasonLabel(2))
        assertEquals("REASON_LOW_MEMORY", ProcessExitProbe.reasonLabel(3))
        assertEquals("REASON_CRASH", ProcessExitProbe.reasonLabel(4))
        assertEquals("REASON_CRASH_NATIVE", ProcessExitProbe.reasonLabel(5))
        assertEquals("REASON_ANR", ProcessExitProbe.reasonLabel(6))
        assertEquals("REASON_EXCESSIVE_RESOURCE_USAGE", ProcessExitProbe.reasonLabel(9))
        assertEquals("REASON_USER_REQUESTED", ProcessExitProbe.reasonLabel(10))
        assertEquals("REASON_OTHER", ProcessExitProbe.reasonLabel(13))
        assertEquals("REASON_FREEZER", ProcessExitProbe.reasonLabel(14))
    }

    @Test
    fun unknownCodesStayReadable() {
        assertEquals("REASON_99", ProcessExitProbe.reasonLabel(99))
    }

    @Test
    fun vendorPoliciesAreNotDescribedAsCrashes() {
        assertEquals("the system ran out of memory", ProcessExitProbe.reasonHint("REASON_LOW_MEMORY"))
        assertTrue(ProcessExitProbe.reasonHint("REASON_OTHER").contains("vendor"))
        assertFalse(ProcessExitProbe.reasonHint("REASON_OTHER").contains("crash"))
        assertFalse(ProcessExitProbe.reasonHint("REASON_USER_REQUESTED").contains("crash"))
    }

    @Test
    fun everyMappedReasonHasAHint() {
        listOf(
            "REASON_LOW_MEMORY", "REASON_CRASH_NATIVE", "REASON_CRASH", "REASON_ANR",
            "REASON_SIGNALED", "REASON_EXCESSIVE_RESOURCE_USAGE", "REASON_USER_REQUESTED",
            "REASON_USER_STOPPED", "REASON_FREEZER", "REASON_DEPENDENCY_DIED",
            "REASON_INITIALIZATION_FAILURE", "REASON_PACKAGE_UPDATED", "REASON_OTHER",
        ).forEach { label ->
            val hint = ProcessExitProbe.reasonHint(label)
            assertTrue(hint.isNotBlank(), "missing hint for $label")
            assertFalse(hint.startsWith("an unclassified"), "no hint mapped for $label")
        }
    }
}
