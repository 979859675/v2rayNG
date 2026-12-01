package com.v2ray.ang.service

import android.content.Context
import com.v2ray.ang.core.CoreConfigManager
import com.v2ray.ang.core.CoreNativeManager
import com.v2ray.ang.core.OutboundCountryProbe
import com.v2ray.ang.dto.RealPingEvent
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.isComplexType
import com.v2ray.ang.extension.isNotNullEmpty
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SpeedtestManager
import com.v2ray.ang.util.CrashLogStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal object RealPingExecutionLimiter {
    private val customConfigMutex = Mutex()

    suspend fun <T> run(configType: EConfigType, block: () -> T): T {
        // Custom profiles bypass speed-test trimming and start complete Xray configs.
        // Parallel teardown can abort the native probe process, so serialize their
        // JNI measurements globally across batches.
        return if (configType == EConfigType.CUSTOM) {
            customConfigMutex.withLock { block() }
        } else {
            block()
        }
    }
}

private data class RealPingMeasurement(
    val delayMillis: Long,
    val country: String? = null,
    /** True when the delay was already emitted, so only the country still needs reporting. */
    val delayReported: Boolean = false,
)

/**
 * Worker that runs a batch of real-ping tests independently.
 * Each batch owns its own CoroutineScope/dispatcher and can be cancelled separately.
 */
class RealPingWorkerService(
    private val context: Context,
    private val guids: List<String>,
    private val onlyTcp: Boolean = false,
    private val onEvent: (RealPingEvent) -> Unit = {}
) {
    private val job = SupervisorJob()
    private val concurrency = SettingsManager.getRealPingConcurrency()
    private val threadCount = if (onlyTcp) concurrency * 2 else concurrency

    /**
     * Threads must be reclaimable after a cancelled batch.
     *
     * `measureOutboundDelay` is a JNI call that cannot be interrupted: a profile whose TLS
     * handshake times out keeps its worker thread for the whole timeout. A fixed pool therefore
     * stayed alive after the service called `stopSelf()`, holding a live Go runtime per thread,
     * and the process was killed once enough of them accumulated.
     */
    private val executor = ThreadPoolExecutor(
        0,
        threadCount,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue<Runnable>(),
        ThreadFactory { runnable -> Thread(runnable, "real-ping-worker").apply { isDaemon = true } },
    ).apply { allowCoreThreadTimeOut(true) }
    private val dispatcher = executor.asCoroutineDispatcher()
    private val scope = CoroutineScope(job + dispatcher + CoroutineName("RealPingBatchWorker"))

    private val runningCount = AtomicInteger(0)
    private val totalCount = AtomicInteger(0)

    fun start() {
        val jobs = guids.map { guid ->
            totalCount.incrementAndGet()
            scope.launch {
                runningCount.incrementAndGet()
                try {
                    val result = if (onlyTcp) {
                        RealPingMeasurement(startTcping(guid))
                    } else {
                        startRealPing(guid)
                    }
                    if (scope.isActive) {
                        // A real-ping result whose delay was already reported only carries the
                        // country at this point; sending the delay twice would double-count.
                        if (!result.delayReported || !result.country.isNullOrBlank()) {
                            onEvent(
                                RealPingEvent.Result(
                                    guid,
                                    result.delayMillis,
                                    result.country?.takeIf { !result.delayReported },
                                )
                            )
                        }
                    }
                } catch (error: Throwable) {
                    // Ignoring a probe failure is correct, but an Error (native crash, OOM) is
                    // not a probe failure and must leave a trail.
                    if (error !is Exception) {
                        CrashLogStore.record(context, "ping worker", error)
                    }
                } finally {
                    val count = totalCount.decrementAndGet()
                    val left = runningCount.decrementAndGet()
                    if (scope.isActive) {
                        onEvent(RealPingEvent.Progress("$left / $count"))
                    }
                }
            }
        }

        scope.launch {
            try {
                joinAll(*jobs.toTypedArray())
                if (isActive) {
                    onEvent(RealPingEvent.Finish("0"))
                }
            } catch (_: CancellationException) {
                // If cancelled, don't send finish event to avoid confusion
            } finally {
                close()
            }
        }
    }

    fun cancel() {
        job.cancel()
    }

    private fun close() {
        runCatching { dispatcher.close() }
        runCatching {
            // A thread parked inside JNI ignores interruption, so let it drain instead of
            // keeping a core-sized pool alive for the rest of the process lifetime.
            executor.shutdown()
            if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
                executor.shutdownNow()
            }
        }
    }

    private suspend fun startRealPing(guid: String): RealPingMeasurement {
        val retFailure = -1L

        val config = MmkvManager.decodeServerConfig(guid) ?: return RealPingMeasurement(retFailure)
        if (!config.configType.isComplexType()
            && config.configType != EConfigType.HYSTERIA2
            && config.configType != EConfigType.WIREGUARD
            && config.alpn?.startsWith("h3") != true
            && config.server.isNotNullEmpty()
            && config.serverPort?.toIntOrNull() != null
        ) {
            val url = config.server.orEmpty()
            val port = config.serverPort.orEmpty().toInt()
            val tcpTime = SpeedtestManager.socketConnectTime(url, port, 1000)
            if (tcpTime <= -1L) {
                return RealPingMeasurement(retFailure)
            }
        }

        val configResult = CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
        if (!configResult.status) {
            return RealPingMeasurement(retFailure)
        }
        return RealPingExecutionLimiter.run(config.configType) {
            val delay = CoreNativeManager.measureOutboundDelay(configResult.content, SettingsManager.getDelayTestUrl())
            if (delay < 0) {
                return@run RealPingMeasurement(delay)
            }
            // Report the delay as soon as it is known. The country probe queues for a slot and
            // can take tens of seconds on a large batch; holding the result back until then
            // made a 122-profile run look frozen.
            val earlyReport = scope.isActive
            if (earlyReport) {
                onEvent(RealPingEvent.Result(guid, delay, null))
            }
            // A successful real connection is probed through the same config to observe the
            // actual egress IP's country; TCPing-only batches never reach this point.
            val country = OutboundCountryProbe.probe(configResult.content, guid)
            RealPingMeasurement(delay, country, delayReported = earlyReport)
        }
    }

    private fun startTcping(guid: String): Long {
        val retFailure = -1L

        val config = MmkvManager.decodeServerConfig(guid) ?: return retFailure
        if (!config.configType.isComplexType()
            && config.configType != EConfigType.HYSTERIA2
            && config.configType != EConfigType.WIREGUARD
            && config.alpn?.split(',')?.all { it.trim().startsWith("h3") } != true
            && config.server.isNotNullEmpty()
            && config.serverPort?.toIntOrNull() != null
        ) {
            val url = config.server.orEmpty()
            val port = config.serverPort.orEmpty().toInt()
            val tcpTime = SpeedtestManager.socketConnectTime(url, port, 1000)

            return tcpTime
        }

        return retFailure
    }
}
