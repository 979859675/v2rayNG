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
import com.v2ray.ang.util.CrashLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

internal object RealPingExecutionLimiter {
    private val customConfigMutex = Mutex()

    /**
     * How many delay measurements may run at once.
     *
     * The worker already runs one coroutine per profile on a fixed thread pool sized by the
     * concurrency setting, so this is a backstop for callers that bypass that pool, not the
     * knob that makes a batch fast. It is deliberately not smaller than the pool: capping it
     * lower would make the pool threads queue behind a slot while doing nothing.
     */
    private const val MAX_CONCURRENT_MEASUREMENTS = 16

    private val measurementSlots = Semaphore(MAX_CONCURRENT_MEASUREMENTS)

    /**
     * How many country probes may run at once.
     *
     * A probe is the expensive half: it starts a second core and holds it for the whole lookup.
     * The ceiling here is what keeps the peak number of live cores down, because a measurement
     * plus its probe is two cores per profile. Six probes on top of the pool is well under the
     * thirty-two that used to kill the process.
     */
    private const val MAX_CONCURRENT_PROBES = 6

    private val probeSlots = Semaphore(MAX_CONCURRENT_PROBES)

    suspend fun <T> run(configType: EConfigType, block: suspend () -> T): T {
        // Custom profiles bypass speed-test trimming and start complete Xray configs.
        // Parallel teardown can abort the native probe process, so serialize their
        // JNI measurements globally across batches.
        return if (configType == EConfigType.CUSTOM) {
            customConfigMutex.withLock { measurementSlots.withPermit { block() } }
        } else {
            measurementSlots.withPermit { block() }
        }
    }

    /**
     * Runs a probe on a worker of its own, waiting for a free slot.
     *
     * The block is blocking native work lasting seconds, so both the wait and the call happen off
     * the caller's dispatcher; otherwise a batch would spend its time parked here instead of
     * measuring the next profile.
     */
    suspend fun <T> probeCountry(block: () -> T): T =
        withContext(Dispatchers.IO) {
            probeSlots.withPermit { block() }
        }
}

private data class RealPingMeasurement(val delayMillis: Long, val country: String? = null)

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
    private val dispatcher = Executors.newFixedThreadPool(if (onlyTcp) concurrency * 2 else concurrency).asCoroutineDispatcher()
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
                        onEvent(RealPingEvent.Result(guid, result.delayMillis, result.country))
                    }
                } catch (_: Throwable) {
                    // ignore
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
        try {
            dispatcher.close()
        } catch (_: Throwable) {
            // ignore
        }
    }

    private suspend fun startRealPing(guid: String): RealPingMeasurement {
        val retFailure = -1L
        CrashLog.event("measure start $guid")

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
            CrashLog.event("measure JNI begin $guid")
            val delay = CoreNativeManager.measureOutboundDelay(configResult.content, SettingsManager.getDelayTestUrl())
            CrashLog.event("measure JNI end $guid delay=$delay")
            if (delay < 0) {
                return@run RealPingMeasurement(delay)
            }
            // A successful real connection is probed through the same config to observe the
            // actual egress IP's country; TCPing-only batches never reach this point.
            CrashLog.event("country probe begin $guid")
            val country = RealPingExecutionLimiter.probeCountry {
                OutboundCountryProbe.probe(configResult.content, guid)
            }
            CrashLog.event("country probe end $guid country=$country")
            RealPingMeasurement(delay, country)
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
