from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any

ISEKAI_CAST_SERVICE_TYPE = "_isekaicast._tcp.local."
ISEKAI_CAST_DEFAULT_PORT = 8921
ISEKAI_CAST_PROTOCOL_VERSION = 1


def _opt_str(val: Any) -> str | None:
    if val is None:
        return None
    s = str(val)
    return s if s != "" else None


def _str(val: Any, default: str = "") -> str:
    if val is None:
        return default
    return str(val)


def _int(val: Any, default: int = 0) -> int:
    if val is None:
        return default
    try:
        return int(val)
    except (TypeError, ValueError):
        return default


def _opt_int(val: Any) -> int | None:
    if val is None:
        return None
    try:
        return int(val)
    except (TypeError, ValueError):
        return None


def _float(val: Any, default: float = 0.0) -> float:
    if val is None:
        return default
    try:
        return float(val)
    except (TypeError, ValueError):
        return default


def _opt_float(val: Any) -> float | None:
    if val is None:
        return None
    try:
        return float(val)
    except (TypeError, ValueError):
        return None


def _bool(val: Any, default: bool = False) -> bool:
    if val is None:
        return default
    if isinstance(val, bool):
        return val
    if isinstance(val, str):
        lower = val.strip().lower()
        if lower in ("true", "1", "yes"):
            return True
        if lower in ("false", "0", "no"):
            return False
    return bool(val)


@dataclass
class CastDeviceInfo:
    id: str
    name: str
    port: int = ISEKAI_CAST_DEFAULT_PORT
    protocolVersion: int = ISEKAI_CAST_PROTOCOL_VERSION
    appVersion: str = "1.0.7"

    def to_dict(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "name": self.name,
            "port": self.port,
            "protocolVersion": self.protocolVersion,
            "appVersion": self.appVersion,
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> CastDeviceInfo:
        return cls(
            id=_str(data.get("id")),
            name=_str(data.get("name")),
            port=_int(data.get("port"), ISEKAI_CAST_DEFAULT_PORT),
            protocolVersion=_int(data.get("protocolVersion"), ISEKAI_CAST_PROTOCOL_VERSION),
            appVersion=_str(data.get("appVersion"), "1.0.7"),
        )


@dataclass
class CastSubtitlePayload:
    id: str
    url: str
    title: str
    language: str | None = None
    extension: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "url": self.url,
            "title": self.title,
            "language": self.language,
            "extension": self.extension,
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> CastSubtitlePayload:
        return cls(
            id=_str(data.get("id")),
            url=_str(data.get("url")),
            title=_str(data.get("title")),
            language=_opt_str(data.get("language")),
            extension=_str(data.get("extension")),
        )


@dataclass
class CastLoadRequest:
    title: str
    videoUrl: str
    positionMs: int = 0
    playbackSpeed: float = 1.0
    subtitles: list[CastSubtitlePayload] = field(default_factory=list)
    selectedSubtitleUrl: str | None = None
    selectedEmbeddedSubId: int | None = None
    selectedAudioId: int | None = None
    subtitleDelayMs: int = 0
    videoScaleMode: str = "fit"

    def to_dict(self) -> dict[str, Any]:
        return {
            "title": self.title,
            "videoUrl": self.videoUrl,
            "positionMs": self.positionMs,
            "playbackSpeed": self.playbackSpeed,
            "subtitles": [sub.to_dict() for sub in self.subtitles],
            "selectedSubtitleUrl": self.selectedSubtitleUrl,
            "selectedEmbeddedSubId": self.selectedEmbeddedSubId,
            "selectedAudioId": self.selectedAudioId,
            "subtitleDelayMs": self.subtitleDelayMs,
            "videoScaleMode": self.videoScaleMode,
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> CastLoadRequest:
        raw_subs = data.get("subtitles")
        subs: list[CastSubtitlePayload] = []
        if isinstance(raw_subs, list):
            for item in raw_subs:
                if isinstance(item, dict):
                    subs.append(CastSubtitlePayload.from_dict(item))
        return cls(
            title=_str(data.get("title")),
            videoUrl=_str(data.get("videoUrl")),
            positionMs=_int(data.get("positionMs"), 0),
            playbackSpeed=_float(data.get("playbackSpeed"), 1.0),
            subtitles=subs,
            selectedSubtitleUrl=_opt_str(data.get("selectedSubtitleUrl")),
            selectedEmbeddedSubId=_opt_int(data.get("selectedEmbeddedSubId")),
            selectedAudioId=_opt_int(data.get("selectedAudioId")),
            subtitleDelayMs=_int(data.get("subtitleDelayMs"), 0),
            videoScaleMode=_str(data.get("videoScaleMode"), "fit") or "fit",
        )


@dataclass
class CastCommandRequest:
    action: str
    positionMs: int | None = None
    offsetMs: int | None = None
    speed: float | None = None
    volume: int | None = None
    trackType: str | None = None
    trackId: int | None = None
    delayMs: int | None = None
    scaleMode: str | None = None
    subtitleUrl: str | None = None
    subtitleTitle: str | None = None
    subtitleLang: str | None = None
    decoderMode: str | None = None

    def to_dict(self) -> dict[str, Any]:
        return {
            "action": self.action,
            "positionMs": self.positionMs,
            "offsetMs": self.offsetMs,
            "speed": self.speed,
            "volume": self.volume,
            "trackType": self.trackType,
            "trackId": self.trackId,
            "delayMs": self.delayMs,
            "scaleMode": self.scaleMode,
            "subtitleUrl": self.subtitleUrl,
            "subtitleTitle": self.subtitleTitle,
            "subtitleLang": self.subtitleLang,
            "decoderMode": self.decoderMode,
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> CastCommandRequest:
        return cls(
            action=_str(data.get("action")),
            positionMs=_opt_int(data.get("positionMs")),
            offsetMs=_opt_int(data.get("offsetMs")),
            speed=_opt_float(data.get("speed")),
            volume=_opt_int(data.get("volume")),
            trackType=_opt_str(data.get("trackType")),
            trackId=_opt_int(data.get("trackId")),
            delayMs=_opt_int(data.get("delayMs")),
            scaleMode=_opt_str(data.get("scaleMode")),
            subtitleUrl=_opt_str(data.get("subtitleUrl")),
            subtitleTitle=_opt_str(data.get("subtitleTitle")),
            subtitleLang=_opt_str(data.get("subtitleLang")),
            decoderMode=_opt_str(data.get("decoderMode")),
        )


@dataclass
class CastTrackInfo:
    id: int
    type: str
    title: str = ""
    language: str | None = None
    selected: bool = False
    external: bool = False
    codec: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "type": self.type,
            "title": self.title,
            "language": self.language,
            "selected": self.selected,
            "external": self.external,
            "codec": self.codec,
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> CastTrackInfo:
        return cls(
            id=_int(data.get("id"), 0),
            type=_str(data.get("type")),
            title=_str(data.get("title")),
            language=_opt_str(data.get("language")),
            selected=_bool(data.get("selected"), False),
            external=_bool(data.get("external"), False),
            codec=_str(data.get("codec")),
        )


@dataclass
class CastPlaybackState:
    state: str = "idle"
    title: str = ""
    positionMs: int = 0
    durationMs: int = 0
    isPlaying: bool = False
    isBuffering: bool = False
    playbackSpeed: float = 1.0
    volume: int = 100
    subtitleDelayMs: int = 0
    videoScaleMode: str = "fit"
    audioTracks: list[CastTrackInfo] = field(default_factory=list)
    subtitleTracks: list[CastTrackInfo] = field(default_factory=list)
    decoderMode: str = "auto"
    hwdecCurrent: str = ""
    errorMessage: str | None = None

    def to_dict(self) -> dict[str, Any]:
        return {
            "state": self.state,
            "title": self.title,
            "positionMs": self.positionMs,
            "durationMs": self.durationMs,
            "isPlaying": self.isPlaying,
            "isBuffering": self.isBuffering,
            "playbackSpeed": self.playbackSpeed,
            "volume": self.volume,
            "subtitleDelayMs": self.subtitleDelayMs,
            "videoScaleMode": self.videoScaleMode,
            "audioTracks": [t.to_dict() for t in self.audioTracks],
            "subtitleTracks": [t.to_dict() for t in self.subtitleTracks],
            "decoderMode": self.decoderMode,
            "hwdecCurrent": self.hwdecCurrent,
            "errorMessage": self.errorMessage,
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> CastPlaybackState:
        raw_audio = data.get("audioTracks")
        raw_subs = data.get("subtitleTracks")
        audio = [CastTrackInfo.from_dict(x) for x in raw_audio if isinstance(x, dict)] if isinstance(raw_audio, list) else []
        subs = [CastTrackInfo.from_dict(x) for x in raw_subs if isinstance(x, dict)] if isinstance(raw_subs, list) else []
        return cls(
            state=_str(data.get("state"), "idle") or "idle",
            title=_str(data.get("title")),
            positionMs=_int(data.get("positionMs"), 0),
            durationMs=_int(data.get("durationMs"), 0),
            isPlaying=_bool(data.get("isPlaying"), False),
            isBuffering=_bool(data.get("isBuffering"), False),
            playbackSpeed=_float(data.get("playbackSpeed"), 1.0),
            volume=_int(data.get("volume"), 100),
            subtitleDelayMs=_int(data.get("subtitleDelayMs"), 0),
            videoScaleMode=_str(data.get("videoScaleMode"), "fit") or "fit",
            audioTracks=audio,
            subtitleTracks=subs,
            decoderMode=_str(data.get("decoderMode"), "auto") or "auto",
            hwdecCurrent=_str(data.get("hwdecCurrent")),
            errorMessage=_opt_str(data.get("errorMessage")),
        )
