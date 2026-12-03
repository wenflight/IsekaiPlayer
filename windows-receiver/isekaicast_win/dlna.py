from __future__ import annotations

import html
import socket
import struct
import threading
import xml.etree.ElementTree as ET
from email.utils import formatdate
from typing import Any, Callable
from xml.sax.saxutils import escape as xml_escape

from .protocol import CastCommandRequest, CastLoadRequest, CastPlaybackState, CastSubtitlePayload

SSDP_ADDR = "239.255.255.250"
SSDP_PORT = 1900

UPNP_ROOT_DEVICE = "upnp:rootdevice"
UPNP_MEDIA_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"
UPNP_AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"
UPNP_RENDERING_CONTROL = "urn:schemas-upnp-org:service:RenderingControl:1"
UPNP_CONNECTION_MANAGER = "urn:schemas-upnp-org:service:ConnectionManager:1"

_PROTOCOL_INFO_SINK = ",".join([
    "http-get:*:video/mp4:*",
    "http-get:*:video/x-matroska:*",
    "http-get:*:video/webm:*",
    "http-get:*:video/mp2t:*",
    "http-get:*:video/x-msvideo:*",
    "http-get:*:video/x-flv:*",
    "http-get:*:video/quicktime:*",
    "http-get:*:video/*:*",
    "http-get:*:application/vnd.apple.mpegurl:*",
    "http-get:*:application/x-mpegurl:*",
    "http-get:*:audio/mpeg:*",
    "http-get:*:audio/mp4:*",
    "http-get:*:audio/flac:*",
    "http-get:*:audio/*:*",
    "http-get:*:application/octet-stream:*",
])


def format_dlna_time(ms: int) -> str:
    total_sec = max(0, int(ms)) // 1000
    h = total_sec // 3600
    m = (total_sec % 3600) // 60
    s = total_sec % 60
    return f"{h:02d}:{m:02d}:{s:02d}"


def parse_dlna_time_ms(text: str) -> int:
    clean = (text or "").strip()
    if not clean or clean.upper() == "NOT_IMPLEMENTED":
        return 0
    if "." in clean:
        main_part, frac_part = clean.split(".", 1)
        frac_digits = "".join(ch for ch in frac_part if ch.isdigit())
        millis = int((frac_digits + "000")[:3]) if frac_digits else 0
    else:
        main_part = clean
        millis = 0

    parts = main_part.split(":")
    try:
        if len(parts) == 3:
            h, m, s = int(parts[0]), int(parts[1]), int(parts[2])
            return max(0, ((h * 3600) + (m * 60) + s) * 1000 + millis)
        if len(parts) == 2:
            m, s = int(parts[0]), int(parts[1])
            return max(0, ((m * 60) + s) * 1000 + millis)
        if len(parts) == 1:
            val = float(clean)
            return max(0, int(round(val * 1000.0)))
    except ValueError:
        return 0
    return 0


def _local_name(tag: str) -> str:
    if "}" in tag:
        return tag.rsplit("}", 1)[1]
    if ":" in tag:
        return tag.rsplit(":", 1)[1]
    return tag


def parse_didl_metadata(meta_xml: str) -> tuple[str, list[CastSubtitlePayload]]:
    text = (meta_xml or "").strip()
    if not text:
        return "", []
    if "&lt;" in text and not text.lstrip().startswith("<"):
        text = html.unescape(text)
    if text.lstrip().startswith("&lt;"):
        text = html.unescape(text)

    try:
        root = ET.fromstring(text)
    except ET.ParseError:
        unescaped = html.unescape(text)
        try:
            root = ET.fromstring(unescaped)
        except ET.ParseError:
            return "", []

    title = ""
    subs: list[CastSubtitlePayload] = []
    seen_urls: set[str] = set()

    def add_sub(url: str, ext_hint: str = "srt") -> None:
        clean_url = (url or "").strip()
        if not clean_url or clean_url in seen_urls:
            return
        seen_urls.add(clean_url)
        ext = ext_hint or clean_url.rsplit(".", 1)[-1].split("?", 1)[0].lower()
        if len(ext) > 8:
            ext = "srt"
        idx = len(subs)
        subs.append(
            CastSubtitlePayload(
                id=str(idx),
                url=clean_url,
                title=f"DLNA 字幕 {idx + 1}",
                language=None,
                extension=ext,
            )
        )

    for elem in root.iter():
        lname = _local_name(elem.tag).lower()
        val = (elem.text or "").strip()
        if lname == "title" and not title and val:
            title = val
        elif lname == "captioninfoex" and val:
            sec_type = ""
            for ak, av in elem.attrib.items():
                if _local_name(ak).lower() == "type":
                    sec_type = av.strip().lower()
            add_sub(val, sec_type or "srt")
        elif lname == "subtitlefileuri" and val:
            add_sub(val, "srt")
        elif lname == "res" and val:
            proto = (elem.attrib.get("protocolInfo") or "").lower()
            ext = ""
            if "text/srt" in proto or "subrip" in proto:
                ext = "srt"
            elif "text/ass" in proto or "x-ass" in proto or "x-ssa" in proto:
                ext = "ass"
            elif "text/vtt" in proto or "webvtt" in proto:
                ext = "vtt"
            if ext:
                add_sub(val, ext)

    return title, subs


def parse_ssdp_headers(raw_text: str) -> tuple[str, dict[str, str]]:
    lines = raw_text.replace("\r\n", "\n").split("\n")
    start_line = lines[0].strip() if lines else ""
    headers: dict[str, str] = {}
    for line in lines[1:]:
        if ":" in line:
            k, v = line.split(":", 1)
            headers[k.strip().lower()] = v.strip()
    return start_line, headers


def _usn_for_target(target: str, device_id: str) -> str:
    udn = f"uuid:{device_id}"
    if target == udn:
        return udn
    return f"{udn}::{target}"


def build_msearch_response(
    st: str,
    device_id: str,
    location_url: str,
    app_version: str,
) -> bytes:
    usn = _usn_for_target(st, device_id)
    now_str = formatdate(usegmt=True)
    lines = [
        "HTTP/1.1 200 OK",
        "CACHE-CONTROL: max-age=1800",
        f"DATE: {now_str}",
        "EXT:",
        f"LOCATION: {location_url}",
        f"SERVER: Windows/10 UPnP/1.1 IsekaiCast/{app_version}",
        f"ST: {st}",
        f"USN: {usn}",
        "",
        "",
    ]
    return "\r\n".join(lines).encode("utf-8")


def build_notify_packet(
    nt: str,
    nts: str,
    device_id: str,
    location_url: str,
    app_version: str,
) -> bytes:
    usn = _usn_for_target(nt, device_id)
    lines = [
        "NOTIFY * HTTP/1.1",
        f"HOST: {SSDP_ADDR}:{SSDP_PORT}",
        "CACHE-CONTROL: max-age=1800",
        f"LOCATION: {location_url}",
        f"NT: {nt}",
        f"NTS: {nts}",
        f"SERVER: Windows/10 UPnP/1.1 IsekaiCast/{app_version}",
        f"USN: {usn}",
        "",
        "",
    ]
    return "\r\n".join(lines).encode("utf-8")


def build_device_description_xml(
    device_id: str,
    friendly_name: str,
    app_version: str,
) -> str:
    safe_name = xml_escape(friendly_name or "IsekaiCast Windows")
    safe_ver = xml_escape(app_version or "1.0.7")
    safe_id = xml_escape(device_id)
    return f"""<?xml version="1.0" encoding="utf-8"?>
<root xmlns="urn:schemas-upnp-org:device-1-0" xmlns:dlna="urn:schemas-dlna-org:device-1-0">
  <specVersion>
    <major>1</major>
    <minor>0</minor>
  </specVersion>
  <device>
    <deviceType>{UPNP_MEDIA_RENDERER}</deviceType>
    <dlna:X_DLNADOC>DMR-1.50</dlna:X_DLNADOC>
    <friendlyName>{safe_name}</friendlyName>
    <manufacturer>IsekaiPlayer</manufacturer>
    <manufacturerURL>https://github.com/wenflight/IsekaiPlayer</manufacturerURL>
    <modelDescription>IsekaiCast Windows mpv Media Renderer</modelDescription>
    <modelName>IsekaiCast Windows</modelName>
    <modelNumber>{safe_ver}</modelNumber>
    <UDN>uuid:{safe_id}</UDN>
    <serviceList>
      <service>
        <serviceType>{UPNP_AV_TRANSPORT}</serviceType>
        <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
        <SCPDURL>/dlna/scpd/AVTransport.xml</SCPDURL>
        <controlURL>/dlna/control/AVTransport</controlURL>
        <eventSubURL>/dlna/event/AVTransport</eventSubURL>
      </service>
      <service>
        <serviceType>{UPNP_RENDERING_CONTROL}</serviceType>
        <serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId>
        <SCPDURL>/dlna/scpd/RenderingControl.xml</SCPDURL>
        <controlURL>/dlna/control/RenderingControl</controlURL>
        <eventSubURL>/dlna/event/RenderingControl</eventSubURL>
      </service>
      <service>
        <serviceType>{UPNP_CONNECTION_MANAGER}</serviceType>
        <serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>
        <SCPDURL>/dlna/scpd/ConnectionManager.xml</SCPDURL>
        <controlURL>/dlna/control/ConnectionManager</controlURL>
        <eventSubURL>/dlna/event/ConnectionManager</eventSubURL>
      </service>
    </serviceList>
  </device>
</root>"""


def _build_scpd_xml(actions: list[tuple[str, list[tuple[str, str, str]]]], state_vars: list[tuple[str, str, bool]]) -> str:
    action_blocks: list[str] = []
    for action_name, args in actions:
        arg_lines = "\n".join(
            f"        <argument><name>{aname}</name><direction>{adir}</direction><relatedStateVariable>{rvar}</relatedStateVariable></argument>"
            for aname, adir, rvar in args
        )
        if arg_lines:
            arg_block = f"\n      <argumentList>\n{arg_lines}\n      </argumentList>"
        else:
            arg_block = ""
        action_blocks.append(f"    <action>\n      <name>{action_name}</name>{arg_block}\n    </action>")

    var_blocks = "\n".join(
        f'    <stateVariable sendEvents="{"yes" if ev else "no"}"><name>{vname}</name><dataType>{vtype}</dataType></stateVariable>'
        for vname, vtype, ev in state_vars
    )
    return (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<scpd xmlns="urn:schemas-upnp-org:service-1-0">\n'
        "  <specVersion><major>1</major><minor>0</minor></specVersion>\n"
        "  <actionList>\n"
        + "\n".join(action_blocks)
        + "\n  </actionList>\n"
        "  <serviceStateTable>\n"
        + var_blocks
        + "\n  </serviceStateTable>\n"
        "</scpd>"
    )


AV_TRANSPORT_SCPD_XML = _build_scpd_xml(
    actions=[
        (
            "SetAVTransportURI",
            [
                ("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                ("CurrentURI", "in", "AVTransportURI"),
                ("CurrentURIMetaData", "in", "AVTransportURIMetaData"),
            ],
        ),
        (
            "SetNextAVTransportURI",
            [
                ("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                ("NextURI", "in", "NextAVTransportURI"),
                ("NextURIMetaData", "in", "NextAVTransportURIMetaData"),
            ],
        ),
        ("Play", [("InstanceID", "in", "A_ARG_TYPE_InstanceID"), ("Speed", "in", "TransportPlaySpeed")]),
        ("Pause", [("InstanceID", "in", "A_ARG_TYPE_InstanceID")]),
        ("Stop", [("InstanceID", "in", "A_ARG_TYPE_InstanceID")]),
        (
            "Seek",
            [
                ("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                ("Unit", "in", "A_ARG_TYPE_SeekMode"),
                ("Target", "in", "A_ARG_TYPE_SeekTarget"),
            ],
        ),
        (
            "GetTransportInfo",
            [
                ("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                ("CurrentTransportState", "out", "TransportState"),
                ("CurrentTransportStatus", "out", "TransportStatus"),
                ("CurrentSpeed", "out", "TransportPlaySpeed"),
            ],
        ),
        (
            "GetPositionInfo",
            [
                ("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                ("Track", "out", "CurrentTrack"),
                ("TrackDuration", "out", "CurrentTrackDuration"),
                ("TrackMetaData", "out", "CurrentTrackMetaData"),
                ("TrackURI", "out", "CurrentTrackURI"),
                ("RelTime", "out", "RelativeTimePosition"),
                ("AbsTime", "out", "AbsoluteTimePosition"),
                ("RelCount", "out", "RelativeCounterPosition"),
                ("AbsCount", "out", "AbsoluteCounterPosition"),
            ],
        ),
        (
            "GetMediaInfo",
            [
                ("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                ("NrTracks", "out", "NumberOfTracks"),
                ("MediaDuration", "out", "CurrentMediaDuration"),
                ("CurrentURI", "out", "AVTransportURI"),
                ("CurrentURIMetaData", "out", "AVTransportURIMetaData"),
                ("NextURI", "out", "NextAVTransportURI"),
                ("NextURIMetaData", "out", "NextAVTransportURIMetaData"),
                ("PlayMedium", "out", "PlaybackStorageMedium"),
                ("RecordMedium", "out", "RecordStorageMedium"),
                ("WriteStatus", "out", "RecordMediumWriteStatus"),
            ],
        ),
        (
            "GetDeviceCapabilities",
            [
                ("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                ("PlayMedia", "out", "PossiblePlaybackStorageMedia"),
                ("RecMedia", "out", "PossibleRecordStorageMedia"),
                ("RecQualityModes", "out", "PossibleRecordQualityModes"),
            ],
        ),
        (
            "GetCurrentTransportActions",
            [
                ("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                ("Actions", "out", "CurrentTransportActions"),
            ],
        ),
    ],
    state_vars=[
        ("A_ARG_TYPE_InstanceID", "ui4", False),
        ("A_ARG_TYPE_SeekMode", "string", False),
        ("A_ARG_TYPE_SeekTarget", "string", False),
        ("AVTransportURI", "string", False),
        ("AVTransportURIMetaData", "string", False),
        ("NextAVTransportURI", "string", False),
        ("NextAVTransportURIMetaData", "string", False),
        ("TransportState", "string", False),
        ("TransportStatus", "string", False),
        ("TransportPlaySpeed", "string", False),
        ("NumberOfTracks", "ui4", False),
        ("CurrentTrack", "ui4", False),
        ("CurrentTrackDuration", "string", False),
        ("CurrentMediaDuration", "string", False),
        ("CurrentTrackMetaData", "string", False),
        ("CurrentTrackURI", "string", False),
        ("RelativeTimePosition", "string", False),
        ("AbsoluteTimePosition", "string", False),
        ("RelativeCounterPosition", "i4", False),
        ("AbsoluteCounterPosition", "i4", False),
        ("PlaybackStorageMedium", "string", False),
        ("RecordStorageMedium", "string", False),
        ("RecordMediumWriteStatus", "string", False),
        ("PossiblePlaybackStorageMedia", "string", False),
        ("PossibleRecordStorageMedia", "string", False),
        ("PossibleRecordQualityModes", "string", False),
        ("CurrentTransportActions", "string", False),
        ("LastChange", "string", True),
    ],
)

RENDERING_CONTROL_SCPD_XML = _build_scpd_xml(
    actions=[
        (
            "GetVolume",
            [
                ("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                ("Channel", "in", "A_ARG_TYPE_Channel"),
                ("CurrentVolume", "out", "Volume"),
            ],
        ),
        (
            "SetVolume",
            [
                ("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                ("Channel", "in", "A_ARG_TYPE_Channel"),
                ("DesiredVolume", "in", "Volume"),
            ],
        ),
        (
            "GetMute",
            [
                ("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                ("Channel", "in", "A_ARG_TYPE_Channel"),
                ("CurrentMute", "out", "Mute"),
            ],
        ),
        (
            "SetMute",
            [
                ("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                ("Channel", "in", "A_ARG_TYPE_Channel"),
                ("DesiredMute", "in", "Mute"),
            ],
        ),
    ],
    state_vars=[
        ("A_ARG_TYPE_InstanceID", "ui4", False),
        ("A_ARG_TYPE_Channel", "string", False),
        ("Volume", "ui2", False),
        ("Mute", "boolean", False),
        ("LastChange", "string", True),
    ],
)

CONNECTION_MANAGER_SCPD_XML = _build_scpd_xml(
    actions=[
        (
            "GetProtocolInfo",
            [
                ("Source", "out", "SourceProtocolInfo"),
                ("Sink", "out", "SinkProtocolInfo"),
            ],
        ),
        ("GetCurrentConnectionIDs", [("ConnectionIDs", "out", "CurrentConnectionIDs")]),
        (
            "GetCurrentConnectionInfo",
            [
                ("ConnectionID", "in", "A_ARG_TYPE_ConnectionID"),
                ("RcsID", "out", "A_ARG_TYPE_RcsID"),
                ("AVTransportID", "out", "A_ARG_TYPE_AVTransportID"),
                ("ProtocolInfo", "out", "A_ARG_TYPE_ProtocolInfo"),
                ("PeerConnectionManager", "out", "A_ARG_TYPE_ConnectionManager"),
                ("PeerConnectionID", "out", "A_ARG_TYPE_ConnectionID"),
                ("Direction", "out", "A_ARG_TYPE_Direction"),
                ("Status", "out", "A_ARG_TYPE_ConnectionStatus"),
            ],
        ),
    ],
    state_vars=[
        ("SourceProtocolInfo", "string", True),
        ("SinkProtocolInfo", "string", True),
        ("CurrentConnectionIDs", "string", True),
        ("A_ARG_TYPE_ConnectionStatus", "string", False),
        ("A_ARG_TYPE_ConnectionManager", "string", False),
        ("A_ARG_TYPE_Direction", "string", False),
        ("A_ARG_TYPE_ProtocolInfo", "string", False),
        ("A_ARG_TYPE_ConnectionID", "i4", False),
        ("A_ARG_TYPE_AVTransportID", "i4", False),
        ("A_ARG_TYPE_RcsID", "i4", False),
    ],
)


def _soap_response(service_type: str, action: str, fields: dict[str, Any] | None = None) -> str:
    inner = "".join(f"<{k}>{xml_escape(str(v))}</{k}>" for k, v in (fields or {}).items())
    return (
        '<?xml version="1.0" encoding="utf-8"?>'
        '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" '
        's:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">'
        "<s:Body>"
        f'<u:{action}Response xmlns:u="{xml_escape(service_type)}">{inner}</u:{action}Response>'
        "</s:Body>"
        "</s:Envelope>"
    )


def _soap_fault(error_code: int, error_desc: str) -> str:
    return (
        '<?xml version="1.0" encoding="utf-8"?>'
        '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" '
        's:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">'
        "<s:Body><s:Fault>"
        "<faultcode>s:Client</faultcode>"
        "<faultstring>UPnPError</faultstring>"
        "<detail>"
        '<UPnPError xmlns="urn:schemas-upnp-org:control-1-0">'
        f"<errorCode>{error_code}</errorCode>"
        f"<errorDescription>{xml_escape(error_desc)}</errorDescription>"
        "</UPnPError>"
        "</detail>"
        "</s:Fault></s:Body></s:Envelope>"
    )


class DlnaService:
    def __init__(
        self,
        device_id: str,
        device_name_getter: Callable[[], str],
        player: Any,
        app_version: str = "1.0.7",
        on_load_requested: Callable[[], None] | None = None,
    ) -> None:
        self._device_id = device_id
        self._device_name_getter = device_name_getter
        self._player = player
        self._app_version = app_version
        self._on_load_requested = on_load_requested
        self._lock = threading.RLock()
        self._current_uri = ""
        self._current_metadata = ""
        self._next_uri = ""
        self._next_metadata = ""
        self._muted = False
        self._pre_mute_volume = 100

    def get_description_xml(self) -> str:
        return build_device_description_xml(
            device_id=self._device_id,
            friendly_name=self._device_name_getter(),
            app_version=self._app_version,
        )

    def handle_soap_request(
        self,
        service_name: str,
        soap_action_header: str | None,
        body_xml: str,
    ) -> tuple[int, str]:
        try:
            root = ET.fromstring(body_xml)
        except ET.ParseError:
            return 500, _soap_fault(402, "Invalid SOAP XML")

        action_elem: ET.Element | None = None
        for elem in root.iter():
            if _local_name(elem.tag) == "Body":
                for child in elem:
                    action_elem = child
                    break
                break

        action = ""
        if soap_action_header and "#" in soap_action_header:
            action = soap_action_header.split("#", 1)[1].strip().strip('"').strip("'")
        if not action and action_elem is not None:
            action = _local_name(action_elem.tag)
        if not action:
            return 500, _soap_fault(401, "Invalid Action")

        args: dict[str, str] = {}
        if action_elem is not None:
            for child in action_elem:
                args[_local_name(child.tag)] = child.text or ""

        if service_name == "AVTransport":
            return self._handle_av_transport(action, args)
        if service_name == "RenderingControl":
            return self._handle_rendering_control(action, args)
        if service_name == "ConnectionManager":
            return self._handle_connection_manager(action, args)
        return 500, _soap_fault(401, f"Unknown service: {service_name}")

    def _handle_av_transport(self, action: str, args: dict[str, str]) -> tuple[int, str]:
        st = UPNP_AV_TRANSPORT

        if action == "SetAVTransportURI":
            uri = (args.get("CurrentURI") or "").strip()
            meta = args.get("CurrentURIMetaData") or ""
            with self._lock:
                self._current_uri = uri
                self._current_metadata = meta
            if not uri:
                self._player.stop()
                return 200, _soap_response(st, action)

            title, subs = parse_didl_metadata(meta)
            if not title:
                title = uri.rsplit("/", 1)[-1].split("?", 1)[0] or "DLNA 投屏视频"

            if self._on_load_requested is not None:
                try:
                    self._on_load_requested()
                except Exception:
                    pass

            req = CastLoadRequest(
                title=title,
                videoUrl=uri,
                subtitles=subs,
                selectedSubtitleUrl=subs[0].url if subs else None,
            )
            self._player.load(req)
            return 200, _soap_response(st, action)

        if action == "SetNextAVTransportURI":
            with self._lock:
                self._next_uri = (args.get("NextURI") or "").strip()
                self._next_metadata = args.get("NextURIMetaData") or ""
            return 200, _soap_response(st, action)

        if action == "Play":
            self._player.execute_command(CastCommandRequest(action="play"))
            speed_raw = (args.get("Speed") or "").strip()
            if speed_raw:
                try:
                    sp = float(speed_raw)
                    if sp > 0 and sp != 1.0:
                        self._player.execute_command(CastCommandRequest(action="set_speed", speed=sp))
                except ValueError:
                    pass
            return 200, _soap_response(st, action)

        if action == "Pause":
            self._player.execute_command(CastCommandRequest(action="pause"))
            return 200, _soap_response(st, action)

        if action == "Stop":
            with self._lock:
                self._current_uri = ""
            self._player.stop()
            return 200, _soap_response(st, action)

        if action == "Seek":
            target_raw = (args.get("Target") or "").strip()
            pos_ms = parse_dlna_time_ms(target_raw)
            self._player.execute_command(CastCommandRequest(action="seek", positionMs=pos_ms))
            return 200, _soap_response(st, action)

        if action == "GetTransportInfo":
            ps: CastPlaybackState = self._player.get_state()
            if ps.state == "idle":
                tstate = "STOPPED"
            elif ps.isBuffering or ps.state == "loading":
                tstate = "TRANSITIONING"
            elif ps.isPlaying:
                tstate = "PLAYING"
            else:
                tstate = "PAUSED_PLAYBACK"
            speed_str = "1" if ps.playbackSpeed == 1.0 else f"{ps.playbackSpeed:g}"
            return 200, _soap_response(
                st,
                action,
                {
                    "CurrentTransportState": tstate,
                    "CurrentTransportStatus": "OK",
                    "CurrentSpeed": speed_str,
                },
            )

        if action == "GetPositionInfo":
            ps = self._player.get_state()
            with self._lock:
                uri = self._current_uri
                meta = self._current_metadata
            pos_str = format_dlna_time(ps.positionMs)
            dur_str = format_dlna_time(ps.durationMs)
            return 200, _soap_response(
                st,
                action,
                {
                    "Track": 1 if ps.state != "idle" else 0,
                    "TrackDuration": dur_str,
                    "TrackMetaData": meta,
                    "TrackURI": uri,
                    "RelTime": pos_str,
                    "AbsTime": pos_str,
                    "RelCount": ps.positionMs // 1000,
                    "AbsCount": ps.positionMs // 1000,
                },
            )

        if action == "GetMediaInfo":
            ps = self._player.get_state()
            with self._lock:
                uri = self._current_uri
                meta = self._current_metadata
                n_uri = self._next_uri
                n_meta = self._next_metadata
            return 200, _soap_response(
                st,
                action,
                {
                    "NrTracks": 1 if uri else 0,
                    "MediaDuration": format_dlna_time(ps.durationMs),
                    "CurrentURI": uri,
                    "CurrentURIMetaData": meta,
                    "NextURI": n_uri,
                    "NextURIMetaData": n_meta,
                    "PlayMedium": "NETWORK",
                    "RecordMedium": "NOT_IMPLEMENTED",
                    "WriteStatus": "NOT_IMPLEMENTED",
                },
            )

        if action == "GetDeviceCapabilities":
            return 200, _soap_response(
                st,
                action,
                {
                    "PlayMedia": "NETWORK",
                    "RecMedia": "NOT_IMPLEMENTED",
                    "RecQualityModes": "NOT_IMPLEMENTED",
                },
            )

        if action == "GetCurrentTransportActions":
            return 200, _soap_response(st, action, {"Actions": "Play,Pause,Stop,Seek"})

        return 500, _soap_fault(401, f"Unsupported AVTransport action: {action}")

    def _handle_rendering_control(self, action: str, args: dict[str, str]) -> tuple[int, str]:
        st = UPNP_RENDERING_CONTROL

        if action == "GetVolume":
            ps: CastPlaybackState = self._player.get_state()
            return 200, _soap_response(st, action, {"CurrentVolume": max(0, min(100, int(ps.volume)))})

        if action == "SetVolume":
            try:
                vol = max(0, min(100, int(float(args.get("DesiredVolume") or 0))))
            except ValueError:
                return 500, _soap_fault(402, "Invalid DesiredVolume")
            with self._lock:
                if vol > 0:
                    self._muted = False
                    self._pre_mute_volume = vol
            self._player.execute_command(CastCommandRequest(action="set_volume", volume=vol))
            return 200, _soap_response(st, action)

        if action == "GetMute":
            with self._lock:
                muted_flag = 1 if self._muted else 0
            return 200, _soap_response(st, action, {"CurrentMute": muted_flag})

        if action == "SetMute":
            raw = (args.get("DesiredMute") or "").strip().lower()
            want_mute = raw in ("1", "true", "yes")
            ps = self._player.get_state()
            with self._lock:
                if want_mute and not self._muted:
                    self._pre_mute_volume = ps.volume if ps.volume > 0 else self._pre_mute_volume
                    self._muted = True
                    self._player.execute_command(CastCommandRequest(action="set_volume", volume=0))
                elif not want_mute and self._muted:
                    self._muted = False
                    restore = max(1, min(100, self._pre_mute_volume))
                    self._player.execute_command(CastCommandRequest(action="set_volume", volume=restore))
            return 200, _soap_response(st, action)

        return 500, _soap_fault(401, f"Unsupported RenderingControl action: {action}")

    def _handle_connection_manager(self, action: str, _args: dict[str, str]) -> tuple[int, str]:
        st = UPNP_CONNECTION_MANAGER

        if action == "GetProtocolInfo":
            return 200, _soap_response(st, action, {"Source": "", "Sink": _PROTOCOL_INFO_SINK})

        if action == "GetCurrentConnectionIDs":
            return 200, _soap_response(st, action, {"ConnectionIDs": "0"})

        if action == "GetCurrentConnectionInfo":
            return 200, _soap_response(
                st,
                action,
                {
                    "RcsID": 0,
                    "AVTransportID": 0,
                    "ProtocolInfo": "",
                    "PeerConnectionManager": "",
                    "PeerConnectionID": -1,
                    "Direction": "Input",
                    "Status": "OK",
                },
            )

        return 500, _soap_fault(401, f"Unsupported ConnectionManager action: {action}")


class DlnaSsdpResponder:
    def __init__(self) -> None:
        self._sock: socket.socket | None = None
        self._stop_event = threading.Event()
        self._recv_thread: threading.Thread | None = None
        self._notify_thread: threading.Thread | None = None
        self._device_id = ""
        self._bind_ip: str | None = None
        self._http_port = 8921
        self._app_version = "1.0.7"
        self.is_running = False
        self.last_error: str | None = None

    def _location_url(self) -> str:
        ip = self._bind_ip or "127.0.0.1"
        return f"http://{ip}:{self._http_port}/dlna/description.xml"

    def _notify_types(self) -> list[str]:
        return [
            UPNP_ROOT_DEVICE,
            f"uuid:{self._device_id}",
            UPNP_MEDIA_RENDERER,
            UPNP_AV_TRANSPORT,
            UPNP_RENDERING_CONTROL,
            UPNP_CONNECTION_MANAGER,
        ]

    def start(
        self,
        device_id: str,
        bind_ip: str | None,
        http_port: int,
        app_version: str = "1.0.7",
    ) -> bool:
        self.stop()
        self._stop_event.clear()
        self._device_id = device_id
        self._bind_ip = bind_ip
        self._http_port = http_port
        self._app_version = app_version

        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.bind(("", SSDP_PORT))
            sock.settimeout(0.8)

            iface_bytes = socket.inet_aton(bind_ip) if bind_ip else struct.pack("=I", socket.INADDR_ANY)
            mreq = socket.inet_aton(SSDP_ADDR) + iface_bytes
            sock.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, mreq)
            if bind_ip:
                sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, iface_bytes)
            sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 4)
        except Exception as exc:
            self.last_error = str(exc)
            self.is_running = False
            return False

        self._sock = sock
        self.is_running = True
        self.last_error = None

        self._recv_thread = threading.Thread(target=self._recv_loop, name="DlnaSsdpRecv", daemon=True)
        self._notify_thread = threading.Thread(target=self._notify_loop, name="DlnaSsdpNotify", daemon=True)
        self._recv_thread.start()
        self._notify_thread.start()
        return True

    def _send_notify(self, nts: str) -> None:
        sock = self._sock
        if sock is None:
            return
        loc = self._location_url()
        for nt in self._notify_types():
            pkt = build_notify_packet(nt, nts, self._device_id, loc, self._app_version)
            try:
                sock.sendto(pkt, (SSDP_ADDR, SSDP_PORT))
            except Exception:
                pass

    def _notify_loop(self) -> None:
        self._send_notify("ssdp:alive")
        while not self._stop_event.wait(timeout=45.0):
            self._send_notify("ssdp:alive")

    def _recv_loop(self) -> None:
        sock = self._sock
        if sock is None:
            return
        while not self._stop_event.is_set():
            try:
                data, addr = sock.recvfrom(4096)
            except socket.timeout:
                continue
            except OSError:
                break
            text = data.decode("utf-8", errors="ignore")
            start_line, headers = parse_ssdp_headers(text)
            if not start_line.upper().startswith("M-SEARCH"):
                continue
            st = (headers.get("st") or "").strip()
            if not st:
                continue
            targets = self._matching_targets(st)
            if not targets:
                continue
            loc = self._location_url()
            for target in targets:
                resp = build_msearch_response(target, self._device_id, loc, self._app_version)
                try:
                    sock.sendto(resp, addr)
                except Exception:
                    pass

    def _matching_targets(self, st: str) -> list[str]:
        all_types = self._notify_types()
        if st.lower() == "ssdp:all":
            return all_types
        if st in all_types:
            return [st]
        return []

    def stop(self) -> None:
        self._stop_event.set()
        if self._sock is not None:
            try:
                self._send_notify("ssdp:byebye")
            except Exception:
                pass
            try:
                self._sock.close()
            except Exception:
                pass
        for t in (self._recv_thread, self._notify_thread):
            if t is not None and t.is_alive():
                t.join(timeout=1.2)
        self._sock = None
        self._recv_thread = None
        self._notify_thread = None
        self.is_running = False
