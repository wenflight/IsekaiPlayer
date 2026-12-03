from __future__ import annotations

import json
import socket
import threading
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Callable

from .dlna import (
    AV_TRANSPORT_SCPD_XML,
    CONNECTION_MANAGER_SCPD_XML,
    RENDERING_CONTROL_SCPD_XML,
    DlnaService,
)
from .protocol import (
    ISEKAI_CAST_DEFAULT_PORT,
    ISEKAI_CAST_PROTOCOL_VERSION,
    CastCommandRequest,
    CastDeviceInfo,
    CastLoadRequest,
    CastPlaybackState,
)


class _ReusableThreadingHTTPServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True


class WindowsControlServer:
    def __init__(
        self,
        device_id: str,
        device_name_getter: Callable[[], str],
        player: Any,
        app_version: str = "1.0.7",
        preferred_port: int = ISEKAI_CAST_DEFAULT_PORT,
        on_load_requested: Callable[[], None] | None = None,
        dlna_service: DlnaService | None = None,
    ) -> None:
        self._device_id = device_id
        self._device_name_getter = device_name_getter
        self._player = player
        self._app_version = app_version
        self._preferred_port = preferred_port
        self._on_load_requested = on_load_requested
        self._dlna_service = dlna_service
        self._server: ThreadingHTTPServer | None = None
        self._thread: threading.Thread | None = None
        self.bound_port: int = preferred_port

    def start(self) -> int:
        if self._server is not None:
            return self.bound_port

        port = self._pick_port(self._preferred_port)
        self.bound_port = port
        outer = self

        class RequestHandler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, format: str, *args: Any) -> None:
                return

            def _send_json(self, status: int, payload: dict[str, Any]) -> None:
                body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(body)

            def _send_xml(self, status: int, xml_text: str) -> None:
                body = xml_text.encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", 'text/xml; charset="utf-8"')
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(body)

            def _read_raw_body(self) -> bytes:
                try:
                    length = int(self.headers.get("Content-Length", "0"))
                except ValueError:
                    return b""
                return self.rfile.read(max(0, length))

            def _read_json_body(self) -> dict[str, Any] | None:
                raw = self._read_raw_body()
                try:
                    data = json.loads(raw.decode("utf-8"))
                except Exception:
                    return None
                return data if isinstance(data, dict) else None

            def do_GET(self) -> None:
                path = self.path.split("?", 1)[0]
                if path == "/api/info":
                    info = CastDeviceInfo(
                        id=outer._device_id,
                        name=outer._device_name_getter(),
                        port=outer.bound_port,
                        protocolVersion=ISEKAI_CAST_PROTOCOL_VERSION,
                        appVersion=outer._app_version,
                    )
                    self._send_json(200, info.to_dict())
                    return

                if path == "/api/state":
                    state: CastPlaybackState = outer._player.get_state()
                    self._send_json(200, state.to_dict())
                    return

                if outer._dlna_service is not None:
                    if path == "/dlna/description.xml":
                        self._send_xml(200, outer._dlna_service.get_description_xml())
                        return
                    if path == "/dlna/scpd/AVTransport.xml":
                        self._send_xml(200, AV_TRANSPORT_SCPD_XML)
                        return
                    if path == "/dlna/scpd/RenderingControl.xml":
                        self._send_xml(200, RENDERING_CONTROL_SCPD_XML)
                        return
                    if path == "/dlna/scpd/ConnectionManager.xml":
                        self._send_xml(200, CONNECTION_MANAGER_SCPD_XML)
                        return

                self._send_json(404, {"error": "Not found"})

            def do_POST(self) -> None:
                path = self.path.split("?", 1)[0]
                if path == "/api/load":
                    data = self._read_json_body()
                    if data is None:
                        self._send_json(400, {"error": "Invalid JSON body"})
                        return
                    req = CastLoadRequest.from_dict(data)
                    if outer._on_load_requested is not None:
                        try:
                            outer._on_load_requested()
                        except Exception:
                            pass
                    state: CastPlaybackState = outer._player.load(req)
                    self._send_json(200, state.to_dict())
                    return

                if path == "/api/command":
                    data = self._read_json_body()
                    if data is None:
                        self._send_json(400, {"error": "Invalid JSON body"})
                        return
                    cmd = CastCommandRequest.from_dict(data)
                    state = outer._player.execute_command(cmd)
                    self._send_json(200, state.to_dict())
                    return

                if outer._dlna_service is not None and path.startswith("/dlna/control/"):
                    service_name = path.rsplit("/", 1)[-1]
                    body_text = self._read_raw_body().decode("utf-8", errors="replace")
                    status, resp_xml = outer._dlna_service.handle_soap_request(
                        service_name=service_name,
                        soap_action_header=self.headers.get("SOAPACTION"),
                        body_xml=body_text,
                    )
                    self._send_xml(status, resp_xml)
                    return

                self._send_json(404, {"error": "Not found"})

            def do_SUBSCRIBE(self) -> None:
                path = self.path.split("?", 1)[0]
                if outer._dlna_service is None or not path.startswith("/dlna/event/"):
                    self.send_response(404)
                    self.send_header("Content-Length", "0")
                    self.send_header("Connection", "close")
                    self.end_headers()
                    return
                sid = self.headers.get("SID") or f"uuid:{uuid.uuid4()}"
                self.send_response(200)
                self.send_header("SID", sid)
                self.send_header("TIMEOUT", "Second-1800")
                self.send_header("SERVER", f"Windows/10 UPnP/1.1 IsekaiCast/{outer._app_version}")
                self.send_header("Content-Length", "0")
                self.send_header("Connection", "close")
                self.end_headers()

            def do_UNSUBSCRIBE(self) -> None:
                self.send_response(200)
                self.send_header("Content-Length", "0")
                self.send_header("Connection", "close")
                self.end_headers()

        server = _ReusableThreadingHTTPServer(("0.0.0.0", port), RequestHandler)
        self.bound_port = int(server.server_address[1])
        self._server = server
        self._thread = threading.Thread(
            target=server.serve_forever,
            name="IsekaiCastHttpServer",
            daemon=True,
        )
        self._thread.start()
        return self.bound_port

    def stop(self) -> None:
        server = self._server
        self._server = None
        if server is not None:
            try:
                server.shutdown()
            except Exception:
                pass
            try:
                server.server_close()
            except Exception:
                pass
        thread = self._thread
        if thread is not None and thread.is_alive():
            thread.join(timeout=1.5)
        self._thread = None

    @staticmethod
    def _pick_port(preferred: int) -> int:
        if preferred == 0:
            return 0
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
            try:
                s.bind(("0.0.0.0", preferred))
                return preferred
            except OSError:
                return 0
