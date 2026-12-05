package com.v2ray.ang.ui.crash

import android.app.Application
import com.v2ray.ang.R
import com.v2ray.ang.ui.base.BaseViewModel
import com.v2ray.ang.util.CrashHarvester
import com.v2ray.ang.util.CrashLog
import com.v2ray.ang.util.LogcatMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lists the crash reports written by [CrashHarvester] and exposes their contents.
 */
class CrashReportViewModel(application: Application) : BaseViewModel(application) {

    private val clock = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    private val _reports = MutableStateFlow<List<CrashReport>>(emptyList())
    val reports: StateFlow<List<CrashReport>> = _reports.asStateFlow()

    init {
        _reports.value = load()
    }

    /**
     * Reloads the report list from disk.
     */
    fun refresh() {
        launchLoading {
            // Harvesting here as well means opening this screen always shows an incident that
            // happened while the app was closed, not only on the next cold start.
            withContext(Dispatchers.IO) {
                try {
                    CrashHarvester.harvest(app)
                } catch (error: Throwable) {
                    CrashLog.record("manual harvest failed", error)
                }
            }
            _reports.value = load()
        }
    }

    fun deleteAll() {
        launchLoading {
            withContext(Dispatchers.IO) { CrashLog.deleteReports() }
            _reports.value = load()
            toast(R.string.crash_report_cleared)
        }
    }

    fun read(file: File): String = try {
        file.readText()
    } catch (error: Throwable) {
        "Failed to read ${file.name}: ${error.message}"
    }

    fun hasReports(): Boolean = _reports.value.isNotEmpty()

    /**
     * A short state line for the empty screen.
     *
     * Last time this screen said only "No crash reports" and that was true of the code as well:
     * the recorder had failed to open its file and nothing anywhere said so. Whatever the state
     * is, it is now readable from the UI.
     */
    fun diagnostics(): String = buildString {
        val failure = CrashLog.failureReason
        if (failure != null) {
            appendLine("Recorder disabled: $failure")
        } else {
            appendLine("Recorder active: ${if (CrashLog.isReady) "writing" else "not writing"}")
        }
        appendLine("Logcat capture: ${if (LogcatMonitor.isRunning()) "running" else "stopped"}")
        appendLine("Directory: ${CrashLog.directoryPath()}")
        appendLine("Session file: ${CrashLog.sessionFileName() ?: "none"}")
        appendLine("Session size: ${CrashLog.sessionSizeBytes()} B")
        appendLine("Sessions on disk: ${CrashLog.allSessionFiles().size}")
        appendLine("Reports on disk: ${CrashLog.listReports().size}")
    }

    private fun load(): List<CrashReport> = CrashLog.listReports().map { file ->
        CrashReport(
            file = file,
            title = file.name,
            subtitle = "${clock.format(Date(file.lastModified()))}  -  ${formatSize(file.length())}"
        )
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
        bytes >= 1024 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}

data class CrashReport(
    val file: File,
    val title: String,
    val subtitle: String
)
