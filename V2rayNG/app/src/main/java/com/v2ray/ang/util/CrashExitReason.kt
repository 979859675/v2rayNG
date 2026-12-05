package com.v2ray.ang.util

/**
 * The process exit codes the platform reports through `ApplicationExitInfo`, copied here so the
 * mapping can be unit tested without loading any Android class.
 *
 * The values match `android.app.ApplicationExitInfo` as documented for API 30 and up.
 */
internal object CrashExitReason {
    const val UNKNOWN = 0
    const val EXIT_SELF = 1
    const val SIGNALED = 2
    const val LOW_MEMORY = 3
    const val CRASH = 4
    const val CRASH_NATIVE = 5
    const val ANR = 6
    const val INITIALIZATION_FAILURE = 7
    const val PERMISSION_CHANGE = 8
    const val EXCESSIVE_RESOURCE_USAGE = 9
    const val USER_REQUESTED = 10
    const val USER_STOPPED = 11
    const val DEPENDENCY_DIED = 12
    const val OTHER = 13
    const val FREEZER = 14
    const val PACKAGE_STATE_CHANGE = 15
    const val PACKAGE_UPDATED = 16
}

/**
 * Human readable name for a platform exit reason, used in the report header.
 */
internal fun exitReasonName(reason: Int): String = when (reason) {
    CrashExitReason.UNKNOWN -> "UNKNOWN"
    CrashExitReason.EXIT_SELF -> "EXIT_SELF"
    CrashExitReason.SIGNALED -> "SIGNALED"
    CrashExitReason.LOW_MEMORY -> "LOW_MEMORY"
    CrashExitReason.CRASH -> "CRASH"
    CrashExitReason.CRASH_NATIVE -> "CRASH_NATIVE"
    CrashExitReason.ANR -> "ANR"
    CrashExitReason.INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
    CrashExitReason.PERMISSION_CHANGE -> "PERMISSION_CHANGE"
    CrashExitReason.EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
    CrashExitReason.USER_REQUESTED -> "USER_REQUESTED"
    CrashExitReason.USER_STOPPED -> "USER_STOPPED"
    CrashExitReason.DEPENDENCY_DIED -> "DEPENDENCY_DIED"
    CrashExitReason.OTHER -> "OTHER"
    CrashExitReason.FREEZER -> "FREEZER"
    CrashExitReason.PACKAGE_STATE_CHANGE -> "PACKAGE_STATE_CHANGE"
    CrashExitReason.PACKAGE_UPDATED -> "PACKAGE_UPDATED"
    else -> "REASON_$reason"
}

/**
 * True when the platform reason means "the process died without being asked to".
 *
 * A user swiping the app away, or the app stopping itself on purpose, is not a crash and must not
 * produce a report, otherwise every launch after a normal close would look like a failure.
 */
internal fun isAbnormalExit(reason: Int): Boolean = when (reason) {
    CrashExitReason.CRASH,
    CrashExitReason.CRASH_NATIVE,
    CrashExitReason.ANR,
    CrashExitReason.SIGNALED,
    CrashExitReason.LOW_MEMORY,
    CrashExitReason.INITIALIZATION_FAILURE,
    CrashExitReason.EXCESSIVE_RESOURCE_USAGE -> true
    else -> false
}

/**
 * Signal number to its usual name, so a native fault reads as "SIGSEGV" instead of "11".
 */
internal fun signalName(status: Int): String = when (status) {
    1 -> "SIGHUP"
    2 -> "SIGINT"
    3 -> "SIGQUIT"
    4 -> "SIGILL"
    5 -> "SIGTRAP"
    6 -> "SIGABRT"
    7 -> "SIGBUS"
    8 -> "SIGFPE"
    9 -> "SIGKILL"
    11 -> "SIGSEGV"
    13 -> "SIGPIPE"
    14 -> "SIGALRM"
    15 -> "SIGTERM"
    18 -> "SIGCONT"
    19 -> "SIGSTOP"
    else -> "SIG_$status"
}
