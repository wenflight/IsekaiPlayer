from __future__ import annotations

import json
import sys
import tempfile
import time
import unittest
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from isekaicast_win.config import ReceiverConfig, find_mpv_executable
from isekaicast_win.control_server import WindowsControlServer
from isekaicast_win.mpv_player import WindowsMpvPlayer
from isekaicast_win.protocol import CastLoadRequest


def _wait_until(predicate, timeout: float = 8.0, interval: float = 0.15) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if predicate():
            return True
        time.sleep(interval)
    return False


class MpvLiveIntegrationTest(unittest.TestCase):
    @unittest.skipUnless(find_mpv_executable() is not None, "mpv.exe not found on this machine")
    def test_end_to_end_live_mpv_ipc_via_http(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            cfg = ReceiverConfig(
                device_id="live-test-id",
                device_name="Live Test Receiver",
                port=0,
                decoder_mode="sw",
                minimize_to_tray=False,
                volume=80,
            )
            cfg.save(Path(tmpdir) / "config.json")

            player = WindowsMpvPlayer(config=cfg)
            server = WindowsControlServer(
                device_id=cfg.device_id,
                device_name_getter=lambda: cfg.device_name,
                player=player,
                preferred_port=0,
            )
            port = server.start()
            base_url = f"http://127.0.0.1:{port}"

            try:
                load_req = CastLoadRequest(
                    title="Lavfi Live Test",
                    videoUrl="av://lavfi:testsrc=duration=10:size=320x240:rate=25",
                    positionMs=0,
                    playbackSpeed=1.0,
                )
                req = urllib.request.Request(
                    f"{base_url}/api/load",
                    data=json.dumps(load_req.to_dict()).encode("utf-8"),
                    method="POST",
                    headers={"Content-Type": "application/json; charset=utf-8"},
                )
                with urllib.request.urlopen(req, timeout=8) as resp:
                    self.assertEqual(resp.status, 200)

                def get_state() -> dict:
                    with urllib.request.urlopen(f"{base_url}/api/state", timeout=3) as resp:
                        return json.loads(resp.read().decode("utf-8"))

                self.assertTrue(
                    _wait_until(lambda: get_state()["state"] == "playing", timeout=10.0),
                    f"mpv did not reach playing state; latest={get_state()}",
                )

                def send_cmd(payload: dict) -> dict:
                    r = urllib.request.Request(
                        f"{base_url}/api/command",
                        data=json.dumps(payload).encode("utf-8"),
                        method="POST",
                        headers={"Content-Type": "application/json; charset=utf-8"},
                    )
                    with urllib.request.urlopen(r, timeout=5) as resp:
                        return json.loads(resp.read().decode("utf-8"))

                send_cmd({"action": "pause"})
                self.assertTrue(
                    _wait_until(lambda: get_state()["isPlaying"] is False, timeout=4.0),
                    f"pause did not reflect; latest={get_state()}",
                )

                send_cmd({"action": "set_speed", "speed": 1.5})
                self.assertTrue(
                    _wait_until(lambda: abs(get_state()["playbackSpeed"] - 1.5) < 0.05, timeout=4.0),
                    f"speed did not update; latest={get_state()}",
                )

                send_cmd({"action": "set_volume", "volume": 60})
                self.assertTrue(
                    _wait_until(lambda: get_state()["volume"] == 60, timeout=4.0),
                    f"volume did not update; latest={get_state()}",
                )

                stopped = send_cmd({"action": "stop"})
                self.assertEqual(stopped["state"], "idle")
                self.assertIsNone(player._process)
            finally:
                server.stop()
                player.destroy()


if __name__ == "__main__":
    unittest.main()
