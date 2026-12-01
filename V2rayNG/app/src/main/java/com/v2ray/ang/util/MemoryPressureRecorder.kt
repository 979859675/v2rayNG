package com.v2ray.ang.util

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration

/**
 * Writes the memory pressure the app was under into the crash trail.
 *
 * A low-memory kill leaves no exception and no tombstone, so the only evidence is what the app
 * recorded while it was still alive. `onTrimMemory` is called before the system starts killing,
 * which makes it the last reliable warning.
 */
class MemoryPressureRecorder(
    private val onPressure: (String) -> Unit,
    private val heapUsage: () -> String,
) : ComponentCallbacks2 {

    override fun onTrimMemory(level: Int) {
        // TRIM_MEMORY_UI_HIDDEN only says the UI went away; it is not pressure.
        val name = trimLevelName(level) ?: return
        onPressure("memory $name: ${heapUsage()}")
    }

    override fun onLowMemory() {
        onPressure("memory onLowMemory: ${heapUsage()}")
    }

    override fun onConfigurationChanged(newConfig: Configuration) = Unit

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
