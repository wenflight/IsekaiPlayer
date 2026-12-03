from __future__ import annotations

import json
import sys
import unittest
import urllib.error
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from isekaicast_win.control_server import WindowsControlServer
from isekaicast_win.protocol import CastCommandRequest, CastLoadRequest, CastPlaybackState


class _FakePlayer:
    def __init__(self) -> None:
        self.state = CastPlaybackState()
        self.commands: list[CastCommandRequest] = []

    def get_state(self) -> CastPlaybackState:
        return self.state

    def load(self, req: CastLoadRequest) -> CastPlaybackState:
        self.state = CastPlaybackState(
            state="loading",
            title=req.title,
            positionMs=req.positionMs,
            playbackSpeed=req.playbackSpeed,
            videoScaleMode=req.videoScaleMode,
            subtitleDelayMs=req.subtitleDelayMs,
        )
        return self.state

    def execute_command(self, cmd: CastCommandRequest) -> CastPlaybackState:
        self.commands.append(cmd)
        if cmd.action == "pause":
            self.state.isPlaying = False
            self.state.state = "paused"
        elif cmd.action == "play":
            self.state.isPlaying = True
            self.state.state = "playing"
        elif cmd.action == "seek" and cmd.positionMs is not None:
            self.state.positionMs = cmd.positionMs
        elif cmd.action == "set_speed" and cmd.speed is not None:
            self.state.playbackSpeed = cmd.speed
        elif cmd.action == "set_volume" and cmd.volume is not None:
            self.state.volume = cmd.volume
        elif cmd.action == "set_sub_delay" and cmd.delayMs is not None:
            self.state.subtitleDelayMs = cmd.delayMs
        elif cmd.action == "set_scale_mode" and cmd.scaleMode:
            self.state.videoScaleMode = cmd.scaleMode
        elif cmd.action == "set_decoder_mode" and cmd.decoderMode:
            self.state.decoderMode = cmd.decoderMode
        elif cmd.action == "stop":
            self.state = CastPlaybackState()
        return self.state


class ControlServerTest(unittest.TestCase):
    def setUp(self) -> None:
        self.player = _FakePlayer()
        self.load_callbacks = 0
        self.device_name = "Test Receiver"
        self.server = WindowsControlServer(
            device_id="test-win-id",
            device_name_getter=lambda: self.device_name,
            player=self.player,
            app_version="1.0.7",
            preferred_port=0,
            on_load_requested=self._on_load,
        )
        self.port = self.server.start()
        self.base_url = f"http://127.0.0.1:{self.port}"

    def tearDown(self) -> None:
        self.server.stop()

    def _on_load(self) -> None:
        self.load_callbacks += 1

    def _get(self, path: str) -> tuple[int, dict]:
        with urllib.request.urlopen(f"{self.base_url}{path}", timeout=3) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))

    def _post(self, path: str, payload: dict | bytes) -> tuple[int, dict]:
        raw = payload if isinstance(payload, bytes) else json.dumps(payload).encode("utf-8")
        req = urllib.request.Request(
            f"{self.base_url}{path}",
            data=raw,
            method="POST",
            headers={"Content-Type": "application/json; charset=utf-8"},
        )
        with urllib.request.urlopen(req, timeout=3) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))

    def test_endpoints_and_error_codes(self) -> None:
        code, info = self._get("/api/info")
        self.assertEqual(code, 200)
        self.assertEqual(info["id"], "test-win-id")
        self.assertEqual(info["name"], "Test Receiver")
        self.assertEqual(info["port"], self.port)

        self.device_name = "Renamed PC"
        _, info2 = self._get("/api/info")
        self.assertEqual(info2["name"], "Renamed PC")

        _, state0 = self._get("/api/state")
        self.assertEqual(state0["state"], "idle")

        _, loaded = self._post(
            "/api/load",
            CastLoadRequest(title="Sample", videoUrl="http://127.0.0.1/video.mp4", positionMs=12000).to_dict(),
        )
        self.assertEqual(self.load_callbacks, 1)
        self.assertEqual(loaded["state"], "loading")
        self.assertEqual(loaded["title"], "Sample")
        self.assertEqual(loaded["positionMs"], 12000)

        for action, extra, check in [
            ("play", {}, lambda s: self.assertTrue(s["isPlaying"])),
            ("pause", {}, lambda s: self.assertFalse(s["isPlaying"])),
            ("seek", {"positionMs": 55000}, lambda s: self.assertEqual(s["positionMs"], 55000)),
            ("set_speed", {"speed": 1.5}, lambda s: self.assertEqual(s["playbackSpeed"], 1.5)),
            ("set_volume", {"volume": 45}, lambda s: self.assertEqual(s["volume"], 45)),
            ("set_sub_delay", {"delayMs": -500}, lambda s: self.assertEqual(s["subtitleDelayMs"], -500)),
            ("set_scale_mode", {"scaleMode": "fill"}, lambda s: self.assertEqual(s["videoScaleMode"], "fill")),
            ("set_decoder_mode", {"decoderMode": "vulkan"}, lambda s: self.assertEqual(s["decoderMode"], "vulkan")),
            ("select_track", {"trackType": "sub", "trackId": 2}, lambda s: self.assertIsInstance(s, dict)),
            ("add_subtitle", {"subtitleUrl": "http://127.0.0.1/s.ass"}, lambda s: self.assertIsInstance(s, dict)),
            ("stop", {}, lambda s: self.assertEqual(s["state"], "idle")),
        ]:
            _, st = self._post("/api/command", {"action": action, **extra})
            check(st)

        with self.assertRaises(urllib.error.HTTPError) as ctx_400:
            self._post("/api/command", b"{not-json")
        self.assertEqual(ctx_400.exception.code, 400)

        with self.assertRaises(urllib.error.HTTPError) as ctx_404:
            self._get("/api/does-not-exist")
        self.assertEqual(ctx_404.exception.code, 404)


if __name__ == "__main__":
    unittest.main()
