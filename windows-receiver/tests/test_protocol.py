from __future__ import annotations

import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from isekaicast_win.protocol import (
    ISEKAI_CAST_DEFAULT_PORT,
    ISEKAI_CAST_PROTOCOL_VERSION,
    ISEKAI_CAST_SERVICE_TYPE,
    CastCommandRequest,
    CastDeviceInfo,
    CastLoadRequest,
    CastPlaybackState,
    CastSubtitlePayload,
    CastTrackInfo,
)


class ProtocolTest(unittest.TestCase):
    def test_constants(self) -> None:
        self.assertEqual(ISEKAI_CAST_DEFAULT_PORT, 8921)
        self.assertEqual(ISEKAI_CAST_PROTOCOL_VERSION, 1)
        self.assertTrue(ISEKAI_CAST_SERVICE_TYPE.startswith("_isekaicast._tcp."))

    def test_device_info_roundtrip_and_unknown_keys(self) -> None:
        raw = {
            "id": "win-1",
            "name": "IsekaiCast (PC)",
            "port": 8921,
            "protocolVersion": 1,
            "appVersion": "1.0.7",
            "futureField": "ignored",
        }
        info = CastDeviceInfo.from_dict(raw)
        self.assertEqual(info.id, "win-1")
        self.assertEqual(info.name, "IsekaiCast (PC)")
        self.assertEqual(info.port, 8921)
        self.assertEqual(info.protocolVersion, 1)
        self.assertEqual(info.appVersion, "1.0.7")
        dumped = info.to_dict()
        self.assertEqual(
            set(dumped.keys()),
            {"id", "name", "port", "protocolVersion", "appVersion"},
        )

    def test_load_request_camelcase_roundtrip(self) -> None:
        sub = CastSubtitlePayload(
            id="0",
            url="http://192.168.0.10:9000/sub.ass",
            title="CHS",
            language="zh",
            extension="ass",
        )
        req = CastLoadRequest(
            title="Test Movie",
            videoUrl="http://192.168.0.10:9000/video.mkv",
            positionMs=125000,
            playbackSpeed=1.25,
            subtitles=[sub],
            selectedSubtitleUrl=sub.url,
            selectedEmbeddedSubId=None,
            selectedAudioId=2,
            subtitleDelayMs=-500,
            videoScaleMode="fill",
        )
        encoded = json.dumps(req.to_dict())
        decoded = CastLoadRequest.from_dict(json.loads(encoded))
        self.assertEqual(decoded, req)

    def test_command_request_roundtrip(self) -> None:
        cmd = CastCommandRequest(
            action="add_subtitle",
            positionMs=5000,
            offsetMs=-10000,
            speed=1.5,
            volume=80,
            trackType="sub",
            trackId=3,
            delayMs=500,
            scaleMode="original",
            subtitleUrl="http://192.168.0.10:9000/extra.srt",
            subtitleTitle="extra.srt",
            subtitleLang="zh",
            decoderMode="vulkan",
        )
        decoded = CastCommandRequest.from_dict(cmd.to_dict())
        self.assertEqual(decoded, cmd)

    def test_playback_state_defaults_and_tracks(self) -> None:
        default_state = CastPlaybackState()
        self.assertEqual(default_state.state, "idle")
        self.assertEqual(default_state.decoderMode, "auto")
        self.assertEqual(default_state.volume, 100)

        populated = CastPlaybackState(
            state="playing",
            title="Episode 1",
            positionMs=42000,
            durationMs=1440000,
            isPlaying=True,
            isBuffering=False,
            playbackSpeed=1.0,
            volume=75,
            subtitleDelayMs=0,
            videoScaleMode="fit",
            audioTracks=[CastTrackInfo(id=1, type="audio", title="Japanese", language="jpn", selected=True, codec="aac")],
            subtitleTracks=[
                CastTrackInfo(id=2, type="sub", title="Simplified", language="chi", selected=True, external=True, codec="ass")
            ],
            decoderMode="copy",
            hwdecCurrent="d3d11va-copy",
            errorMessage=None,
        )
        decoded = CastPlaybackState.from_dict(populated.to_dict())
        self.assertEqual(decoded, populated)


if __name__ == "__main__":
    unittest.main()
