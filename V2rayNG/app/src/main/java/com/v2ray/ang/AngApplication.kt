package com.v2ray.ang

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.work.Configuration
import androidx.work.WorkManager
import com.v2ray.ang.AppConfig.ANG_PACKAGE
import com.v2ray.ang.handler.AppLocaleManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.ui.mobile.compose.ThemeManager
import com.v2ray.ang.util.CrashHarvester
import com.v2ray.ang.util.CrashLog
import com.v2ray.ang.util.LogcatMonitor
import com.v2ray.ang.util.MainThreadWatchdog

class AngApplication : Application() {
    companion object {
        lateinit var application: AngApplication
    }

    /**
     * Attaches the base context to the application.
     * @param base The base context.
     */
    override fun attachBaseContext(base: Context?) {
        // AppCompat reads the system locale from this context on Android 12 and earlier.
        super.attachBaseContext(base)
        application = this

        // Only the handler goes here: attachBaseContext runs before the context is fully usable,
        // and touching filesDir from it is how the recorder ended up silently disabled.
        installHandlers()
    }

    /**
     * Reports here do not crash the app; they only make sure the failure is written down before
     * the process goes away.
     */
    private fun installHandlers() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            CrashLog.event("uncaught exception on \"${thread.name}\"")
            CrashLog.record("FATAL", error)
            CrashLog.recordThreadDump()
            CrashLog.flush()
            previous?.uncaughtException(thread, error)
        }
    }

    private val workManagerConfiguration: Configuration = Configuration.Builder()
        .setDefaultProcessName("${ANG_PACKAGE}:bg")
        .build()

    /**
     * Initializes the application.
     */
    override fun onCreate() {
        super.onCreate()

        // Recording starts first, now that the context is fully usable.
        CrashLog.install(this)
        LogcatMonitor.start()
        CrashLog.event("application created (pid=${android.os.Process.myPid()})")

        // Drains the exit records the system kept for the previous run and writes a report for
        // each one. Done first so the tail of the previous session is on disk before this session
        // can overwrite anything.
        try {
            CrashHarvester.harvest(this)
        } catch (error: Throwable) {
            CrashLog.record("harvest failed", error)
        }

        MmkvManager.initialize(this)

        AppLocaleManager.initialize(this)

        // Initialize WorkManager with the custom configuration
        WorkManager.initialize(this, workManagerConfiguration)

        // Ensure critical preference defaults are present in MMKV early
        SettingsManager.initApp(this)

        // Initialize theme state from MMKV
        ThemeManager.refresh()

        // A frozen main thread is usually the last thing seen before the system kills the app.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            MainThreadWatchdog.start()
        }
        CrashLog.event("application ready")
    }
}
