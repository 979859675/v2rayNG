package com.v2ray.ang.core

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.v2ray.ang.AppConfig
import com.v2ray.ang.handler.SpeedtestManager
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.LogUtil
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger

/**
 * Owns only the short-lived Xray instances used to observe the egress country of one real-ping
 * config. `CoreServiceManager` owns the long-lived VPN/proxy/root daemon; instances here are
 * started and closed inside a single probe and never change that daemon's state.
 *
 * The country comes from a real request to the configured IP API routed through that config's
 * outbounds. It is never derived from the config's address, remarks, or subscription name.
 */
object OutboundCountryProbe {
    private const val PROBE_INBOUND_TAG = "real-ping-country-probe"
    private const val PROBE_PORT_BASE = 20808
    private const val PROBE_PORT_SPAN = 256

    private val portCursor = AtomicInteger(0)
    private val portLock = Any()
    private val portsInUse = HashSet<Int>()
    // gomobile's NewCoreController registers a process-wide log handler; serialize its creation.
    private val controllerLock = Any()

    /**
     * Caps how many short-lived Xray instances exist at once.
     *
     * A real-ping batch already runs `concurrency` delay measurements, and each one adds a
     * second full Xray instance for the country probe. With 16 workers that is 32 live Go
     * runtimes, which is enough for the system to kill the app mid-test.
     */
    private const val MAX_CONCURRENT_PROBES = 2
    private val probeSlots = java.util.concurrent.Semaphore(MAX_CONCURRENT_PROBES, true)

    /**
     * How long a probe waits for a free slot. Waiting is deliberate: returning null when the
     * slots are busy silently dropped the country for two thirds of a 122-profile batch.
     * Giving up only after this long keeps a stuck batch finite.
     */
    private const val PROBE_SLOT_TIMEOUT_MS = 20_000L

    /**
     * Returns the raw country reported by the IP API for `speedtestConfigJson`, or null when the
     * probe cannot be completed. A failure leaves no country rather than a guessed one.
     */
    fun probe(speedtestConfigJson: String, guid: String): String? {
        val port = acquirePort() ?: return null
        // Queue for a slot instead of giving up: skipping the probe is what left most profiles
        // without a country. The wait is bounded so one stalled core cannot block the batch.
        val acquired = runCatching {
            probeSlots.tryAcquire(PROBE_SLOT_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        if (!acquired) {
            releasePort(port)
            LogUtil.w(AppConfig.TAG, "RealPing egress-country probe: no slot for guid=$guid")
            return null
        }
        var controller: CoreController? = null
        try {
            val probeConfig = buildProbeConfig(speedtestConfigJson, port)
            if (probeConfig == null) {
                LogUtil.w(AppConfig.TAG, "RealPing egress-country probe: unusable speedtest config for guid=$guid")
                return null
            }
            val probeController = synchronized(controllerLock) {
                CoreNativeManager.newCoreController(ProbeCallback())
            }
            controller = probeController
            probeController.startLoop(probeConfig, 0)
            return SpeedtestManager.getCountryViaSocksPort(port)
        } catch (error: Exception) {
            LogUtil.e(AppConfig.TAG, "RealPing egress-country probe failed for guid=$guid", error)
            return null
        } finally {
            try {
                controller?.stopLoop()
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "RealPing egress-country probe cleanup failed for guid=$guid", error)
            }
            releasePort(port)
            probeSlots.release()
        }
    }

    /**
     * Replaces every inbound with a loopback HTTP inbound, so the probe request is dispatched by
     * this config's outbounds. Normal speedtest configs already have no inbounds or routing rules;
     * custom configs keep their own routing rules, which is the routing a real user would get.
     */
    internal fun buildProbeConfig(speedtestConfigJson: String, port: Int): String? {
        val root = runCatching {
            JsonParser.parseString(speedtestConfigJson).takeIf { it.isJsonObject }?.asJsonObject
        }.getOrNull() ?: return null
        // SOCKS instead of HTTP: a bare HTTP inbound needs Proxy-Authorization handling on
        // both sides, and getting it wrong silently routed the request through whatever proxy
        // Android had configured, so every profile reported the same country.
        val inbound = JsonObject().apply {
            addProperty("tag", PROBE_INBOUND_TAG)
            addProperty("listen", AppConfig.LOOPBACK)
            addProperty("port", port)
            addProperty("protocol", "socks")
            add("settings", JsonObject().apply { addProperty("auth", "noauth") })
        }
        root.add("inbounds", JsonArray().apply { add(inbound) })
        return JsonUtil.toJson(root)
    }

    private fun acquirePort(): Int? {
        synchronized(portLock) {
            repeat(PROBE_PORT_SPAN) {
                val offset = Math.floorMod(portCursor.getAndIncrement(), PROBE_PORT_SPAN)
                val port = PROBE_PORT_BASE + offset
                if (port !in portsInUse && isPortFree(port)) {
                    portsInUse.add(port)
                    return port
                }
            }
            return null
        }
    }

    private fun isPortFree(port: Int): Boolean = try {
        ServerSocket(port, 1, InetAddress.getByName(AppConfig.LOOPBACK)).use { true }
    } catch (_: IOException) {
        false
    }

    private fun releasePort(port: Int) {
        synchronized(portLock) {
            portsInUse.remove(port)
        }
    }

    private class ProbeCallback : CoreCallbackHandler {
        override fun startup(): Long = 0
        override fun shutdown(): Long = 0
        override fun onEmitStatus(l: Long, s: String?): Long = 0
    }
}
