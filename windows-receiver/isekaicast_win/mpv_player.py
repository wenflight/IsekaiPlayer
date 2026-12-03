from __future__ import annotations

import copy
import itertools
import os
import subprocess
import threading
import time
from pathlib import Path
from typing import Any, Callable

import win32con
import win32gui
import win32process

from .config import ReceiverConfig, find_mpv_executable
from .mpv_ipc import MpvIpcClient
from .protocol import (
    CastCommandRequest,
    CastLoadRequest,
    CastPlaybackState,
    CastTrackInfo,
)


class WindowsMpvPlayer:
    MODE_AUTO = "auto"
    MODE_COPY = "copy"
    MODE_SW = "sw"
    MODE_VULKAN = "vulkan"

    _PIPE_COUNTER = itertools.count(1)

    _DECODER_ARGS = {
        MODE_AUTO: ["--vo=gpu", "--hwdec=auto-safe"],
        MODE_COPY: ["--vo=gpu", "--hwdec=d3d11va-copy,dxva2-copy,auto-copy"],
        MODE_SW: ["--vo=gpu", "--hwdec=no"],
        MODE_VULKAN: ["--vo=gpu-next", "--gpu-api=vulkan", "--hwdec=auto-safe"],
    }

    _OBSERVED_PROPERTIES = (
        (1, "time-pos"),
        (2, "duration"),
        (3, "speed"),
        (4, "volume"),
        (5, "sub-delay"),
        (6, "pause"),
        (7, "paused-for-cache"),
        (8, "eof-reached"),
        (9, "hwdec-current"),
        (10, "track-list"),
        (11, "fullscreen"),
    )

    def __init__(
        self,
        config: ReceiverConfig,
        on_state_changed: Callable[[CastPlaybackState], None] | None = None,
    ) -> None:
        self._config = config
        self._on_state_changed = on_state_changed
        self._state_lock = threading.RLock()
        self._lifecycle_lock = threading.RLock()

        self._state = CastPlaybackState(
            decoderMode=self.normalize_mode(config.decoder_mode),
            volume=config.volume,
        )
        self._fullscreen = False
        self._process: subprocess.Popen[bytes] | None = None
        self._ipc: MpvIpcClient | None = None
        self._generation = 0
        self._pending_load: CastLoadRequest | None = None
        self._last_load: CastLoadRequest | None = None
        self._stopping_or_restarting = False

    @classmethod
    def normalize_mode(cls, mode: str | None) -> str:
        if mode in (cls.MODE_AUTO, cls.MODE_COPY, cls.MODE_SW, cls.MODE_VULKAN):
            return mode
        return cls.MODE_AUTO

    @property
    def is_fullscreen(self) -> bool:
        with self._state_lock:
            return self._fullscreen

    def get_mpv_executable(self) -> str | None:
        return find_mpv_executable(self._config.mpv_path)

    def get_state(self) -> CastPlaybackState:
        with self._state_lock:
            return copy.deepcopy(self._state)

    def _emit_state(self) -> CastPlaybackState:
        snap = self.get_state()
        if self._on_state_changed is not None:
            try:
                self._on_state_changed(snap)
            except Exception:
                pass
        return snap

    def _update_state(self, **kwargs: Any) -> CastPlaybackState:
        with self._state_lock:
            for k, v in kwargs.items():
                setattr(self._state, k, v)
        return self._emit_state()

    def _ensure_mpv_running(self, title: str = "IsekaiCast") -> MpvIpcClient:
        with self._lifecycle_lock:
            if (
                self._process is not None
                and self._process.poll() is None
                and self._ipc is not None
                and self._ipc.is_connected
            ):
                return self._ipc

            self._terminate_process_locked()

            mpv_exe = self.get_mpv_executable()
            if not mpv_exe:
                raise FileNotFoundError("未找到 mpv.exe，请在设置中指定 mpv 路径或安装 mpv。")

            self._generation += 1
            gen = self._generation
            pipe_path = rf"\\.\pipe\isekaicast-mpv-{os.getpid()}-{next(self._PIPE_COUNTER)}"

            mode = self.normalize_mode(self._config.decoder_mode)
            args = [
                mpv_exe,
                "--idle=yes",
                "--force-window=immediate",
                "--keep-open=yes",
                "--osc=yes",
                "--osd-bar=yes",
                "--cache=yes",
                "--demuxer-max-bytes=64MiB",
                "--demuxer-max-back-bytes=32MiB",
                "--tls-verify=no",
                "--sub-auto=no",
                "--sub-ass-override=scale",
                "--hwdec-codecs=all",
                f"--volume={self._config.volume}",
                f"--title={title or 'IsekaiCast'}",
                f"--input-ipc-server={pipe_path}",
                *self._DECODER_ARGS[mode],
            ]
            if self._config.start_fullscreen:
                args.append("--fs")

            creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
            proc = subprocess.Popen(
                args,
                stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                creationflags=creationflags,
            )
            self._process = proc

            ipc = MpvIpcClient(
                on_event=lambda msg, g=gen: self._on_mpv_event(msg, g),
                on_disconnect=lambda g=gen: self._on_mpv_disconnect(g),
            )
            try:
                ipc.connect(pipe_path, timeout=8.0)
            except Exception:
                ipc.close()
                self._terminate_process_locked()
                raise

            self._ipc = ipc
            for obs_id, prop in self._OBSERVED_PROPERTIES:
                ipc.send_command(["observe_property", obs_id, prop], wait_reply=False)
            ipc.send_command(["request_log_messages", "error"], wait_reply=False)

            watcher = threading.Thread(
                target=self._watch_process_exit,
                args=(proc, gen),
                name=f"MpvExitWatcher-{gen}",
                daemon=True,
            )
            watcher.start()
            return ipc

    def _watch_process_exit(self, proc: subprocess.Popen[bytes], gen: int) -> None:
        proc.wait()
        self._handle_mpv_gone(gen)

    def _on_mpv_disconnect(self, gen: int) -> None:
        self._handle_mpv_gone(gen)

    def _handle_mpv_gone(self, gen: int) -> None:
        with self._lifecycle_lock:
            if gen != self._generation or self._stopping_or_restarting:
                return
            if self._ipc is not None:
                self._ipc.close()
                self._ipc = None
            if self._process is not None and self._process.poll() is not None:
                self._process = None
            self._pending_load = None
            self._last_load = None

        with self._state_lock:
            if self._state.state == "idle":
                return
            self._fullscreen = False
            self._state = CastPlaybackState(
                decoderMode=self.normalize_mode(self._config.decoder_mode),
                volume=self._config.volume,
            )
        self._emit_state()

    def _terminate_process_locked(self) -> None:
        if self._ipc is not None:
            try:
                if self._ipc.is_connected:
                    self._ipc.send_command(["quit"], wait_reply=False)
            except Exception:
                pass
            self._ipc.close()
            self._ipc = None

        proc = self._process
        self._process = None
        if proc is not None and proc.poll() is None:
            try:
                proc.wait(timeout=1.5)
            except subprocess.TimeoutExpired:
                try:
                    proc.terminate()
                    proc.wait(timeout=1.5)
                except subprocess.TimeoutExpired:
                    try:
                        proc.kill()
                    except Exception:
                        pass

    def load(self, request: CastLoadRequest) -> CastPlaybackState:
        with self._lifecycle_lock:
            self._stopping_or_restarting = False
            self._last_load = copy.deepcopy(request)
            self._pending_load = copy.deepcopy(request)

            with self._state_lock:
                self._state = CastPlaybackState(
                    state="loading",
                    title=request.title,
                    positionMs=max(0, int(request.positionMs)),
                    durationMs=0,
                    isPlaying=False,
                    isBuffering=True,
                    playbackSpeed=float(request.playbackSpeed or 1.0),
                    volume=self._config.volume,
                    subtitleDelayMs=int(request.subtitleDelayMs or 0),
                    videoScaleMode=request.videoScaleMode or "fit",
                    audioTracks=[],
                    subtitleTracks=[],
                    decoderMode=self.normalize_mode(self._config.decoder_mode),
                    hwdecCurrent="",
                    errorMessage=None,
                )
            self._emit_state()

            try:
                ipc = self._ensure_mpv_running(title=request.title)
            except Exception as exc:
                self._pending_load = None
                return self._update_state(
                    state="idle",
                    isPlaying=False,
                    isBuffering=False,
                    errorMessage=str(exc),
                )

            ipc.send_command(["set_property", "title", request.title or "IsekaiCast"], wait_reply=False)
            if request.positionMs > 0:
                ipc.send_command(["set_property", "start", f"+{request.positionMs / 1000.0:.3f}"], wait_reply=False)
            else:
                ipc.send_command(["set_property", "start", "none"], wait_reply=False)

            ok, _, err = ipc.send_command(["loadfile", request.videoUrl, "replace"], wait_reply=True, timeout=4.0)
            if not ok and err:
                self._update_state(isBuffering=False, errorMessage=f"加载失败: {err}")
            return self.get_state()

    def _on_mpv_event(self, msg: dict[str, Any], gen: int) -> None:
        with self._lifecycle_lock:
            if gen != self._generation:
                return

        ev = msg.get("event")
        if ev == "property-change":
            self._handle_property_change(msg.get("name"), msg.get("data"))
        elif ev == "file-loaded":
            threading.Thread(
                target=self._on_file_loaded,
                args=(gen,),
                name="MpvOnFileLoaded",
                daemon=True,
            ).start()
        elif ev == "end-file":
            reason = msg.get("reason")
            with self._state_lock:
                cur_state = self._state.state
                if cur_state != "loading":
                    err_text = self._state.errorMessage
                    if reason == "error":
                        file_err = msg.get("file_error") or "播放失败"
                        err_text = f"mpv 播放错误: {file_err}"
                    self._state.isPlaying = False
                    self._state.isBuffering = False
                    self._state.errorMessage = err_text
            self._emit_state()
        elif ev == "log-message":
            level = msg.get("level", "")
            prefix = msg.get("prefix", "mpv")
            text = (msg.get("text") or "").strip()
            if level in ("fatal", "error") and text:
                with self._state_lock:
                    if self._state.state != "idle":
                        self._state.errorMessage = f"[{prefix}] {text}"
                self._emit_state()

    def _handle_property_change(self, name: str | None, data: Any) -> None:
        if not name:
            return
        if name == "track-list":
            self._apply_track_list(data)
            return

        changed = True
        with self._state_lock:
            if name == "time-pos":
                if isinstance(data, (int, float)):
                    self._state.positionMs = max(0, int(round(float(data) * 1000.0)))
                else:
                    changed = False
            elif name == "duration":
                if isinstance(data, (int, float)):
                    self._state.durationMs = max(0, int(round(float(data) * 1000.0)))
                else:
                    changed = False
            elif name == "speed":
                if isinstance(data, (int, float)):
                    self._state.playbackSpeed = float(data)
                else:
                    changed = False
            elif name == "volume":
                if isinstance(data, (int, float)):
                    vol = max(0, min(100, int(round(float(data)))))
                    self._state.volume = vol
                    self._config.volume = vol
                else:
                    changed = False
            elif name == "sub-delay":
                if isinstance(data, (int, float)):
                    self._state.subtitleDelayMs = int(round(float(data) * 1000.0))
                else:
                    changed = False
            elif name == "pause":
                if isinstance(data, bool) and self._state.state != "idle":
                    self._state.isPlaying = not data
                    self._state.state = "paused" if data else "playing"
                else:
                    changed = False
            elif name == "paused-for-cache":
                if isinstance(data, bool):
                    self._state.isBuffering = data
                else:
                    changed = False
            elif name == "eof-reached":
                if data is True and self._state.state != "idle":
                    self._state.isPlaying = False
                    self._state.state = "paused"
                else:
                    changed = False
            elif name == "hwdec-current":
                self._state.hwdecCurrent = str(data or "")
            elif name == "fullscreen":
                if isinstance(data, bool):
                    self._fullscreen = data
                changed = False
            else:
                changed = False

        if changed:
            self._emit_state()

    def _on_file_loaded(self, gen: int) -> None:
        with self._lifecycle_lock:
            if gen != self._generation or self._ipc is None:
                return
            ipc = self._ipc
            req = self._pending_load
            self._pending_load = None

        self._update_state(
            state="playing",
            isPlaying=True,
            isBuffering=False,
            errorMessage=None,
        )
        ipc.send_command(["set_property", "pause", False], wait_reply=False)

        if req is not None:
            ipc.send_command(["set_property", "speed", float(req.playbackSpeed or 1.0)], wait_reply=False)
            ipc.send_command(["set_property", "sub-delay", req.subtitleDelayMs / 1000.0], wait_reply=False)
            self._apply_scale_mode_ipc(ipc, req.videoScaleMode)

            if req.selectedAudioId is not None:
                ipc.send_command(["set_property", "aid", req.selectedAudioId], wait_reply=False)

            selected_sub_url = req.selectedSubtitleUrl
            if selected_sub_url:
                ipc.send_command(["set_property", "sid", "no"], wait_reply=False)
                preferred = next((s for s in req.subtitles if s.url == selected_sub_url), None)
                if preferred is not None:
                    self._send_sub_add(ipc, preferred.url, "select", preferred.title, preferred.language)
                else:
                    self._send_sub_add(ipc, selected_sub_url, "select", None, None)
                for sub in req.subtitles:
                    if sub.url != selected_sub_url:
                        self._send_sub_add(ipc, sub.url, "auto", sub.title, sub.language)
            else:
                for sub in req.subtitles:
                    self._send_sub_add(ipc, sub.url, "auto", sub.title, sub.language)
                if req.selectedEmbeddedSubId is not None:
                    ipc.send_command(["set_property", "sid", req.selectedEmbeddedSubId], wait_reply=False)

        self._refresh_tracks(ipc)

    @staticmethod
    def _send_sub_add(
        ipc: MpvIpcClient,
        url: str,
        flag: str,
        title: str | None,
        lang: str | None,
    ) -> None:
        args: list[Any] = ["sub-add", url, flag]
        clean_title = (title or "").strip()
        clean_lang = (lang or "").strip()
        if clean_title and clean_lang:
            args.extend([clean_title, clean_lang])
        elif clean_title:
            args.append(clean_title)
        elif clean_lang:
            args.extend([clean_lang, clean_lang])
        ipc.send_command(args, wait_reply=True, timeout=3.0)

    def _refresh_tracks(self, ipc: MpvIpcClient | None = None) -> None:
        target = ipc or self._ipc
        if target is None or not target.is_connected:
            return
        ok, data, _ = target.send_command(["get_property", "track-list"], wait_reply=True, timeout=2.0)
        if ok:
            self._apply_track_list(data)

    def _apply_track_list(self, raw_tracks: Any) -> None:
        if not isinstance(raw_tracks, list):
            return
        audio: list[CastTrackInfo] = []
        subs: list[CastTrackInfo] = []
        for item in raw_tracks:
            if not isinstance(item, dict):
                continue
            if item.get("albumart") is True:
                continue
            track_type = item.get("type")
            track_id = item.get("id")
            if not isinstance(track_type, str) or not isinstance(track_id, int):
                continue
            lang = item.get("lang")
            info = CastTrackInfo(
                id=track_id,
                type=track_type,
                title=str(item.get("title") or ""),
                language=str(lang) if isinstance(lang, str) and lang.strip() else None,
                selected=bool(item.get("selected", False)),
                external=bool(item.get("external", False)),
                codec=str(item.get("codec") or ""),
            )
            if track_type == "audio":
                audio.append(info)
            elif track_type == "sub":
                subs.append(info)

        self._update_state(audioTracks=audio, subtitleTracks=subs)

    def _apply_scale_mode_ipc(self, ipc: MpvIpcClient, mode: str | None) -> None:
        if mode == "fill":
            ipc.send_command(["set_property", "video-unscaled", "no"], wait_reply=False)
            ipc.send_command(["set_property", "panscan", 1.0], wait_reply=False)
        elif mode == "original":
            ipc.send_command(["set_property", "video-unscaled", "yes"], wait_reply=False)
            ipc.send_command(["set_property", "panscan", 0.0], wait_reply=False)
        else:
            ipc.send_command(["set_property", "video-unscaled", "no"], wait_reply=False)
            ipc.send_command(["set_property", "panscan", 0.0], wait_reply=False)

    def set_decoder_mode(self, mode: str) -> CastPlaybackState:
        normalized = self.normalize_mode(mode)
        self._config.decoder_mode = normalized
        self._config.save()

        with self._lifecycle_lock:
            snap = self.get_state()
            active_req = copy.deepcopy(self._last_load)
            is_idle = snap.state == "idle" or active_req is None

            if is_idle:
                return self._update_state(decoderMode=normalized, hwdecCurrent="", errorMessage=None)

            self._stopping_or_restarting = True
            try:
                self._terminate_process_locked()
            finally:
                self._stopping_or_restarting = False

            selected_audio = next((t.id for t in snap.audioTracks if t.selected), active_req.selectedAudioId)
            selected_sub = next((t for t in snap.subtitleTracks if t.selected), None)
            selected_sub_id = selected_sub.id if (selected_sub and not selected_sub.external) else active_req.selectedEmbeddedSubId
            selected_sub_url = active_req.selectedSubtitleUrl
            if selected_sub and selected_sub.external:
                matched = next(
                    (
                        s.url
                        for s in active_req.subtitles
                        if selected_sub.title and (selected_sub.title in s.title or s.title in selected_sub.title)
                    ),
                    None,
                )
                if matched:
                    selected_sub_url = matched

            reloaded = CastLoadRequest(
                title=active_req.title,
                videoUrl=active_req.videoUrl,
                positionMs=max(0, snap.positionMs),
                playbackSpeed=snap.playbackSpeed,
                subtitles=active_req.subtitles,
                selectedSubtitleUrl=selected_sub_url,
                selectedEmbeddedSubId=selected_sub_id,
                selectedAudioId=selected_audio,
                subtitleDelayMs=snap.subtitleDelayMs,
                videoScaleMode=snap.videoScaleMode,
            )
            return self.load(reloaded)

    def execute_command(self, cmd: CastCommandRequest) -> CastPlaybackState:
        action = cmd.action
        if action == "stop":
            return self.stop()
        if action == "set_decoder_mode" and cmd.decoderMode:
            return self.set_decoder_mode(cmd.decoderMode)

        with self._lifecycle_lock:
            ipc = self._ipc
        if ipc is None or not ipc.is_connected:
            return self.get_state()

        if action == "play":
            ipc.send_command(["set_property", "pause", False], wait_reply=True, timeout=2.0)
        elif action == "pause":
            ipc.send_command(["set_property", "pause", True], wait_reply=True, timeout=2.0)
        elif action == "toggle_play":
            ipc.send_command(["cycle", "pause"], wait_reply=True, timeout=2.0)
        elif action == "seek" and cmd.positionMs is not None:
            sec = max(0, int(cmd.positionMs)) / 1000.0
            ipc.send_command(["seek", sec, "absolute+keyframes"], wait_reply=True, timeout=2.0)
        elif action == "seek_by" and cmd.offsetMs is not None:
            cur_ms = self.get_state().positionMs
            target_sec = max(0, cur_ms + int(cmd.offsetMs)) / 1000.0
            ipc.send_command(["seek", target_sec, "absolute+keyframes"], wait_reply=True, timeout=2.0)
        elif action == "set_speed" and cmd.speed is not None:
            sp = max(0.25, min(4.0, float(cmd.speed)))
            ipc.send_command(["set_property", "speed", sp], wait_reply=True, timeout=2.0)
            self._update_state(playbackSpeed=sp)
        elif action == "set_volume" and cmd.volume is not None:
            vol = max(0, min(100, int(cmd.volume)))
            self._config.volume = vol
            self._config.save()
            ipc.send_command(["set_property", "volume", float(vol)], wait_reply=True, timeout=2.0)
            self._update_state(volume=vol)
        elif action == "select_track" and cmd.trackType and cmd.trackId is not None:
            prop = {"audio": "aid", "sub": "sid", "video": "vid"}.get(cmd.trackType)
            if prop:
                if cmd.trackId == -1:
                    val: Any = "no"
                elif cmd.trackId == -2:
                    val = "auto"
                else:
                    val = int(cmd.trackId)
                ipc.send_command(["set_property", prop, val], wait_reply=True, timeout=2.0)
                self._refresh_tracks(ipc)
        elif action == "set_sub_delay" and cmd.delayMs is not None:
            delay_ms = int(cmd.delayMs)
            ipc.send_command(["set_property", "sub-delay", delay_ms / 1000.0], wait_reply=True, timeout=2.0)
            self._update_state(subtitleDelayMs=delay_ms)
        elif action == "set_scale_mode" and cmd.scaleMode:
            self._apply_scale_mode_ipc(ipc, cmd.scaleMode)
            self._update_state(videoScaleMode=cmd.scaleMode)
        elif action == "add_subtitle" and cmd.subtitleUrl:
            ipc.send_command(["set_property", "sid", "no"], wait_reply=True, timeout=2.0)
            self._send_sub_add(ipc, cmd.subtitleUrl, "select", cmd.subtitleTitle, cmd.subtitleLang)
            self._refresh_tracks(ipc)

        return self.get_state()

    def add_local_subtitle(self, file_path: str) -> CastPlaybackState:
        with self._lifecycle_lock:
            ipc = self._ipc
        if ipc is None or not ipc.is_connected or not file_path:
            return self.get_state()
        title = Path(file_path).name
        ipc.send_command(["set_property", "sid", "no"], wait_reply=True, timeout=2.0)
        self._send_sub_add(ipc, file_path, "select", title, None)
        self._refresh_tracks(ipc)
        return self.get_state()

    def toggle_fullscreen(self) -> None:
        with self._lifecycle_lock:
            ipc = self._ipc
        if ipc is not None and ipc.is_connected:
            ipc.send_command(["cycle", "fullscreen"], wait_reply=False)

    def focus_mpv_window(self) -> bool:
        with self._lifecycle_lock:
            proc = self._process
        if proc is None or proc.poll() is not None:
            return False

        target_pid = proc.pid
        found_hwnds: list[int] = []

        def _enum_cb(hwnd: int, _lparam: Any) -> bool:
            if not win32gui.IsWindowVisible(hwnd):
                return True
            _, win_pid = win32process.GetWindowThreadProcessId(hwnd)
            if win_pid == target_pid:
                found_hwnds.append(hwnd)
            return True

        try:
            win32gui.EnumWindows(_enum_cb, None)
            if not found_hwnds:
                return False
            hwnd = found_hwnds[0]
            if win32gui.IsIconic(hwnd):
                win32gui.ShowWindow(hwnd, win32con.SW_RESTORE)
            win32gui.SetForegroundWindow(hwnd)
            return True
        except Exception:
            return False

    def stop(self) -> CastPlaybackState:
        with self._lifecycle_lock:
            self._stopping_or_restarting = True
            try:
                self._pending_load = None
                self._last_load = None
                self._terminate_process_locked()
            finally:
                self._stopping_or_restarting = False

        with self._state_lock:
            self._fullscreen = False
            self._state = CastPlaybackState(
                decoderMode=self.normalize_mode(self._config.decoder_mode),
                volume=self._config.volume,
            )
        return self._emit_state()

    def destroy(self) -> None:
        self.stop()
