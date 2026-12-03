from __future__ import annotations

import itertools
import json
import threading
import time
from typing import Any, Callable

import pywintypes
import win32event
import win32file
import winerror


class MpvIpcClient:
    """Full-duplex Windows Named Pipe JSON IPC client for mpv using overlapped I/O."""

    def __init__(
        self,
        on_event: Callable[[dict[str, Any]], None] | None = None,
        on_disconnect: Callable[[], None] | None = None,
    ) -> None:
        self._on_event = on_event
        self._on_disconnect = on_disconnect
        self._pipe_handle: Any = None
        self._stop_event: Any = None
        self._write_event: Any = None
        self._reader_thread: threading.Thread | None = None
        self._write_lock = threading.Lock()
        self._pending_lock = threading.Lock()
        self._pending: dict[int, tuple[threading.Event, list[dict[str, Any]]]] = {}
        self._req_ids = itertools.count(1)
        self._closed = False

    @property
    def is_connected(self) -> bool:
        return self._pipe_handle is not None and not self._closed

    def connect(self, pipe_path: str, timeout: float = 8.0) -> None:
        self.close()
        self._closed = False
        deadline = time.monotonic() + timeout
        handle = None
        last_err: Exception | None = None

        while time.monotonic() < deadline:
            try:
                handle = win32file.CreateFile(
                    pipe_path,
                    win32file.GENERIC_READ | win32file.GENERIC_WRITE,
                    0,
                    None,
                    win32file.OPEN_EXISTING,
                    win32file.FILE_FLAG_OVERLAPPED,
                    None,
                )
                break
            except pywintypes.error as exc:
                last_err = exc
                if exc.winerror in (winerror.ERROR_FILE_NOT_FOUND, winerror.ERROR_PIPE_BUSY):
                    time.sleep(0.05)
                    continue
                raise

        if handle is None:
            raise TimeoutError(f"Timed out connecting to mpv pipe {pipe_path}: {last_err}")

        self._pipe_handle = handle
        self._stop_event = win32event.CreateEvent(None, True, False, None)
        self._write_event = win32event.CreateEvent(None, True, False, None)
        self._reader_thread = threading.Thread(
            target=self._reader_loop,
            name="MpvIpcReader",
            daemon=True,
        )
        self._reader_thread.start()

    def send_command(
        self,
        command: list[Any],
        wait_reply: bool = True,
        timeout: float = 3.0,
    ) -> tuple[bool, Any, str | None]:
        handle = self._pipe_handle
        if handle is None or self._closed:
            return False, None, "IPC not connected"

        req_id = next(self._req_ids)
        payload: dict[str, Any] = {"command": command, "request_id": req_id}
        data = (json.dumps(payload, ensure_ascii=False) + "\n").encode("utf-8")

        ev: threading.Event | None = None
        holder: list[dict[str, Any]] = []
        if wait_reply:
            ev = threading.Event()
            with self._pending_lock:
                self._pending[req_id] = (ev, holder)

        try:
            ok = self._write_overlapped(handle, data, timeout)
            if not ok:
                return False, None, "IPC write failed"
            if not wait_reply or ev is None:
                return True, None, None
            if not ev.wait(timeout=timeout):
                return False, None, f"IPC command timeout: {command[0] if command else ''}"
            if not holder:
                return False, None, "IPC disconnected"
            reply = holder[0]
            err = reply.get("error", "unknown error")
            return err == "success", reply.get("data"), None if err == "success" else str(err)
        finally:
            if wait_reply:
                with self._pending_lock:
                    self._pending.pop(req_id, None)

    def _write_overlapped(self, handle: Any, data: bytes, timeout: float) -> bool:
        with self._write_lock:
            if self._closed or self._pipe_handle is None or self._write_event is None or self._stop_event is None:
                return False
            try:
                win32event.ResetEvent(self._write_event)
                ov = pywintypes.OVERLAPPED()
                ov.hEvent = self._write_event
                err, _ = win32file.WriteFile(handle, data, ov)
                if err == 0:
                    win32file.GetOverlappedResult(handle, ov, True)
                    return True
                if err == winerror.ERROR_IO_PENDING:
                    rc = win32event.WaitForMultipleObjects(
                        [self._stop_event, self._write_event],
                        False,
                        max(100, int(timeout * 1000)),
                    )
                    if rc == win32event.WAIT_OBJECT_0 + 1:
                        win32file.GetOverlappedResult(handle, ov, False)
                        return True
                    try:
                        win32file.CancelIoEx(handle, ov)
                    except Exception:
                        pass
                    return False
                return False
            except pywintypes.error:
                return False

    def _reader_loop(self) -> None:
        handle = self._pipe_handle
        stop_event = self._stop_event
        if handle is None or stop_event is None:
            return

        read_event = win32event.CreateEvent(None, True, False, None)
        buf = win32file.AllocateReadBuffer(16384)
        pending_bytes = bytearray()

        try:
            while not self._closed:
                win32event.ResetEvent(read_event)
                ov = pywintypes.OVERLAPPED()
                ov.hEvent = read_event
                try:
                    err, _ = win32file.ReadFile(handle, buf, ov)
                except pywintypes.error as exc:
                    if exc.winerror in (winerror.ERROR_BROKEN_PIPE, winerror.ERROR_NO_DATA, winerror.ERROR_OPERATION_ABORTED):
                        break
                    break

                if err == winerror.ERROR_IO_PENDING:
                    rc = win32event.WaitForMultipleObjects(
                        [stop_event, read_event],
                        False,
                        win32event.INFINITE,
                    )
                    if rc == win32event.WAIT_OBJECT_0:
                        try:
                            win32file.CancelIoEx(handle, ov)
                        except Exception:
                            pass
                        break
                    if rc != win32event.WAIT_OBJECT_0 + 1:
                        break
                    try:
                        nbytes = win32file.GetOverlappedResult(handle, ov, False)
                    except pywintypes.error:
                        break
                elif err == 0:
                    try:
                        nbytes = win32file.GetOverlappedResult(handle, ov, True)
                    except pywintypes.error:
                        break
                else:
                    break

                if nbytes <= 0:
                    break

                pending_bytes.extend(bytes(buf[:nbytes]))
                while b"\n" in pending_bytes:
                    line, _, rest = pending_bytes.partition(b"\n")
                    pending_bytes = bytearray(rest)
                    text = line.decode("utf-8", errors="replace").strip()
                    if text:
                        self._handle_line(text)
        finally:
            try:
                win32file.CloseHandle(read_event)
            except Exception:
                pass
            self._fail_pending()
            was_closed = self._closed
            self._close_handles_only()
            if not was_closed and self._on_disconnect is not None:
                try:
                    self._on_disconnect()
                except Exception:
                    pass

    def _handle_line(self, text: str) -> None:
        try:
            msg = json.loads(text)
        except json.JSONDecodeError:
            return
        if not isinstance(msg, dict):
            return

        req_id = msg.get("request_id")
        if isinstance(req_id, int):
            with self._pending_lock:
                entry = self._pending.get(req_id)
            if entry is not None:
                ev, holder = entry
                holder.append(msg)
                ev.set()
                return

        if "event" in msg and self._on_event is not None:
            try:
                self._on_event(msg)
            except Exception:
                pass

    def _fail_pending(self) -> None:
        with self._pending_lock:
            items = list(self._pending.values())
        for ev, _ in items:
            ev.set()

    def _close_handles_only(self) -> None:
        handle = self._pipe_handle
        stop_ev = self._stop_event
        write_ev = self._write_event
        self._pipe_handle = None
        self._stop_event = None
        self._write_event = None
        if handle is not None:
            try:
                win32file.CloseHandle(handle)
            except Exception:
                pass
        if stop_ev is not None:
            try:
                win32file.CloseHandle(stop_ev)
            except Exception:
                pass
        if write_ev is not None:
            try:
                win32file.CloseHandle(write_ev)
            except Exception:
                pass

    def close(self) -> None:
        self._closed = True
        stop_ev = self._stop_event
        handle = self._pipe_handle
        if stop_ev is not None:
            try:
                win32event.SetEvent(stop_ev)
            except Exception:
                pass
        if handle is not None:
            try:
                win32file.CancelIoEx(handle, None)
            except Exception:
                pass
        thread = self._reader_thread
        if thread is not None and thread.is_alive() and threading.current_thread() is not thread:
            thread.join(timeout=1.5)
        self._reader_thread = None
        self._close_handles_only()
        self._fail_pending()
