from __future__ import annotations

import json
import os
import shutil
import socket
import sys
import uuid
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from .protocol import ISEKAI_CAST_DEFAULT_PORT

VALID_DECODER_MODES = ("auto", "copy", "sw", "vulkan")


def get_config_dir() -> Path:
    appdata = os.environ.get("APPDATA")
    if appdata:
        return Path(appdata) / "IsekaiCast"
    return Path.home() / ".isekaicast"


def get_config_path() -> Path:
    return get_config_dir() / "config.json"


def default_device_name() -> str:
    host = socket.gethostname() or "Windows"
    return f"IsekaiCast ({host})"


@dataclass
class ReceiverConfig:
    device_id: str = field(default_factory=lambda: str(uuid.uuid4()))
    device_name: str = field(default_factory=default_device_name)
    port: int = ISEKAI_CAST_DEFAULT_PORT
    preferred_ip: str = ""
    decoder_mode: str = "auto"
    mpv_path: str = ""
    start_fullscreen: bool = False
    minimize_to_tray: bool = True
    enable_dlna: bool = True
    volume: int = 100
    _path: Path | None = field(default=None, init=False, repr=False, compare=False)

    def normalize(self) -> None:
        if not self.device_id:
            self.device_id = str(uuid.uuid4())
        if not self.device_name.strip():
            self.device_name = default_device_name()
        if not (1 <= int(self.port) <= 65535):
            self.port = ISEKAI_CAST_DEFAULT_PORT
        else:
            self.port = int(self.port)
        if self.decoder_mode not in VALID_DECODER_MODES:
            self.decoder_mode = "auto"
        self.volume = max(0, min(100, int(self.volume)))
        self.preferred_ip = (self.preferred_ip or "").strip()
        self.mpv_path = (self.mpv_path or "").strip()

    @classmethod
    def load(cls, path: Path | None = None) -> ReceiverConfig:
        target = path or get_config_path()
        cfg = cls()
        if target.is_file():
            try:
                raw = json.loads(target.read_text(encoding="utf-8"))
                if isinstance(raw, dict):
                    cfg = cls(
                        device_id=str(raw.get("device_id") or cfg.device_id),
                        device_name=str(raw.get("device_name") or cfg.device_name),
                        port=int(raw.get("port") or ISEKAI_CAST_DEFAULT_PORT),
                        preferred_ip=str(raw.get("preferred_ip") or ""),
                        decoder_mode=str(raw.get("decoder_mode") or "auto"),
                        mpv_path=str(raw.get("mpv_path") or ""),
                        start_fullscreen=bool(raw.get("start_fullscreen", False)),
                        minimize_to_tray=bool(raw.get("minimize_to_tray", True)),
                        enable_dlna=bool(raw.get("enable_dlna", True)),
                        volume=int(raw.get("volume", 100)),
                    )
            except Exception:
                pass
        cfg.normalize()
        cfg._path = target
        if not target.is_file():
            cfg.save(target)
        return cfg

    def to_dict(self) -> dict[str, Any]:
        return {
            "device_id": self.device_id,
            "device_name": self.device_name,
            "port": self.port,
            "preferred_ip": self.preferred_ip,
            "decoder_mode": self.decoder_mode,
            "mpv_path": self.mpv_path,
            "start_fullscreen": self.start_fullscreen,
            "minimize_to_tray": self.minimize_to_tray,
            "enable_dlna": self.enable_dlna,
            "volume": self.volume,
        }

    def save(self, path: Path | None = None) -> None:
        self.normalize()
        target = path or self._path or get_config_path()
        self._path = target
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(
            json.dumps(self.to_dict(), ensure_ascii=False, indent=2),
            encoding="utf-8",
        )


def _prefer_exe_over_com(candidate: Path) -> Path | None:
    if not candidate.is_file():
        return None
    if candidate.suffix.lower() == ".com":
        sibling_exe = candidate.with_suffix(".exe")
        if sibling_exe.is_file():
            return sibling_exe
    return candidate


def find_mpv_executable(configured_path: str = "") -> str | None:
    candidates: list[Path] = []

    if configured_path:
        candidates.append(Path(configured_path))

    if getattr(sys, "frozen", False):
        exe_dir = Path(sys.executable).resolve().parent
        candidates.append(exe_dir / "mpv" / "mpv.exe")
        candidates.append(exe_dir / "mpv.exe")
    else:
        pkg_root = Path(__file__).resolve().parent.parent
        candidates.append(pkg_root / "mpv" / "mpv.exe")
        candidates.append(pkg_root / "mpv.exe")

    for name in ("mpv.exe", "mpv"):
        which_path = shutil.which(name)
        if which_path:
            candidates.append(Path(which_path))

    user_profile = Path(os.environ.get("USERPROFILE", Path.home()))
    program_files = Path(os.environ.get("ProgramFiles", r"C:\Program Files"))
    program_files_x86 = Path(os.environ.get("ProgramFiles(x86)", r"C:\Program Files (x86)"))
    local_app_data = Path(os.environ.get("LOCALAPPDATA", user_profile / "AppData" / "Local"))

    candidates.extend([
        user_profile / "scoop" / "apps" / "mpv" / "current" / "mpv.exe",
        user_profile / "scoop" / "shims" / "mpv.exe",
        program_files / "mpv" / "mpv.exe",
        program_files_x86 / "mpv" / "mpv.exe",
        local_app_data / "Programs" / "mpv" / "mpv.exe",
        Path(r"C:\ProgramData\chocolatey\bin\mpv.exe"),
        Path(r"C:\mpv\mpv.exe"),
    ])

    for item in candidates:
        resolved = _prefer_exe_over_com(item)
        if resolved is not None:
            return str(resolved)
    return None
