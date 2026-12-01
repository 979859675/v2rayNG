package com.v2ray.ang.util

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.SystemClock

/**
 * Writes the memory pressure the app was under into the crash trail.
 *
 * A low-memory kill leaves no exception and no tombstone, so the only evidence is what the app
 * recorded while it was still alive. `onTrimMemory` is called before the system starts killing,
 * which makes it the last reliable warning.
 *
 * The callback is fired in bursts: one batch of profiles being torn down produced more than five
 * hundred callbacks inside a few hundred milliseconds, and each one rewrote the whole trail file.
 * Recording is therefore rate-limited per level, because what matters is *that* the process was
 * under pressure, not how many callbacks arrived.
 */
class MemoryPressureRecorder(
    private val onPressure: (String) -> Unit,
    private val heapUsage: () -> String,
    /** Injected so tests can drive the rate limiter without a device clock. */
    private val now: () -> Long = { SystemClock.elapsedRealtime() },
) : ComponentCallbacks2 {

    override fun onTrimMemory(level: Int) {
        val name = trimLevelName(level) ?: return
        if (!shouldRecord(name)) return
        onPressure("memory $name: ${heapUsage()}")
    }

    override fun onLowMemory() {
        if (!shouldRecord("onLowMemory")) return
        onPressure("memory onLowMemory: ${heapUsage()}")
    }

    override fun onConfigurationChanged(newConfig: Configuration) = Unit

    /** True when this level has not been recorded within [RECORD_INTERVAL_MS]. */
    private fun shouldRecord(key: String): Boolean {
        val current = now()
        val last = lastRecorded[key]
        if (last != null && current - last < RECORD_INTERVAL_MS) return false
        lastRecorded[key] = current
        return true
    }

    private val lastRecorded = HashMap<String, Long>()

    companion object {
        // Mirrored from ComponentCallbacks2. The platform constants are placeholder zeros when
        // this class is compiled against the Android stub jar and run on the JVM, so tests could
        // not tell one level from another.
        internal const val TRIM_MEMORY_RUNNING_MODERATE = 5
        internal const val TRIM_MEMORY_RUNNING_LOW = 10
        internal const val TRIM_MEMORY_RUNNING_CRITICAL = 15
        internal const val TRIM_MEMORY_UI_HIDDEN = 20
        internal const val TRIM_MEMORY_BACKGROUND = 40
        internal const val TRIM_MEMORY_MODERATE = 60
        internal const val TRIM_MEMORY_COMPLETE = 80

        /** One trail line per level per interval; a burst of callbacks says the same thing. */
        internal const val RECORD_INTERVAL_MS = 30_000L

        /**
         * Names only the levels that mean the process is under real pressure. Null for the
         * level that merely reports the UI going to the background.
         */
        internal fun trimLevelName(level: Int): String? = when (level) {
            TRIM_MEMORY_RUNNING_MODERATE -> "RUNNING_MODERATE"
            TRIM_MEMORY_RUNNING_LOW -> "RUNNING_LOW"
            TRIM_MEMORY_RUNNING_CRITICAL -> "RUNNING_CRITICAL"
            TRIM_MEMORY_UI_HIDDEN -> null
            TRIM_MEMORY_BACKGROUND -> "BACKGROUND"
            TRIM_MEMORY_MODERATE -> "MODERATE"
            TRIM_MEMORY_COMPLETE -> "COMPLETE"
            else -> "LEVEL_$level"
        }

        /** "48/256 MB" so a report shows whether the heap was actually close to the limit. */
        internal fun heapUsage(): String {
            val runtime = Runtime.getRuntime()
            val used = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
            val max = runtime.maxMemory() / (1024 * 1024)
            return "$used/$max MB heap"
        }

        /** Registers a recorder that writes into the crash trail. */
        fun install(context: Context) {
            runCatching {
                context.registerComponentCallbacks(
                    MemoryPressureRecorder(
                        onPressure = { CrashLogStore.event(it) },
                        heapUsage = ::heapUsage,
                    )
                )
            }
        }
    }
}
