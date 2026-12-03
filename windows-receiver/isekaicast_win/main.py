from __future__ import annotations

import ctypes
import sys

from PySide6.QtWidgets import QApplication

from . import APP_NAME, APP_VERSION
from .config import ReceiverConfig
from .control_server import WindowsControlServer
from .dlna import DlnaService, DlnaSsdpResponder
from .icon_utils import build_qt_icon
from .mpv_player import WindowsMpvPlayer
from .network import MdnsAdvertiser, select_lan_ip
from .ui import MainWindow


def _set_windows_app_id() -> None:
    try:
        ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID("com.fiepi.isekaicast.windows")
    except Exception:
        pass


def main() -> int:
    _set_windows_app_id()
    app = QApplication(sys.argv)
    app.setApplicationName(APP_NAME)
    app.setApplicationVersion(APP_VERSION)
    app.setQuitOnLastWindowClosed(False)

    icon = build_qt_icon()
    app.setWindowIcon(icon)

    config = ReceiverConfig.load()

    window_holder: list[MainWindow] = []

    def on_state_changed(state) -> None:
        if window_holder:
            window_holder[0].bridge.state_changed.emit(state)

    def on_load_requested() -> None:
        if window_holder:
            window_holder[0].bridge.load_requested.emit()

    player = WindowsMpvPlayer(config=config, on_state_changed=on_state_changed)
    dlna_service = DlnaService(
        device_id=config.device_id,
        device_name_getter=lambda: config.device_name,
        player=player,
        app_version=APP_VERSION,
        on_load_requested=on_load_requested,
    )
    server = WindowsControlServer(
        device_id=config.device_id,
        device_name_getter=lambda: config.device_name,
        player=player,
        app_version=APP_VERSION,
        preferred_port=config.port,
        on_load_requested=on_load_requested,
        dlna_service=dlna_service,
    )
    bound_port = server.start()

    selected_ip, _ = select_lan_ip(config.preferred_ip)
    advertiser = MdnsAdvertiser()
    advertiser.start(
        device_name=config.device_name,
        device_id=config.device_id,
        port=bound_port,
        bind_ip=selected_ip,
    )

    dlna_responder = DlnaSsdpResponder()
    if config.enable_dlna:
        dlna_responder.start(
            device_id=config.device_id,
            bind_ip=selected_ip,
            http_port=bound_port,
            app_version=APP_VERSION,
        )

    def shutdown_all() -> None:
        dlna_responder.stop()
        advertiser.stop()
        server.stop()
        player.destroy()

    def request_quit() -> None:
        shutdown_all()
        app.quit()

    window = MainWindow(
        config=config,
        player=player,
        advertiser=advertiser,
        dlna_responder=dlna_responder,
        bound_port=bound_port,
        app_icon=icon,
        on_quit_requested=request_quit,
    )
    window_holder.append(window)
    app.aboutToQuit.connect(shutdown_all)

    window.show()
    return app.exec()


if __name__ == "__main__":
    raise SystemExit(main())
