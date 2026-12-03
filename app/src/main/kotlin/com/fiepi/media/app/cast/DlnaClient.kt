package com.fiepi.media.app.cast

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class DlnaClient(
    private val context: Context
) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(3500, TimeUnit.MILLISECONDS)
        .build()

    private val xmlMediaType = "text/xml; charset=\"utf-8\"".toMediaType()

    suspend fun discoverDevices(timeoutMs: Long = 2800L): List<CastDevice> = withContext(Dispatchers.IO) {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val multicastLock = wifiManager?.createMulticastLock("isekai_dlna_discover")?.apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }

        val lanNetwork = findActiveLanNetwork()
        val lanInterfaces = findLanMulticastInterfaces()
        val locations = ConcurrentHashMap.newKeySet<String>()

        try {
            val targets = listOf(
                "urn:schemas-upnp-org:service:AVTransport:1",
                "urn:schemas-upnp-org:device:MediaRenderer:1",
                "upnp:rootdevice",
                "ssdp:all"
            )
            val packets = targets.map { st ->
                DlnaProtocol.buildMSearchPacket(st).toByteArray(Charsets.UTF_8)
            }
            val group = InetAddress.getByName("239.255.255.250")

            if (lanInterfaces.isNotEmpty()) {
                coroutineScope {
                    lanInterfaces.map { (iface, ipv4) ->
                        async(Dispatchers.IO) {
                            runSsdpSearch(
                                bindAddress = ipv4,
                                networkInterface = iface,
                                lanNetwork = lanNetwork,
                                group = group,
                                packets = packets,
                                timeoutMs = timeoutMs,
                                locations = locations
                            )
                        }
                    }.awaitAll()
                }
            } else {
                runSsdpSearch(
                    bindAddress = null,
                    networkInterface = null,
                    lanNetwork = lanNetwork,
                    group = group,
                    packets = packets,
                    timeoutMs = timeoutMs,
                    locations = locations
                )
            }
        } catch (_: Exception) {
        } finally {
            runCatching {
                if (multicastLock?.isHeld == true) {
                    multicastLock.release()
                }
            }
        }

        val lanClient = lanNetwork?.let { net ->
            runCatching {
                httpClient.newBuilder()
                    .socketFactory(net.socketFactory)
                    .build()
            }.getOrNull()
        }

        val fetched = coroutineScope {
            locations.map { location ->
                async(Dispatchers.IO) {
                    (lanClient?.let { client -> fetchDeviceDescription(location, client) }
                        ?: fetchDeviceDescription(location, httpClient))
                }
            }.awaitAll()
        }

        val results = LinkedHashMap<String, CastDevice>()
        for (device in fetched) {
            if (device != null) {
                results[device.id] = device
            }
        }
        results.values.toList()
    }

    private fun runSsdpSearch(
        bindAddress: Inet4Address?,
        networkInterface: NetworkInterface?,
        lanNetwork: Network?,
        group: InetAddress,
        packets: List<ByteArray>,
        timeoutMs: Long,
        locations: MutableSet<String>
    ) {
        runCatching {
            val socket = if (bindAddress != null) {
                MulticastSocket(InetSocketAddress(bindAddress, 0))
            } else {
                MulticastSocket()
            }
            socket.use { sock ->
                if (networkInterface != null) {
                    runCatching { sock.networkInterface = networkInterface }
                }
                if (lanNetwork != null) {
                    runCatching { lanNetwork.bindSocket(sock) }
                }
                sock.broadcast = true
                runCatching { sock.timeToLive = 4 }
                sock.soTimeout = 300

                fun sendBurst() {
                    for (data in packets) {
                        val packet = DatagramPacket(data, data.size, group, 1900)
                        runCatching { sock.send(packet) }
                    }
                }

                val startTime = System.currentTimeMillis()
                val deadline = startTime + timeoutMs
                var secondBurstSent = false
                sendBurst()

                val buf = ByteArray(4096)
                while (System.currentTimeMillis() < deadline) {
                    val now = System.currentTimeMillis()
                    if (!secondBurstSent && now - startTime >= 450L) {
                        secondBurstSent = true
                        sendBurst()
                    }
                    val recv = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(recv)
                        val text = String(recv.data, recv.offset, recv.length, Charsets.UTF_8)
                        DlnaProtocol.parseSsdpLocation(text)?.let { locations.add(it) }
                    } catch (_: SocketTimeoutException) {
                        // Continue waiting until deadline
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun findActiveLanNetwork(): Network? {
        return runCatching {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching null
            val candidates = buildList {
                cm.activeNetwork?.let { add(it) }
                cm.allNetworks.forEach { add(it) }
            }.distinct()

            candidates.firstOrNull { network ->
                val caps = cm.getNetworkCapabilities(network) ?: return@firstOrNull false
                val hasLanTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                val notVpn = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                hasLanTransport && notVpn
            }
        }.getOrNull()
    }

    private fun findLanMulticastInterfaces(): List<Pair<NetworkInterface, Inet4Address>> {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { iface ->
                    if (!iface.isUp || iface.isLoopback || iface.isVirtual) return@filter false
                    val name = iface.name.lowercase()
                    val excluded = listOf("tun", "ppp", "rmnet", "ccmni", "dummy", "lo")
                    excluded.none { prefix -> name.startsWith(prefix) }
                }
                .sortedBy { iface ->
                    val name = iface.name.lowercase()
                    when {
                        name.startsWith("wlan") || name.startsWith("wifi") -> 0
                        name.startsWith("eth") -> 1
                        else -> 2
                    }
                }

            val pairs = mutableListOf<Pair<NetworkInterface, Inet4Address>>()
            for (iface in interfaces) {
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        pairs.add(iface to addr)
                    }
                }
            }
            pairs
        }.getOrDefault(emptyList())
    }

    private fun fetchDeviceDescription(locationUrl: String, client: OkHttpClient): CastDevice? {
        return runCatching {
            val req = Request.Builder().url(locationUrl).get().build()
            client.newCall(req).execute().use { resp ->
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
