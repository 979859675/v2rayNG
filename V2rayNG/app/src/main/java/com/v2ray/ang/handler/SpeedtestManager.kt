package com.v2ray.ang.handler

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.IPAPIInfo
import com.v2ray.ang.dto.UrlContentRequest
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.LogUtil
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException

object SpeedtestManager {

    data class RemoteEndpointInfo(
        val country: String?,
        val ipAddress: String?,
    )

    /**
     * Measures the time taken to establish a TCP connection to a given URL and port.
     *
     * @param url The URL to connect to.
     * @param port The port to connect to.
     * @return The connection time in milliseconds, or -1 if the connection failed.
     */
    fun socketConnectTime(url: String, port: Int, timeoutMs: Int = 1500): Long {
        var socket: Socket? = null
        val start = System.currentTimeMillis()

        try {
            socket = Socket()
            socket.connect(InetSocketAddress(url, port), timeoutMs)

            return System.currentTimeMillis() - start
        } catch (e: UnknownHostException) {
            LogUtil.e(AppConfig.TAG, "Unknown host: $url", e)
        } catch (e: IOException) {
            LogUtil.e(AppConfig.TAG, "socketConnectTime IOException: ${e.message}")
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to establish socket connection to $url:$port", e)
        } finally {
            socket?.let { s ->
                try {
                    if (!s.isClosed) {
                        s.close()
                    }
                } catch (closeEx: IOException) {
                }
            }
        }
        return -1
    }

    /** Probes the egress IP through the currently running core's local HTTP port. */
    fun getRemoteIPInfo(): RemoteEndpointInfo? = getRemoteIPInfo(
        httpPort = SettingsManager.getHttpPort(),
        proxyUsername = SettingsManager.getSocksUsername(),
        proxyPassword = SettingsManager.getSocksPassword(),
    )

    /**
     * Probes the egress IP through an explicit local HTTP port.
     * Real-ping batches call this with the isolated probe core's port instead of the active daemon's port.
     */
    fun getRemoteIPInfo(httpPort: Int, proxyUsername: String? = null, proxyPassword: String? = null): RemoteEndpointInfo? {
        val url = MmkvManager.decodeSettingsString(AppConfig.PREF_IP_API_URL)
            .takeIf { !it.isNullOrBlank() } ?: AppConfig.IP_API_URL

        if (httpPort == 0) return null
        val content = HttpUtil.getUrlContent(
            UrlContentRequest(
                url = url,
                timeout = 5000,
                httpPort = httpPort,
                proxyUsername = proxyUsername,
                proxyPassword = proxyPassword
            )
        ) ?: return null
        return parseEndpointInfo(content)
    }

    /** Reads the egress country from an IP API response; the shape varies by deployment. */
    internal fun parseEndpointInfo(content: String): RemoteEndpointInfo? {
        val ipInfo = JsonUtil.fromJsonSafe(content, IPAPIInfo::class.java) ?: return null

        val ip = listOf(
            ipInfo.ip,
            ipInfo.clientIp,
            ipInfo.ip_addr,
            ipInfo.query
        ).firstOrNull { !it.isNullOrBlank() }

        val country = listOf(
            ipInfo.country_code,
            ipInfo.country,
            ipInfo.countryCode,
            ipInfo.location?.country_code,
            ipInfo.country_name
        ).firstOrNull { !it.isNullOrBlank() }

        // Gson parses stray text into an object whose fields are all null; treating that as a
        // valid answer is what let a failed probe look like a real country.
        if (ip.isNullOrBlank() && country.isNullOrBlank()) return null

        return RemoteEndpointInfo(
            country = country,
            ipAddress = ip,
        )
    }
}
