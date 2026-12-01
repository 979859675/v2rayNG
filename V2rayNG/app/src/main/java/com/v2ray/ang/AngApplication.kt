package com.v2ray.ang

import android.app.Application
import android.content.Context
import androidx.work.Configuration
import androidx.work.WorkManager
import com.v2ray.ang.AppConfig.ANG_PACKAGE
import com.v2ray.ang.handler.AppLocaleManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.ui.compose.ThemeManager
import com.v2ray.ang.util.CrashLogStore
import com.v2ray.ang.util.MemoryPressureRecorder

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
    }

    private val workManagerConfiguration: Configuration = Configuration.Builder()
        .setDefaultProcessName("${ANG_PACKAGE}:bg")
        .build()

    /**
     * Initializes the application.
     */
    override fun onCreate() {
        super.onCreate()

        // Install the crash handler first so a failure during startup is still recorded.
        CrashLogStore.install(this)

        // A process that dies during startup leaves nothing behind, so each step is logged.
        // These lines are what identify the step a native crash happened in.
        CrashLogStore.step("mmkv")
        MmkvManager.initialize(this)

        CrashLogStore.step("locale")
        AppLocaleManager.initialize(this)

        // Initialize WorkManager with the custom configuration
        CrashLogStore.step("workmanager")
        WorkManager.initialize(this, workManagerConfiguration)

        // Ensure critical preference defaults are present in MMKV early
        CrashLogStore.step("settings")
        SettingsManager.initApp(this)

        // Initialize theme state from MMKV
        CrashLogStore.step("theme")
        ThemeManager.refresh()

        // A low-memory kill leaves no exception; this is the only warning before it happens.
        CrashLogStore.step("memory pressure hook")
        MemoryPressureRecorder.install(this)
        CrashLogStore.step("onCreate done")
    }
}
