package com.v2ray.ang.util

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * One process death as the platform recorded it.
 *
 * [reason] is the raw `ApplicationExitInfo.REASON_*` code, [label] its readable name, and
 * [description] whatever the system attached (a tombstone note, the ANR subject, or nothing).
 */
internal data class ProcessExit(
    val reason: Int,
    val label: String,
    val description: String?,
    val importance: Int,
    val timestampMillis: Long,
    val rssBytes: Long,
    val pssBytes: Long,
)

/**
 * Reads why this app process died last time.
 *
 * The foreground marker proves a session disappeared but cannot say why; the system knows, and
 * since Android 11 exposes it through [ActivityManager.getHistoricalProcessExitReasons]. That
 * turns "native crash, low-memory kill, or a vendor battery policy" into one fact.
 */
internal object ProcessExitProbe {

    private const val MAX_RECORDS = 8

    /** Most recent exit, or null when the platform has no record or predates the API. */
    fun latest(context: Context?): ProcessExit? = recent(context).firstOrNull()

    /** Recent exits, newest first; empty on Android 10 and older. */
    fun recent(context: Context?): List<ProcessExit> {
        if (context == null) return emptyList()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        return runCatching {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            manager.getHistoricalProcessExitReasons(context.packageName, 0, MAX_RECORDS)
                .map(::toProcessExit)
                .sortedByDescending { it.timestampMillis }
        }.getOrDefault(emptyList())
    }

    /** Exposed for tests: the platform API is unavailable on the JVM. */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun toProcessExit(info: ApplicationExitInfo): ProcessExit = ProcessExit(
        reason = info.reason,
        label = reasonLabel(info.reason),
        description = info.description?.takeIf { it.isNotBlank() },
        importance = info.importance,
        timestampMillis = info.timestamp,
        rssBytes = info.rss,
        pssBytes = info.pss,
    )

    /**
     * Maps a `REASON_*` code to a stable name. Kept as a plain function so the mapping is tested
     * on the JVM, where the platform constants do not exist.
     */
    internal fun reasonLabel(reason: Int): String = when (reason) {
        REASON_UNKNOWN -> "REASON_UNKNOWN"
        REASON_EXIT_SELF -> "REASON_EXIT_SELF"
        REASON_SIGNALED -> "REASON_SIGNALED"
        REASON_LOW_MEMORY -> "REASON_LOW_MEMORY"
        REASON_CRASH -> "REASON_CRASH"
        REASON_CRASH_NATIVE -> "REASON_CRASH_NATIVE"
        REASON_ANR -> "REASON_ANR"
        REASON_INITIALIZATION_FAILURE -> "REASON_INITIALIZATION_FAILURE"
        REASON_PERMISSION_CHANGE -> "REASON_PERMISSION_CHANGE"
        REASON_EXCESSIVE_RESOURCE_USAGE -> "REASON_EXCESSIVE_RESOURCE_USAGE"
        REASON_USER_REQUESTED -> "REASON_USER_REQUESTED"
        REASON_USER_STOPPED -> "REASON_USER_STOPPED"
        REASON_DEPENDENCY_DIED -> "REASON_DEPENDENCY_DIED"
        REASON_OTHER -> "REASON_OTHER"
        REASON_FREEZER -> "REASON_FREEZER"
        REASON_PACKAGE_STATE_CHANGE -> "REASON_PACKAGE_STATE_CHANGE"
        REASON_PACKAGE_UPDATED -> "REASON_PACKAGE_UPDATED"
        else -> "REASON_$reason"
    }

    /**
     * How a reason reads to a user. A vendor battery policy usually lands in REASON_OTHER or
     * REASON_EXCESSIVE_RESOURCE_USAGE, so those two must not be described as a plain crash.
     */
    internal fun reasonHint(label: String): String = when (label) {
        "REASON_LOW_MEMORY" -> "the system ran out of memory"
        "REASON_CRASH_NATIVE" -> "a native crash inside the Xray core or a device library"
        "REASON_CRASH" -> "a Java exception"
        "REASON_ANR" -> "the UI stopped responding and was killed"
        "REASON_SIGNALED" -> "a signal terminated the process"
        "REASON_EXCESSIVE_RESOURCE_USAGE" -> "the system decided the app used too many resources"
        "REASON_USER_REQUESTED" -> "the user swiped the app away"
        "REASON_USER_STOPPED" -> "the user stopped the app from system settings"
        "REASON_FREEZER" -> "the app was frozen by the system"
        "REASON_DEPENDENCY_DIED" -> "a process the app depends on died"
        "REASON_INITIALIZATION_FAILURE" -> "the process failed to initialize"
        "REASON_PACKAGE_UPDATED" -> "the app was updated"
        "REASON_OTHER" -> "a system or vendor policy"
        else -> "an unclassified reason"
    }

    private const val REASON_UNKNOWN = 0
    private const val REASON_EXIT_SELF = 1
    private const val REASON_SIGNALED = 2
    private const val REASON_LOW_MEMORY = 3
    private const val REASON_CRASH = 4
    private const val REASON_CRASH_NATIVE = 5
    private const val REASON_ANR = 6
    private const val REASON_INITIALIZATION_FAILURE = 7
    private const val REASON_PERMISSION_CHANGE = 8
    private const val REASON_EXCESSIVE_RESOURCE_USAGE = 9
    private const val REASON_USER_REQUESTED = 10
    private const val REASON_USER_STOPPED = 11
    private const val REASON_DEPENDENCY_DIED = 12
    private const val REASON_OTHER = 13
    private const val REASON_FREEZER = 14
    private const val REASON_PACKAGE_STATE_CHANGE = 15
    private const val REASON_PACKAGE_UPDATED = 16
}
