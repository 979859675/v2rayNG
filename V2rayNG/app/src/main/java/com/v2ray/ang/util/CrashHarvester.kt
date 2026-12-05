package com.v2ray.ang.util

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Reads the exit records the platform itself keeps. This is the only reliable way to explain a
 * process that vanished: a native fault inside the core, a low-memory kill or the system stopping
 * the app for being unresponsive all leave an [ApplicationExitInfo] behind, and none of them give
 * the app a chance to run any handler of its own.
 *
 * Each record is combined with the session log of the process that died, so a report holds both
 * the verdict ("native crash, SIGSEGV") and the lines leading up to it.
 */
object CrashHarvester {

    private const val MAX_TAIL_LINES = 1500
    private const val MAX_RECORDS = 10

    private val clock = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    /**
     * Writes a report for every exit that happened since the last harvest.
     *
     * @return the reports written, oldest first.
     */
    fun harvest(context: Context): List<File> {
        val written = synchronized(this) { harvestLocked(context) }
        return written
    }

    private fun harvestLocked(context: Context): List<File> {
        val since = CrashLog.lastHarvest()
        val written = mutableListOf<File>()
        var newest = since

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val records = platformRecords(context)
            records.forEach { info ->
                if (info.timestamp <= since) return@forEach
                if (info.timestamp > newest) newest = info.timestamp
                if (info.reason == ApplicationExitInfo.REASON_USER_REQUESTED ||
                    info.reason == ApplicationExitInfo.REASON_USER_STOPPED
                ) {
                    // The user closed the app. Keep its log around briefly (it may explain why the
                    // user gave up) but never present it as a failure.
                    deleteOrphanForPid(info.pid)
                    return@forEach
                }
                val session = sessionForPid(info.pid)
                val body = buildReport(context, info, session)
                val kind = "exit-${exitReasonName(info.reason).lowercase(Locale.US)}"
                CrashLog.writeReport(kind, body)?.let {
                    written += it
                    CrashLog.markCaptured(info.timestamp)
                    // The session is only disposable once its contents are in the report.
                    session?.delete()
                    deleteOrphanForPid(info.pid)
                }
            }
        }

        // A session file whose process is gone, with no platform record to explain it. On API 30
        // and up this happens when the whole process group is killed at once; on older releases it
        // is the only signal available.
        CrashLog.staleSessions().forEach { orphan ->
            val pid = CrashLog.pidOfSession(orphan)
            val body = buildString {
                appendLine(CrashLog.deviceHeader(context))
                appendLine("# EXIT no platform record for pid $pid")
                appendLine("# FILE ${orphan.name}")
                appendLine("# This process is gone and the system kept no exit record for it. Its own")
                appendLine("# log follows; the last lines before the end of the file are the ones")
                appendLine("# closest to whatever happened.")
                appendLine()
                appendLine(CrashLog.tailOf(orphan, MAX_TAIL_LINES))
            }
            // Deleting regardless of the write result throws the only copy of the evidence away
            // when the write fails, which is exactly what happens when the disk is full.
            CrashLog.writeReport("exit-unrecorded-pid$pid", body)?.let {
                written += it
                CrashLog.markCaptured(System.currentTimeMillis())
                orphan.delete()
            }
        }

        if (newest > since) CrashLog.markHarvest(newest)
        return written
    }

    /**
     * True when a failure happened that the user has not been shown yet.
     */
    fun hasUnseenFailure(context: Context): Boolean {
        if (CrashLog.staleSessions().isNotEmpty()) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val captured = CrashLog.lastCaptured()
        return platformRecords(context).any { it.timestamp > captured && isAbnormalExit(it.reason) }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun platformRecords(context: Context): List<ApplicationExitInfo> {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return emptyList()
        return try {
            activityManager.getHistoricalProcessExitReasons(context.packageName, 0, MAX_RECORDS)
                .sortedBy { it.timestamp }
        } catch (ignored: Throwable) {
            emptyList()
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun buildReport(
        context: Context,
        info: ApplicationExitInfo,
        session: File?
    ): String = buildString {
        appendLine(CrashLog.deviceHeader(context))
        appendLine("# EXIT ${exitReasonName(info.reason)} (reason=${info.reason})")
        appendLine("# TIME ${clock.format(Date(info.timestamp))}")
        appendLine("# PROCESS ${info.processName} pid=${info.pid}")
        appendLine("# IMPORTANCE ${info.importance}")
        if (info.status != 0) {
            appendLine("# STATUS ${info.status} (${signalName(info.status)})")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val description = info.description
                if (!description.isNullOrEmpty()) appendLine("# DESCRIPTION $description")
            } catch (ignored: Throwable) {
            }
            readTrace(info)?.let { trace ->
                appendLine()
                appendLine("## Platform trace")
                appendLine(trace)
            }
        }
        appendLine()
        if (session != null) {
            appendLine("## App log from the process that died (${session.name})")
            appendLine(CrashLog.tailOf(session, MAX_TAIL_LINES))
        } else {
            appendLine("## App log for pid ${info.pid} was not found")
            appendLine("# Reports are only complete when the app was running long enough to write")
            appendLine("# its session file. A missing log here means the process died early.")
        }
    }

    /**
     * The trace the platform attached to the record. It is a file descriptor that must be read and
     * closed, and it is empty for reasons that carry no trace.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun readTrace(info: ApplicationExitInfo): String? {
        return try {
            val stream = info.traceInputStream ?: return null
            BufferedReader(InputStreamReader(stream)).use { it.readText() }.trim().ifEmpty { null }
        } catch (ignored: Throwable) {
            null
        }
    }

    private fun sessionForPid(pid: Int): File? =
        CrashLog.staleSessions().firstOrNull { CrashLog.pidOfSession(it) == pid }

    private fun deleteOrphanForPid(pid: Int) {
        sessionForPid(pid)?.delete()
    }
}
