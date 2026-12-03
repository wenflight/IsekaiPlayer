from __future__ import annotations

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from isekaicast_win.network import LanInterface, sanitize_service_instance_name, score_interface


class NetworkTest(unittest.TestCase):
    def test_interface_scoring_prefers_physical_ethernet_over_virtual_and_tun(self) -> None:
        candidates = [
            LanInterface("Mihomo", "198.18.0.1", score_interface("Mihomo", "198.18.0.1")),
            LanInterface("et_8_vdfl", "192.168.32.26", score_interface("et_8_vdfl", "192.168.32.26")),
            LanInterface("WLAN", "192.168.0.55", score_interface("WLAN", "192.168.0.55")),
            LanInterface("以太网", "192.168.0.21", score_interface("以太网", "192.168.0.21")),
        ]
        ordered = sorted(candidates, key=lambda x: (x.score, x.name.lower(), x.ip))
        self.assertEqual([x.name for x in ordered], ["以太网", "WLAN", "et_8_vdfl", "Mihomo"])

    def test_sanitize_service_instance_name(self) -> None:
        self.assertEqual(sanitize_service_instance_name("IsekaiCast (PC.Home)"), "IsekaiCast (PC-Home)")
        long_name = "桌面主机" * 30
        self.assertLessEqual(len(sanitize_service_instance_name(long_name).encode("utf-8")), 60)


if __name__ == "__main__":
    unittest.main()
