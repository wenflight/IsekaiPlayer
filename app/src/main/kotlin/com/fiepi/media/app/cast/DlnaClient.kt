package com.fiepi.media.app.cast

import android.content.Context
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.TimeUnit

class DlnaClient(
    private val context: Context
) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    private val xmlMediaType = "text/xml; charset=\"utf-8\"".toMediaType()

    suspend fun discoverDevices(timeoutMs: Long = 2500L): List<CastDevice> = withContext(Dispatchers.IO) {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val multicastLock = wifiManager?.createMulticastLock("isekai_dlna_discover")?.apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }

        val locations = LinkedHashSet<String>()
        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 450
                val group = InetAddress.getByName("239.255.255.250")
                val targets = listOf(
                    "urn:schemas-upnp-org:service:AVTransport:1",
                    "urn:schemas-upnp-org:device:MediaRenderer:1"
                )
                for (st in targets) {
                    val data = DlnaProtocol.buildMSearchPacket(st).toByteArray(Charsets.UTF_8)
                    val packet = DatagramPacket(data, data.size, group, 1900)
                    runCatching { socket.send(packet) }
                }

                val deadline = System.currentTimeMillis() + timeoutMs
                val buf = ByteArray(4096)
                while (System.currentTimeMillis() < deadline) {
                    val recv = DatagramPacket(buf, buf.size)
                    try {
                        socket.receive(recv)
                        val text = String(recv.data, recv.offset, recv.length, Charsets.UTF_8)
                        DlnaProtocol.parseSsdpLocation(text)?.let { locations.add(it) }
                    } catch (_: SocketTimeoutException) {
                        // Continue waiting until deadline
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            runCatching {
                if (multicastLock?.isHeld == true) {
                    multicastLock.release()
                }
            }
        }

        val results = LinkedHashMap<String, CastDevice>()
        for (location in locations) {
            val device = fetchDeviceDescription(location) ?: continue
            results[device.id] = device
        }
        results.values.toList()
    }

    private fun fetchDeviceDescription(locationUrl: String): CastDevice? {
        return runCatching {
            val req = Request.Builder().url(locationUrl).get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val body = resp.body.string()
                val parsed = DlnaProtocol.parseDeviceDescription(body, locationUrl) ?: return@runCatching null
                val uri = URI.create(locationUrl)
                CastDevice(
                    id = "dlna:${parsed.udn}",
                    name = parsed.friendlyName,
                    host = uri.host ?: "",
                    port = if (uri.port > 0) uri.port else 80,
                    type = CastDeviceType.DLNA,
                    avTransportControlUrl = parsed.avTransportControlUrl,
                    renderingControlUrl = parsed.renderingControlUrl,
                    avTransportServiceType = parsed.avTransportServiceType,
                    renderingServiceType = parsed.renderingServiceType
                )
            }
        }.getOrNull()
    }

    suspend fun setAvTransportUriAndPlay(
        device: CastDevice,
        videoUrl: String,
        title: String,
        mimeType: String,
        srtSubtitleUrl: String? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val controlUrl = device.avTransportControlUrl ?: return@withContext false
        val setUriSoap = DlnaProtocol.buildSetAvTransportUriSoap(
            serviceType = device.avTransportServiceType,
            videoUrl = videoUrl,
            title = title,
            mimeType = mimeType,
            srtSubtitleUrl = srtSubtitleUrl
        )
        if (!sendSoap(controlUrl, device.avTransportServiceType, "SetAVTransportURI", setUriSoap)) {
            return@withContext false
        }
        val playSoap = DlnaProtocol.buildSimpleTransportSoap(device.avTransportServiceType, "Play")
        sendSoap(controlUrl, device.avTransportServiceType, "Play", playSoap)
    }

    suspend fun play(device: CastDevice): Boolean = simpleTransportAction(device, "Play")

    suspend fun pause(device: CastDevice): Boolean = simpleTransportAction(device, "Pause")

    suspend fun stop(device: CastDevice): Boolean = simpleTransportAction(device, "Stop")

    suspend fun seekTo(device: CastDevice, positionMs: Long): Boolean = withContext(Dispatchers.IO) {
        val controlUrl = device.avTransportControlUrl ?: return@withContext false
        val soap = DlnaProtocol.buildSeekSoap(device.avTransportServiceType, positionMs)
        sendSoap(controlUrl, device.avTransportServiceType, "Seek", soap)
    }

    suspend fun setVolume(device: CastDevice, volumePercent: Int): Boolean = withContext(Dispatchers.IO) {
        val controlUrl = device.renderingControlUrl ?: return@withContext false
        val soap = DlnaProtocol.buildSetVolumeSoap(device.renderingServiceType, volumePercent)
        sendSoap(controlUrl, device.renderingServiceType, "SetVolume", soap)
    }

    suspend fun getVolume(device: CastDevice): Int? = withContext(Dispatchers.IO) {
        val controlUrl = device.renderingControlUrl ?: return@withContext null
        val soap = DlnaProtocol.buildGetVolumeSoap(device.renderingServiceType)
        val xml = sendSoapForResponse(controlUrl, device.renderingServiceType, "GetVolume", soap)
            ?: return@withContext null
        DlnaProtocol.parseVolumeResponse(xml)
    }

    suspend fun getPositionInfo(device: CastDevice): DlnaPositionInfo? = withContext(Dispatchers.IO) {
        val controlUrl = device.avTransportControlUrl ?: return@withContext null
        val soap = DlnaProtocol.buildSimpleTransportSoap(device.avTransportServiceType, "GetPositionInfo")
        val xml = sendSoapForResponse(controlUrl, device.avTransportServiceType, "GetPositionInfo", soap)
            ?: return@withContext null
        DlnaProtocol.parsePositionInfoResponse(xml)
    }

    suspend fun getTransportState(device: CastDevice): String? = withContext(Dispatchers.IO) {
        val controlUrl = device.avTransportControlUrl ?: return@withContext null
        val soap = DlnaProtocol.buildSimpleTransportSoap(device.avTransportServiceType, "GetTransportInfo")
        val xml = sendSoapForResponse(controlUrl, device.avTransportServiceType, "GetTransportInfo", soap)
            ?: return@withContext null
        DlnaProtocol.parseTransportState(xml)
    }

    private suspend fun simpleTransportAction(device: CastDevice, action: String): Boolean =
        withContext(Dispatchers.IO) {
            val controlUrl = device.avTransportControlUrl ?: return@withContext false
            val soap = DlnaProtocol.buildSimpleTransportSoap(device.avTransportServiceType, action)
            sendSoap(controlUrl, device.avTransportServiceType, action, soap)
        }

    private fun sendSoap(
        controlUrl: String,
        serviceType: String,
        action: String,
        soapXml: String
    ): Boolean = sendSoapForResponse(controlUrl, serviceType, action, soapXml) != null

    private fun sendSoapForResponse(
        controlUrl: String,
        serviceType: String,
        action: String,
        soapXml: String
    ): String? {
        return runCatching {
            val req = Request.Builder()
                .url(controlUrl)
                .header("SOAPACTION", "\"$serviceType#$action\"")
                .header("Content-Type", "text/xml; charset=\"utf-8\"")
                .post(soapXml.toRequestBody(xmlMediaType))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body.string() else null
            }
        }.getOrNull()
    }
}
