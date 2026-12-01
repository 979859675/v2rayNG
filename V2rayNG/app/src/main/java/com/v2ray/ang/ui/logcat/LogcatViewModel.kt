package com.v2ray.ang.ui.logcat

import android.app.Application
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.ui.base.BaseViewModel
import com.v2ray.ang.util.CrashLogStore
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import java.io.IOException

class LogcatViewModel(application: Application) : BaseViewModel(application) {
    private val logsetsAll: MutableList<String> = mutableListOf()
    private var currentFilter: String = ""

    private val _filteredLogs = MutableStateFlow<List<String>>(emptyList())
    val filteredLogs: StateFlow<List<String>> = _filteredLogs.asStateFlow()
    val logEntries: StateFlow<List<LogcatEntry>> = filteredLogs
        .map(::createLogcatEntries)
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun loadLogcat() {
        launchLoading {
            // Read the persisted crash file off the main thread; the newest entries go on top.
            val crashEntries = withContext(Dispatchers.IO) {
                CrashLogStore.readEntries(app)
            }.flatMap { entry ->
                val lines = entry.lineSequence().filter { it.isNotBlank() }.toList()
                // A fatal entry marks a run that died; the rest were caught and recorded.
                val fatal = lines.any { it == "fatal: true" }
                lines.mapIndexed { index, line ->
                    when {
                        index > 0 -> line
                        fatal -> "Crash log (app closed) ${line.removePrefix("=== crash").trim()}"
                        else -> "Crash log (handled) ${line.removePrefix("=== crash").trim()}"
                    }
                }
            }
            // A native crash never reaches the Java handler, so it only exists in this buffer.
            val systemCrashes = withContext(Dispatchers.IO) {
                CrashLogStore.readSystemCrashBuffer(app.packageName)
            }.mapIndexed { index, line ->
                if (index == 0) "System crash buffer $line" else line
            }
            // The activity trail is the only record when a native crash rotated logcat away.
            val trace = withContext(Dispatchers.IO) {
                CrashLogStore.readTrace(app)
            }.asReversed().mapIndexed { index, line ->
                if (index == 0) "Activity trail (newest first) $line" else line
            }
            val live = readLiveLogcat()
            logsetsAll.clear()
            // Newest first: stored crashes, system crash buffer, activity trail, then live logcat.
            logsetsAll.addAll(crashEntries + systemCrashes + trace + live)
            applyFilter()
        }
    }

    private fun readLiveLogcat(): List<String> = try {
        val lst = LinkedHashSet<String>()
        lst.add("logcat")
        lst.add("-d")
        lst.add("-v")
        lst.add("time")
        lst.add("-s")
        lst.add("GoLog,${AppConfig.ANG_PACKAGE},AndroidRuntime,System.err")
        val process = Runtime.getRuntime().exec(lst.toTypedArray())
        process.inputStream.bufferedReader().use { it.readLines() }.reversed()
    } catch (e: IOException) {
        LogUtil.e(AppConfig.TAG, "Failed to get logcat", e)
        emptyList()
    }

    fun copyLogcat() {
        val all = filteredLogs.value.joinToString("\n")
        Utils.setClipboard(app, all)
        toast(R.string.toast_success)
    }

    fun clearLogcat() {
        try {
            val lst = LinkedHashSet<String>()
            lst.add("logcat")
            lst.add("-c")
            val process = Runtime.getRuntime().exec(lst.toTypedArray())
            process.waitFor()

            logsetsAll.clear()
            // Clearing logcat must also drop the persisted crash entries, or they reappear.
            CrashLogStore.clear(app)
            _filteredLogs.value = emptyList()
        } catch (e: IOException) {
            LogUtil.e(AppConfig.TAG, "Failed to clear logcat", e)
        }
    }

    fun filter(content: String?) {
        currentFilter = content?.trim() ?: ""
        applyFilter()
    }

    private fun applyFilter() {
        _filteredLogs.value = if (currentFilter.isEmpty()) {
            logsetsAll.toList()
        } else {
            logsetsAll.filter { it.contains(currentFilter) }
        }
    }
}

data class LogcatEntry(val key: String, val text: String)

internal fun createLogcatEntries(logs: List<String>): List<LogcatEntry> {
    val occurrences = HashMap<String, Int>()
    // Identical lines are valid. Count oldest-first so filtering other lines or
    // prepending newer entries does not change the keys of existing occurrences.
    return logs.asReversed().map { line ->
        val occurrence = occurrences.getOrDefault(line, 0)
        occurrences[line] = occurrence + 1
        LogcatEntry("$occurrence:$line", line)
    }.asReversed()
}
