package com.fiepi.media.app.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DlnaProtocolTest {

    @Test
    fun parseSsdpLocation_extractsCaseInsensitiveHeader() {
        val raw = "HTTP/1.1 200 OK\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\nlocation: http://192.168.1.50:49152/description.xml\r\n\r\n"
        assertEquals("http://192.168.1.50:49152/description.xml", DlnaProtocol.parseSsdpLocation(raw))
    }

    @Test
    fun parseDeviceDescription_resolvesRelativeControlUrls() {
        val xml = """
            <?xml version="1.0"?>
            <root xmlns="urn:schemas-upnp-org:device-1-0">
              <device>
                <friendlyName>Honor Vision X1</friendlyName>
                <UDN>uuid:1234-5678</UDN>
                <serviceList>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                    <controlURL>/upnp/control/AVTransport1</controlURL>
                  </service>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                    <controlURL>/upnp/control/RenderingControl1</controlURL>
                  </service>
                </serviceList>
              </device>
            </root>
        """.trimIndent()

        val parsed = DlnaProtocol.parseDeviceDescription(xml, "http://192.168.1.50:49152/desc.xml")
        assertNotNull(parsed)
        assertEquals("Honor Vision X1", parsed?.friendlyName)
        assertEquals("uuid:1234-5678", parsed?.udn)
        assertEquals("http://192.168.1.50:49152/upnp/control/AVTransport1", parsed?.avTransportControlUrl)
        assertEquals("http://192.168.1.50:49152/upnp/control/RenderingControl1", parsed?.renderingControlUrl)
    }

    @Test
    fun buildDidlLiteMetadata_escapesSpecialCharsAndIncludesSrtSubtitle() {
        val didl = DlnaProtocol.buildDidlLiteMetadata(
            title = "Ep 01 <Test & Fun>",
            videoUrl = "http://192.168.1.10:9000/cast/tok/video/ep.mkv?a=1&b=2",
            mimeType = "video/x-matroska",
            srtSubtitleUrl = "http://192.168.1.10:9000/cast/tok/subtitle/1/ep.srt"
        )
        assertTrue(didl.contains("&lt;Test &amp; Fun&gt;"))
        assertTrue(didl.contains("sec:CaptionInfoEx sec:type=\"srt\""))
        assertTrue(didl.contains("http://192.168.1.10:9000/cast/tok/subtitle/1/ep.srt"))
    }

    @Test
    fun dlnaTime_roundTripAndParse() {
        assertEquals("01:05:23", DlnaProtocol.formatDlnaTime(3923_000L))
        assertEquals(3923_000L, DlnaProtocol.parseDlnaTimeMs("01:05:23.450"))
        assertEquals(0L, DlnaProtocol.parseDlnaTimeMs("NOT_IMPLEMENTED"))
    }

    @Test
    fun parsePositionAndTransportResponses() {
        val posXml = """
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
              <s:Body><u:GetPositionInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
                <TrackDuration>00:24:10</TrackDuration>
                <RelTime>00:05:30</RelTime>
              </u:GetPositionInfoResponse></s:Body>
            </s:Envelope>
        """.trimIndent()
        val info = DlnaProtocol.parsePositionInfoResponse(posXml)
        assertEquals(330_000L, info.positionMs)
        assertEquals(1_450_000L, info.durationMs)

        val stateXml = "<CurrentTransportState>PLAYING</CurrentTransportState>"
        assertEquals("PLAYING", DlnaProtocol.parseTransportState(stateXml))
    }
}
