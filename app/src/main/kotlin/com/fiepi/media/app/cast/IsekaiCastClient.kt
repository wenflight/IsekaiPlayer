package com.fiepi.media.app.cast

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.fiepi.media.cast.protocol.CastCommandRequest
import com.fiepi.media.cast.protocol.CastDeviceInfo
import com.fiepi.media.cast.protocol.CastJson
import com.fiepi.media.cast.protocol.CastLoadRequest
import com.fiepi.media.cast.protocol.CastPlaybackState
import com.fiepi.media.cast.protocol.ISEKAI_CAST_DEFAULT_PORT
import com.fiepi.media.cast.protocol.ISEKAI_CAST_SERVICE_TYPE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class IsekaiCastClient(
    private val context: Context
) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun discoverDevices(timeoutMs: Long = 2500L): List<CastDevice> = withContext(Dispatchers.IO) {
        val nsdManager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
            ?: return@withContext emptyList()
        val found = ConcurrentHashMap<String, CastDevice>()

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        val host = resolved.host?.hostAddress ?: return
                        val port = resolved.port.takeIf { it > 0 } ?: ISEKAI_CAST_DEFAULT_PORT
                        val device = CastDevice(
                            id = "isekai:${resolved.serviceName}@$host:$port",
                            name = resolved.serviceName.ifBlank { "IsekaiCast TV" },
                            host = host,
                            port = port,
                            type = CastDeviceType.ISEKAI_CAST
                        )
                        found[device.id] = device
                    }
                })
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }

        val started = runCatching {
            nsdManager.discoverServices(ISEKAI_CAST_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
            true
        }.getOrDefault(false)

        if (started) {
            delay(timeoutMs)
            runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
        }

        // Enrich with /api/info when reachable
        found.values.map { raw ->
            probeHost(raw.host, raw.port) ?: raw
        }
    }

    suspend fun probeManualHost(hostInput: String): CastDevice? = withContext(Dispatchers.IO) {
        val cleaned = hostInput.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .substringBefore('/')
        if (cleaned.isBlank()) return@withContext null

        val host: String
        val port: Int
        if (cleaned.contains(':')) {
            host = cleaned.substringBefore(':').trim()
            port = cleaned.substringAfter(':').trim().toIntOrNull() ?: ISEKAI_CAST_DEFAULT_PORT
        } else {
            host = cleaned
            port = ISEKAI_CAST_DEFAULT_PORT
        }
        if (host.isBlank()) return@withContext null
        probeHost(host, port)
    }

    private fun probeHost(host: String, port: Int): CastDevice? {
        return runCatching {
            val req = Request.Builder()
                .url("http://$host:$port/api/info")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val info = CastJson.decodeFromString(CastDeviceInfo.serializer(), resp.body.string())
                CastDevice(
                    id = "isekai:${info.id}",
                    name = info.name.ifBlank { "IsekaiCast TV" },
                    host = host,
                    port = info.port.takeIf { it > 0 } ?: port,
                    type = CastDeviceType.ISEKAI_CAST
                )
            }
        }.getOrNull()
    }

    suspend fun load(device: CastDevice, request: CastLoadRequest): CastPlaybackState? =
        withContext(Dispatchers.IO) {
            postJson(
                url = "http://${device.host}:${device.port}/api/load",
                bodyJson = CastJson.encodeToString(CastLoadRequest.serializer(), request)
            )
        }

    suspend fun sendCommand(device: CastDevice, command: CastCommandRequest): CastPlaybackState? =
        withContext(Dispatchers.IO) {
            postJson(
                url = "http://${device.host}:${device.port}/api/command",
                bodyJson = CastJson.encodeToString(CastCommandRequest.serializer(), command)
            )
        }

    suspend fun getState(device: CastDevice): CastPlaybackState? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("http://${device.host}:${device.port}/api/state")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                CastJson.decodeFromString(CastPlaybackState.serializer(), resp.body.string())
            }
        }.getOrNull()
    }

    private fun postJson(url: String, bodyJson: String): CastPlaybackState? {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .post(bodyJson.toRequestBody(jsonMediaType))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                CastJson.decodeFromString(CastPlaybackState.serializer(), resp.body.string())
            }
        }.getOrNull()
    }
}
