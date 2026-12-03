from __future__ import annotations

import http.client
import sys
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path
from xml.sax.saxutils import escape as xml_escape

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from isekaicast_win.control_server import WindowsControlServer
from isekaicast_win.dlna import (
    UPNP_AV_TRANSPORT,
    UPNP_CONNECTION_MANAGER,
    UPNP_MEDIA_RENDERER,
    UPNP_RENDERING_CONTROL,
    DlnaService,
    build_msearch_response,
    format_dlna_time,
    parse_didl_metadata,
    parse_dlna_time_ms,
    parse_ssdp_headers,
)
from isekaicast_win.protocol import CastCommandRequest, CastLoadRequest, CastPlaybackState


class _FakeDlnaPlayer:
    def __init__(self) -> None:
        self.state = CastPlaybackState()
        self.last_load: CastLoadRequest | None = None

    def get_state(self) -> CastPlaybackState:
        return self.state

    def load(self, req: CastLoadRequest) -> CastPlaybackState:
        self.last_load = req
        self.state = CastPlaybackState(
            state="playing",
            title=req.title,
            positionMs=req.positionMs,
            durationMs=300_000,
            isPlaying=True,
            playbackSpeed=req.playbackSpeed,
            volume=self.state.volume,
        )
        return self.state

    def execute_command(self, cmd: CastCommandRequest) -> CastPlaybackState:
        if cmd.action == "play":
            if self.state.state != "idle":
                self.state.isPlaying = True
                self.state.state = "playing"
        elif cmd.action == "pause":
            if self.state.state != "idle":
                self.state.isPlaying = False
                self.state.state = "paused"
        elif cmd.action == "seek" and cmd.positionMs is not None:
            self.state.positionMs = cmd.positionMs
        elif cmd.action == "set_speed" and cmd.speed is not None:
            self.state.playbackSpeed = cmd.speed
        elif cmd.action == "set_volume" and cmd.volume is not None:
            self.state.volume = cmd.volume
        return self.state

    def stop(self) -> CastPlaybackState:
        vol = self.state.volume
        self.state = CastPlaybackState(volume=vol)
        return self.state


def _soap_envelope(service_type: str, action: str, inner: str = "") -> str:
    return (
        '<?xml version="1.0" encoding="utf-8"?>'
        '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" '
        's:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">'
        f'<s:Body><u:{action} xmlns:u="{service_type}">{inner}</u:{action}></s:Body>'
        "</s:Envelope>"
    )


def _find_tag_text(xml_text: str, local_name: str) -> str | None:
    root = ET.fromstring(xml_text)
    for elem in root.iter():
        tag = elem.tag.rsplit("}", 1)[-1].rsplit(":", 1)[-1]
        if tag == local_name:
            return elem.text
    return None


class DlnaTest(unittest.TestCase):
    def test_dlna_time_helpers(self) -> None:
        self.assertEqual(format_dlna_time(0), "00:00:00")
        self.assertEqual(format_dlna_time(3661_900), "01:01:01")
        self.assertEqual(parse_dlna_time_ms("00:01:30"), 90_000)
        self.assertEqual(parse_dlna_time_ms("01:02:03.25"), 3723_250)
        self.assertEqual(parse_dlna_time_ms("02:05"), 125_000)
        self.assertEqual(parse_dlna_time_ms("45.5"), 45_500)
        self.assertEqual(parse_dlna_time_ms("NOT_IMPLEMENTED"), 0)

    def test_parse_didl_metadata_extracts_title_and_srt(self) -> None:
        didl = (
            '<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" '
            'xmlns:dc="http://purl.org/dc/elements/1.1/" '
            'xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" '
            'xmlns:sec="http://www.sec.co.kr/" '
            'xmlns:pv="http://www.pv.com/pvns/">'
            '<item id="0" parentID="-1" restricted="1">'
            "<dc:title>Anime Episode 01</dc:title>"
            "<upnp:class>object.item.videoItem</upnp:class>"
            '<res protocolInfo="http-get:*:video/x-matroska:*">http://192.168.0.10:9000/ep01.mkv</res>'
            '<res protocolInfo="http-get:*:text/srt:*">http://192.168.0.10:9000/ep01.srt</res>'
            '<sec:CaptionInfoEx sec:type="srt">http://192.168.0.10:9000/ep01.srt</sec:CaptionInfoEx>'
            "<pv:subtitleFileUri>http://192.168.0.10:9000/ep01.ass</pv:subtitleFileUri>"
            "</item></DIDL-Lite>"
        )
        title, subs = parse_didl_metadata(didl)
        self.assertEqual(title, "Anime Episode 01")
        self.assertEqual([s.url for s in subs], [
            "http://192.168.0.10:9000/ep01.srt",
            "http://192.168.0.10:9000/ep01.ass",
        ])

        title2, subs2 = parse_didl_metadata(xml_escape(didl))
        self.assertEqual(title2, "Anime Episode 01")
        self.assertEqual(len(subs2), 2)

    def test_ssdp_packet_build_and_parse(self) -> None:
        raw = build_msearch_response(
            st=UPNP_MEDIA_RENDERER,
            device_id="win-dlna-1",
            location_url="http://192.168.0.21:8921/dlna/description.xml",
            app_version="1.0.7",
        ).decode("utf-8")
        start, headers = parse_ssdp_headers(raw)
        self.assertEqual(start, "HTTP/1.1 200 OK")
        self.assertEqual(headers["location"], "http://192.168.0.21:8921/dlna/description.xml")
        self.assertEqual(headers["st"], UPNP_MEDIA_RENDERER)
        self.assertEqual(headers["usn"], f"uuid:win-dlna-1::{UPNP_MEDIA_RENDERER}")

    def test_dlna_http_soap_and_gena_end_to_end(self) -> None:
        player = _FakeDlnaPlayer()
        dlna = DlnaService(
            device_id="win-dlna-e2e",
            device_name_getter=lambda: "Windows DLNA Receiver",
            player=player,
            app_version="1.0.7",
        )
        server = WindowsControlServer(
            device_id="win-dlna-e2e",
            device_name_getter=lambda: "Windows DLNA Receiver",
            player=player,
            app_version="1.0.7",
            preferred_port=0,
            dlna_service=dlna,
        )
        port = server.start()

        def http_req(method: str, path: str, body: str = "", headers: dict[str, str] | None = None) -> tuple[int, dict[str, str], str]:
            conn = http.client.HTTPConnection("127.0.0.1", port, timeout=4)
            try:
                conn.request(method, path, body=body.encode("utf-8") if body else None, headers=headers or {})
                resp = conn.getresponse()
                text = resp.read().decode("utf-8")
                hdrs = {k.lower(): v for k, v in resp.getheaders()}
                return resp.status, hdrs, text
            finally:
                conn.close()

        def soap(service: str, st: str, action: str, inner: str = "") -> tuple[int, str]:
            status, _, text = http_req(
                "POST",
                f"/dlna/control/{service}",
                body=_soap_envelope(st, action, inner),
                headers={
                    "Content-Type": 'text/xml; charset="utf-8"',
                    "SOAPACTION": f'"{st}#{action}"',
                },
            )
            return status, text

        try:
            # 1. Device description & SCPDs
            code, _, desc_xml = http_req("GET", "/dlna/description.xml")
            self.assertEqual(code, 200)
            desc_root = ET.fromstring(desc_xml)
            self.assertEqual(_find_tag_text(desc_xml, "friendlyName"), "Windows DLNA Receiver")
            self.assertIn(UPNP_MEDIA_RENDERER, desc_xml)
            service_types = [
                elem.text for elem in desc_root.iter() if elem.tag.rsplit("}", 1)[-1] == "serviceType"
            ]
            self.assertEqual(
                set(service_types),
                {UPNP_AV_TRANSPORT, UPNP_RENDERING_CONTROL, UPNP_CONNECTION_MANAGER},
            )

            for scpd_path in (
                "/dlna/scpd/AVTransport.xml",
                "/dlna/scpd/RenderingControl.xml",
                "/dlna/scpd/ConnectionManager.xml",
            ):
                sc_code, _, sc_xml = http_req("GET", scpd_path)
                self.assertEqual(sc_code, 200)
                ET.fromstring(sc_xml)

            # 2. GENA SUBSCRIBE / UNSUBSCRIBE
            sub_code, sub_hdrs, _ = http_req("SUBSCRIBE", "/dlna/event/AVTransport", headers={"NT": "upnp:event"})
            self.assertEqual(sub_code, 200)
            self.assertTrue(sub_hdrs.get("sid", "").startswith("uuid:"))
            self.assertEqual(sub_hdrs.get("timeout"), "Second-1800")

            unsub_code, _, _ = http_req("UNSUBSCRIBE", "/dlna/event/AVTransport", headers={"SID": sub_hdrs["sid"]})
            self.assertEqual(unsub_code, 200)

            # 3. AVTransport lifecycle
            didl = (
                '<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" '
                'xmlns:dc="http://purl.org/dc/elements/1.1/" '
                'xmlns:sec="http://www.sec.co.kr/">'
                '<item id="0" parentID="-1" restricted="1">'
                "<dc:title>Bilibili Video</dc:title>"
                '<sec:CaptionInfoEx sec:type="srt">http://127.0.0.1/sub.srt</sec:CaptionInfoEx>'
                "</item></DIDL-Lite>"
            )
            c, _ = soap(
                "AVTransport",
                UPNP_AV_TRANSPORT,
                "SetAVTransportURI",
                "<InstanceID>0</InstanceID>"
                "<CurrentURI>http://127.0.0.1/video.mp4</CurrentURI>"
                f"<CurrentURIMetaData>{xml_escape(didl)}</CurrentURIMetaData>",
            )
            self.assertEqual(c, 200)
            self.assertIsNotNone(player.last_load)
            self.assertEqual(player.last_load.title, "Bilibili Video")
            self.assertEqual(player.last_load.selectedSubtitleUrl, "http://127.0.0.1/sub.srt")

            c, _ = soap("AVTransport", UPNP_AV_TRANSPORT, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>")
            self.assertEqual(c, 200)

            c, ti_xml = soap("AVTransport", UPNP_AV_TRANSPORT, "GetTransportInfo", "<InstanceID>0</InstanceID>")
            self.assertEqual(c, 200)
            self.assertEqual(_find_tag_text(ti_xml, "CurrentTransportState"), "PLAYING")

            c, _ = soap(
                "AVTransport",
                UPNP_AV_TRANSPORT,
                "Seek",
                "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>00:01:30</Target>",
            )
            self.assertEqual(c, 200)
            self.assertEqual(player.state.positionMs, 90_000)

            c, pi_xml = soap("AVTransport", UPNP_AV_TRANSPORT, "GetPositionInfo", "<InstanceID>0</InstanceID>")
            self.assertEqual(c, 200)
            self.assertEqual(_find_tag_text(pi_xml, "RelTime"), "00:01:30")
            self.assertEqual(_find_tag_text(pi_xml, "TrackDuration"), "00:05:00")

            c, _ = soap("AVTransport", UPNP_AV_TRANSPORT, "Pause", "<InstanceID>0</InstanceID>")
            self.assertEqual(c, 200)
            _, ti_paused = soap("AVTransport", UPNP_AV_TRANSPORT, "GetTransportInfo", "<InstanceID>0</InstanceID>")
            self.assertEqual(_find_tag_text(ti_paused, "CurrentTransportState"), "PAUSED_PLAYBACK")

            # 4. RenderingControl Volume & Mute
            c, _ = soap(
                "RenderingControl",
                UPNP_RENDERING_CONTROL,
                "SetVolume",
                "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>42</DesiredVolume>",
            )
            self.assertEqual(c, 200)
            _, gv_xml = soap("RenderingControl", UPNP_RENDERING_CONTROL, "GetVolume", "<InstanceID>0</InstanceID><Channel>Master</Channel>")
            self.assertEqual(_find_tag_text(gv_xml, "CurrentVolume"), "42")

            c, _ = soap(
                "RenderingControl",
                UPNP_RENDERING_CONTROL,
                "SetMute",
                "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredMute>1</DesiredMute>",
            )
            self.assertEqual(c, 200)
            _, gm_xml = soap("RenderingControl", UPNP_RENDERING_CONTROL, "GetMute", "<InstanceID>0</InstanceID><Channel>Master</Channel>")
            self.assertEqual(_find_tag_text(gm_xml, "CurrentMute"), "1")
            self.assertEqual(player.state.volume, 0)

            c, _ = soap(
                "RenderingControl",
                UPNP_RENDERING_CONTROL,
                "SetMute",
                "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredMute>0</DesiredMute>",
            )
            self.assertEqual(c, 200)
            self.assertEqual(player.state.volume, 42)

            # 5. ConnectionManager GetProtocolInfo
            c, proto_xml = soap("ConnectionManager", UPNP_CONNECTION_MANAGER, "GetProtocolInfo")
            self.assertEqual(c, 200)
            self.assertIn("application/vnd.apple.mpegurl", _find_tag_text(proto_xml, "Sink") or "")

            # 6. Stop
            c, _ = soap("AVTransport", UPNP_AV_TRANSPORT, "Stop", "<InstanceID>0</InstanceID>")
            self.assertEqual(c, 200)
            _, ti_stopped = soap("AVTransport", UPNP_AV_TRANSPORT, "GetTransportInfo", "<InstanceID>0</InstanceID>")
            self.assertEqual(_find_tag_text(ti_stopped, "CurrentTransportState"), "STOPPED")
        finally:
            server.stop()


if __name__ == "__main__":
    unittest.main()
