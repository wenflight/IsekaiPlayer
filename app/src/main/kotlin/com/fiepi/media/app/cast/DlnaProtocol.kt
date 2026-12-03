package com.fiepi.media.app.cast

import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.net.URI
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

data class DlnaParsedDevice(
    val udn: String,
    val friendlyName: String,
    val avTransportControlUrl: String?,
    val avTransportServiceType: String,
    val renderingControlUrl: String?,
    val renderingServiceType: String
)

data class DlnaPositionInfo(
    val positionMs: Long,
    val durationMs: Long
)

object DlnaProtocol {

    private const val DEFAULT_AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"
    private const val DEFAULT_RENDERING = "urn:schemas-upnp-org:service:RenderingControl:1"

    fun buildMSearchPacket(searchTarget: String): String {
        return buildString {
            append("M-SEARCH * HTTP/1.1\r\n")
            append("HOST: 239.255.255.250:1900\r\n")
            append("MAN: \"ssdp:discover\"\r\n")
            append("MX: 2\r\n")
            append("ST: ").append(searchTarget).append("\r\n")
            append("\r\n")
        }
    }

    fun parseSsdpLocation(rawResponse: String): String? {
        for (line in rawResponse.lines()) {
            val idx = line.indexOf(':')
            if (idx > 0) {
                val key = line.substring(0, idx).trim()
                if (key.equals("LOCATION", ignoreCase = true)) {
                    return line.substring(idx + 1).trim().takeIf { it.isNotEmpty() }
                }
            }
        }
        return null
    }

    fun parseDeviceDescription(xml: String, locationUrl: String): DlnaParsedDevice? {
        return runCatching {
            val cleaned = xml.trimStart('\uFEFF').trim()
            if (cleaned.isEmpty()) return@runCatching null
            if (cleaned.contains("<!DOCTYPE", ignoreCase = true) ||
                cleaned.contains("<!ENTITY", ignoreCase = true)
            ) {
                return@runCatching null
            }

            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                runCatching { isExpandEntityReferences = false }
            }
            val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(cleaned)))
            val root = doc.documentElement ?: return@runCatching null

            val urlBaseText = firstElementText(root, "URLBase")?.takeIf { it.isNotBlank() }
            val baseUri = URI.create(urlBaseText ?: locationUrl)

            val friendlyName = firstElementText(root, "friendlyName")?.takeIf { it.isNotBlank() }
                ?: baseUri.host
                ?: "DLNA Device"
            val udn = firstElementText(root, "UDN")?.takeIf { it.isNotBlank() } ?: locationUrl

            var avUrl: String? = null
            var avType = DEFAULT_AV_TRANSPORT
            var rcUrl: String? = null
            var rcType = DEFAULT_RENDERING

            val allNodes = root.getElementsByTagName("*")
            for (i in 0 until allNodes.length) {
                val node = allNodes.item(i) as? Element ?: continue
                if (!elementLocalName(node).equals("service", ignoreCase = true)) continue
                val serviceType = firstElementText(node, "serviceType") ?: continue
                val controlUrl = firstElementText(node, "controlURL") ?: continue
                val resolvedUrl = resolveUrl(baseUri, controlUrl)

                when {
                    serviceType.contains("AVTransport", ignoreCase = true) && avUrl == null -> {
                        avUrl = resolvedUrl
                        avType = serviceType
                    }
                    serviceType.contains("RenderingControl", ignoreCase = true) && rcUrl == null -> {
                        rcUrl = resolvedUrl
                        rcType = serviceType
                    }
                }
            }

            if (avUrl == null) return@runCatching null

            DlnaParsedDevice(
                udn = udn,
                friendlyName = friendlyName,
                avTransportControlUrl = avUrl,
                avTransportServiceType = avType,
                renderingControlUrl = rcUrl,
                renderingServiceType = rcType
            )
        }.getOrNull()
    }

    private fun elementLocalName(element: Element): String {
        return element.localName ?: element.nodeName.substringAfter(':')
    }

    private fun resolveUrl(baseUri: URI, controlUrl: String): String {
        val trimmed = controlUrl.trim()
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return trimmed
        }
        return baseUri.resolve(trimmed).toString()
    }

    private fun firstElementText(parent: Element, tagName: String): String? {
        val list = parent.getElementsByTagName("*")
        for (i in 0 until list.length) {
            val node = list.item(i) as? Element ?: continue
            if (elementLocalName(node).equals(tagName, ignoreCase = true)) {
                return node.textContent?.trim()
            }
        }
        return null
    }

    fun buildDidlLiteMetadata(
        title: String,
        videoUrl: String,
        mimeType: String,
        srtSubtitleUrl: String? = null
    ): String {
        val safeTitle = escapeXml(title)
        val safeVideoUrl = escapeXml(videoUrl)
        val safeMime = escapeXml(mimeType.ifBlank { "video/mp4" })
        val safeSub = srtSubtitleUrl?.takeIf { it.isNotBlank() }?.let(::escapeXml)

        return buildString {
            append("""<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" """)
            append("""xmlns:dc="http://purl.org/dc/elements/1.1/" """)
            append("""xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" """)
            append("""xmlns:sec="http://www.sec.co.kr/" """)
            append("""xmlns:pv="http://www.pv.com/pvns/">""")
            append("""<item id="0" parentID="-1" restricted="1">""")
            append("<dc:title>").append(safeTitle).append("</dc:title>")
            append("<upnp:class>object.item.videoItem</upnp:class>")
            append("""<res protocolInfo="http-get:*:$safeMime:DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000">""")
            append(safeVideoUrl)
            append("</res>")
            if (safeSub != null) {
                append("""<res protocolInfo="http-get:*:text/srt:*">""").append(safeSub).append("</res>")
                append("""<sec:CaptionInfoEx sec:type="srt">""").append(safeSub).append("</sec:CaptionInfoEx>")
                append("<pv:subtitleFileUri>").append(safeSub).append("</pv:subtitleFileUri>")
            }
            append("</item></DIDL-Lite>")
        }
    }

    fun buildSetAvTransportUriSoap(
        serviceType: String,
        videoUrl: String,
        title: String,
        mimeType: String,
        srtSubtitleUrl: String? = null
    ): String {
        val didl = buildDidlLiteMetadata(title, videoUrl, mimeType, srtSubtitleUrl)
        return buildSoapEnvelope(
            serviceType = serviceType,
            action = "SetAVTransportURI",
            body = """
                <InstanceID>0</InstanceID>
                <CurrentURI>${escapeXml(videoUrl)}</CurrentURI>
                <CurrentURIMetaData>${escapeXml(didl)}</CurrentURIMetaData>
            """.trimIndent()
        )
    }

    fun buildSimpleTransportSoap(serviceType: String, action: String): String {
        val extra = if (action == "Play") "<Speed>1</Speed>" else ""
        return buildSoapEnvelope(
            serviceType = serviceType,
            action = action,
            body = "<InstanceID>0</InstanceID>$extra"
        )
    }

    fun buildSeekSoap(serviceType: String, positionMs: Long): String {
        return buildSoapEnvelope(
            serviceType = serviceType,
            action = "Seek",
            body = """
                <InstanceID>0</InstanceID>
                <Unit>REL_TIME</Unit>
                <Target>${formatDlnaTime(positionMs)}</Target>
            """.trimIndent()
        )
    }

    fun buildSetVolumeSoap(serviceType: String, volumePercent: Int): String {
        val clamped = volumePercent.coerceIn(0, 100)
        return buildSoapEnvelope(
            serviceType = serviceType,
            action = "SetVolume",
            body = """
                <InstanceID>0</InstanceID>
                <Channel>Master</Channel>
                <DesiredVolume>$clamped</DesiredVolume>
            """.trimIndent()
        )
    }

    fun buildGetVolumeSoap(serviceType: String): String {
        return buildSoapEnvelope(
            serviceType = serviceType,
            action = "GetVolume",
            body = "<InstanceID>0</InstanceID><Channel>Master</Channel>"
        )
    }

    fun parsePositionInfoResponse(xml: String): DlnaPositionInfo {
        val relTime = extractXmlTag(xml, "RelTime")?.let(::parseDlnaTimeMs) ?: 0L
        val duration = extractXmlTag(xml, "TrackDuration")?.let(::parseDlnaTimeMs) ?: 0L
        return DlnaPositionInfo(positionMs = relTime, durationMs = duration)
    }

    fun parseTransportState(xml: String): String? {
        return extractXmlTag(xml, "CurrentTransportState")
    }

    fun parseVolumeResponse(xml: String): Int? {
        return extractXmlTag(xml, "CurrentVolume")?.toIntOrNull()?.coerceIn(0, 100)
    }

    fun formatDlnaTime(millis: Long): String {
        val totalSeconds = (millis.coerceAtLeast(0L)) / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }

    fun parseDlnaTimeMs(text: String): Long {
        val clean = text.trim()
        if (clean.isEmpty() || clean.equals("NOT_IMPLEMENTED", ignoreCase = true)) return 0L
        val mainPart = clean.substringBefore('.')
        val parts = mainPart.split(':')
        if (parts.size != 3) return 0L
        val h = parts[0].toLongOrNull() ?: return 0L
        val m = parts[1].toLongOrNull() ?: return 0L
        val s = parts[2].toLongOrNull() ?: return 0L
        return ((h * 3600L) + (m * 60L) + s) * 1000L
    }

    fun escapeXml(text: String): String {
        return buildString(text.length + 16) {
            for (ch in text) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&apos;")
                    else -> append(ch)
                }
            }
        }
    }

    private fun extractXmlTag(xml: String, tagName: String): String? {
        val regex = Regex("<(?:[\\w-]+:)?$tagName(?:\\s[^>]*)?>([^<]*)</(?:[\\w-]+:)?$tagName>", RegexOption.IGNORE_CASE)
        return regex.find(xml)?.groupValues?.getOrNull(1)?.trim()
    }

    private fun buildSoapEnvelope(serviceType: String, action: String, body: String): String {
        return """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:$action xmlns:u="$serviceType">
      $body
    </u:$action>
  </s:Body>
</s:Envelope>"""
    }
}
