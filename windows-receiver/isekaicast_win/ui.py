from __future__ import annotations

import threading
from datetime import datetime, timedelta
from typing import Callable

from PySide6.QtCore import QObject, Qt, Signal
from PySide6.QtGui import QAction, QCloseEvent, QGuiApplication, QIcon
from PySide6.QtWidgets import (
    QCheckBox,
    QComboBox,
    QFileDialog,
    QFrame,
    QHBoxLayout,
    QLabel,
    QLineEdit,
    QMainWindow,
    QMenu,
    QMessageBox,
    QPushButton,
    QScrollArea,
    QSlider,
    QStackedWidget,
    QSystemTrayIcon,
    QVBoxLayout,
    QWidget,
)

from . import APP_NAME, APP_VERSION
from .config import ReceiverConfig
from .dlna import DlnaSsdpResponder
from .mpv_player import WindowsMpvPlayer
from .network import LanInterface, MdnsAdvertiser, add_windows_firewall_rules, select_lan_ip
from .protocol import CastCommandRequest, CastPlaybackState

_DARK_QSS = """
QMainWindow, QWidget#RootScroll, QWidget#RootContainer {
    background-color: #0f1117;
    color: #e5e7eb;
    font-family: "Microsoft YaHei UI", "Segoe UI", sans-serif;
    font-size: 13px;
}
QScrollArea {
    border: none;
    background-color: #0f1117;
}
QFrame#Card {
    background-color: #181c26;
    border: 1px solid #2a3142;
    border-radius: 12px;
}
QLabel#HeaderTitle {
    font-size: 18px;
    font-weight: 700;
    color: #ffffff;
}
QLabel#SectionTitle {
    font-size: 14px;
    font-weight: 700;
    color: #f3f4f6;
}
QLabel#MutedText {
    color: #9ca3af;
    font-size: 12px;
}
QLabel#VideoTitle {
    font-size: 16px;
    font-weight: 700;
    color: #ffffff;
}
QLabel#AddressLabel {
    background-color: #10141d;
    border: 1px solid #2a3142;
    border-radius: 8px;
    padding: 6px 10px;
    font-family: "Consolas", "Cascadia Mono", monospace;
    font-size: 13px;
    color: #93c5fd;
}
QLabel#StatusPillIdle {
    background-color: #1f2937;
    color: #9ca3af;
    border: 1px solid #374151;
    border-radius: 10px;
    padding: 4px 10px;
    font-weight: 600;
}
QLabel#StatusPillPlaying {
    background-color: #064e3b;
    color: #6ee7b7;
    border: 1px solid #059669;
    border-radius: 10px;
    padding: 4px 10px;
    font-weight: 600;
}
QLabel#StatusPillPaused {
    background-color: #3b2f13;
    color: #fcd34d;
    border: 1px solid #d97706;
    border-radius: 10px;
    padding: 4px 10px;
    font-weight: 600;
}
QLabel#StatusPillBuffering {
    background-color: #1e293b;
    color: #7dd3fc;
    border: 1px solid #0284c7;
    border-radius: 10px;
    padding: 4px 10px;
    font-weight: 600;
}
QLabel#BadgeOk {
    color: #6ee7b7;
    font-weight: 600;
}
QLabel#BadgeWarn {
    color: #fca5a5;
    font-weight: 600;
}
QLineEdit, QComboBox {
    background-color: #11151f;
    border: 1px solid #2e374b;
    border-radius: 8px;
    padding: 6px 10px;
    color: #f3f4f6;
    min-height: 22px;
}
QLineEdit:focus, QComboBox:focus {
    border: 1px solid #6366f1;
}
QComboBox::drop-down {
    border: none;
    width: 24px;
}
QComboBox QAbstractItemView {
    background-color: #181c26;
    border: 1px solid #2e374b;
    color: #f3f4f6;
    selection-background-color: #6366f1;
}
QPushButton {
    background-color: #232938;
    border: 1px solid #323a4f;
    border-radius: 8px;
    padding: 7px 13px;
    color: #e5e7eb;
    font-weight: 600;
}
QPushButton:hover {
    background-color: #2c3448;
    border-color: #4b5563;
}
QPushButton:pressed {
    background-color: #1d2230;
}
QPushButton#PrimaryBtn {
    background-color: #6366f1;
    border: 1px solid #818cf8;
    color: #ffffff;
}
QPushButton#PrimaryBtn:hover {
    background-color: #4f46e5;
}
QPushButton#DangerBtn {
    background-color: #7f1d1d;
    border: 1px solid #b91c1c;
    color: #fee2e2;
}
QPushButton#DangerBtn:hover {
    background-color: #991b1b;
}
QSlider::groove:horizontal {
    height: 6px;
    background: #2a3142;
    border-radius: 3px;
}
QSlider::sub-page:horizontal {
    background: #6366f1;
    border-radius: 3px;
}
QSlider::handle:horizontal {
    background: #ffffff;
    border: 2px solid #6366f1;
    width: 14px;
    height: 14px;
    margin: -5px 0;
    border-radius: 8px;
}
QCheckBox {
    spacing: 8px;
    color: #e5e7eb;
}
"""

_SPEED_OPTIONS = [0.5, 0.75, 1.0, 1.25, 1.5, 2.0]
_SCALE_OPTIONS = [("fit", "适应屏幕"), ("fill", "填充裁切"), ("original", "原始比例")]
_DECODER_OPTIONS = [
    ("auto", "自动 (auto-safe)"),
    ("copy", "硬解拷贝 (d3d11va-copy)"),
    ("sw", "软解 (CPU)"),
    ("vulkan", "Vulkan (gpu-next)"),
]


def _format_ms(ms: int) -> str:
    sec = max(0, int(ms)) // 1000
    h = sec // 3600
    m = (sec % 3600) // 60
    s = sec % 60
    if h > 0:
        return f"{h}:{m:02d}:{s:02d}"
    return f"{m:02d}:{s:02d}"


class StateBridge(QObject):
    state_changed = Signal(object)
    load_requested = Signal()


class MainWindow(QMainWindow):
    def __init__(
        self,
        config: ReceiverConfig,
        player: WindowsMpvPlayer,
        advertiser: MdnsAdvertiser,
        dlna_responder: DlnaSsdpResponder,
        bound_port: int,
        app_icon: QIcon,
        on_quit_requested: Callable[[], None],
    ) -> None:
        super().__init__()
        self._config = config
        self._player = player
        self._advertiser = advertiser
        self._dlna_responder = dlna_responder
        self._bound_port = bound_port
        self._app_icon = app_icon
        self._on_quit_requested = on_quit_requested

        self._updating_ui = False
        self._dragging_seek = False
        self._dragging_volume = False
        self._force_quit = False
        self._latest_state = player.get_state()
        self._interfaces: list[LanInterface] = []

        self.bridge = StateBridge()
        self.bridge.state_changed.connect(self._on_state_updated)
        self.bridge.load_requested.connect(self._on_load_requested_ui)

        self.setWindowTitle(f"{APP_NAME} v{APP_VERSION}")
        self.setWindowIcon(app_icon)
        self.resize(780, 680)
        self.setMinimumSize(680, 560)
        self.setStyleSheet(_DARK_QSS)

        self._build_ui()
        self._setup_tray()
        self._refresh_network_list(re_advertise=False)
        self._refresh_mpv_badge()
        self._render_state(self._latest_state)

    def _build_ui(self) -> None:
        scroll = QScrollArea()
        scroll.setObjectName("RootScroll")
        scroll.setWidgetResizable(True)

        container = QWidget()
        container.setObjectName("RootContainer")
        root = QVBoxLayout(container)
        root.setContentsMargins(18, 18, 18, 18)
        root.setSpacing(14)

        # 1. Top Status Card
        banner = QFrame()
        banner.setObjectName("Card")
        banner_layout = QVBoxLayout(banner)
        banner_layout.setContentsMargins(16, 14, 16, 14)
        banner_layout.setSpacing(10)

        row_top = QHBoxLayout()
        self.lbl_device_title = QLabel(self._config.device_name)
        self.lbl_device_title.setObjectName("HeaderTitle")
        self.lbl_status_pill = QLabel("待机中")
        self.lbl_status_pill.setObjectName("StatusPillIdle")
        row_top.addWidget(self.lbl_device_title, 1)
        row_top.addWidget(self.lbl_status_pill)
        banner_layout.addLayout(row_top)

        row_addr = QHBoxLayout()
        self.lbl_address = QLabel("正在检测局域网地址...")
        self.lbl_address.setObjectName("AddressLabel")
        self.btn_copy_addr = QPushButton("复制地址")
        self.btn_copy_addr.clicked.connect(self._copy_address)
        self.lbl_mdns_status = QLabel("mDNS: 检测中")
        self.lbl_mdns_status.setObjectName("MutedText")
        row_addr.addWidget(self.lbl_address, 1)
        row_addr.addWidget(self.btn_copy_addr)
        row_addr.addWidget(self.lbl_mdns_status)
        banner_layout.addLayout(row_addr)

        root.addWidget(banner)

        # 2. Playback / Standby Card
        play_card = QFrame()
        play_card.setObjectName("Card")
        play_card_layout = QVBoxLayout(play_card)
        play_card_layout.setContentsMargins(16, 14, 16, 14)
        play_card_layout.setSpacing(10)

        self.playback_stack = QStackedWidget()

        # Standby page
        standby_page = QWidget()
        standby_layout = QVBoxLayout(standby_page)
        standby_layout.setContentsMargins(4, 12, 4, 12)
        standby_layout.setSpacing(8)
        lbl_standby_title = QLabel("等待手机端发起投屏")
        lbl_standby_title.setObjectName("SectionTitle")
        lbl_standby_hint = QLabel(
            "1. 确保手机与电脑处于同一局域网。\n"
            "2. 在 IsekaiPlayer 手机端点击投屏图标，可自动发现或手动输入上方 IP:端口，完整支持 ASS/PGS 与外挂字幕。\n"
            "3. 也支持 B站、爱奇艺、腾讯视频、Infuse、VLC 等通过 DLNA / UPnP 直接搜到本电脑并推送视频。"
        )
        lbl_standby_hint.setObjectName("MutedText")
        lbl_standby_hint.setWordWrap(True)
        standby_layout.addWidget(lbl_standby_title)
        standby_layout.addWidget(lbl_standby_hint)

        # Active playback page
        active_page = QWidget()
        active_layout = QVBoxLayout(active_page)
        active_layout.setContentsMargins(0, 0, 0, 0)
        active_layout.setSpacing(10)

        self.lbl_video_title = QLabel("")
        self.lbl_video_title.setObjectName("VideoTitle")
        self.lbl_video_title.setWordWrap(True)
        self.lbl_playback_meta = QLabel("")
        self.lbl_playback_meta.setObjectName("MutedText")
        self.lbl_playback_meta.setWordWrap(True)
        active_layout.addWidget(self.lbl_video_title)
        active_layout.addWidget(self.lbl_playback_meta)

        self.seek_slider = QSlider(Qt.Orientation.Horizontal)
        self.seek_slider.setRange(0, 1000)
        self.seek_slider.sliderPressed.connect(self._on_seek_pressed)
        self.seek_slider.sliderMoved.connect(self._on_seek_moved)
        self.seek_slider.sliderReleased.connect(self._on_seek_released)
        active_layout.addWidget(self.seek_slider)

        row_time = QHBoxLayout()
        self.lbl_time_cur = QLabel("00:00")
        self.lbl_time_cur.setObjectName("MutedText")
        self.lbl_time_end = QLabel("")
        self.lbl_time_end.setObjectName("MutedText")
        self.lbl_time_end.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.lbl_time_total = QLabel("00:00")
        self.lbl_time_total.setObjectName("MutedText")
        self.lbl_time_total.setAlignment(Qt.AlignmentFlag.AlignRight)
        row_time.addWidget(self.lbl_time_cur)
        row_time.addWidget(self.lbl_time_end, 1)
        row_time.addWidget(self.lbl_time_total)
        active_layout.addLayout(row_time)

        row_transport = QHBoxLayout()
        row_transport.setSpacing(8)
        self.btn_rewind = QPushButton("快退 10s")
        self.btn_play_pause = QPushButton("播放 / 暂停")
        self.btn_play_pause.setObjectName("PrimaryBtn")
        self.btn_forward = QPushButton("快进 10s")
        self.btn_fullscreen = QPushButton("全屏")
        self.btn_focus_video = QPushButton("聚焦视频")
        self.btn_stop = QPushButton("停止投屏")
        self.btn_stop.setObjectName("DangerBtn")

        self.btn_rewind.clicked.connect(
            lambda: self._run_cmd(CastCommandRequest(action="seek_by", offsetMs=-10_000))
        )
        self.btn_play_pause.clicked.connect(
            lambda: self._run_cmd(CastCommandRequest(action="toggle_play"))
        )
        self.btn_forward.clicked.connect(
            lambda: self._run_cmd(CastCommandRequest(action="seek_by", offsetMs=10_000))
        )
        self.btn_fullscreen.clicked.connect(lambda: self._run_async(self._player.toggle_fullscreen))
        self.btn_focus_video.clicked.connect(lambda: self._player.focus_mpv_window())
        self.btn_stop.clicked.connect(lambda: self._run_async(self._player.stop))

        for btn in (
            self.btn_rewind,
            self.btn_play_pause,
            self.btn_forward,
            self.btn_fullscreen,
            self.btn_focus_video,
            self.btn_stop,
        ):
            row_transport.addWidget(btn)
        active_layout.addLayout(row_transport)

        row_av = QHBoxLayout()
        row_av.setSpacing(10)
        lbl_vol = QLabel("音量")
        self.slider_volume = QSlider(Qt.Orientation.Horizontal)
        self.slider_volume.setRange(0, 100)
        self.slider_volume.setValue(self._config.volume)
        self.slider_volume.sliderPressed.connect(self._on_volume_pressed)
        self.slider_volume.sliderMoved.connect(self._on_volume_moved)
        self.slider_volume.sliderReleased.connect(self._on_volume_released)
        self.lbl_volume_val = QLabel(f"{self._config.volume}%")
        self.lbl_volume_val.setFixedWidth(40)

        lbl_speed = QLabel("倍速")
        self.combo_speed = QComboBox()
        for sp in _SPEED_OPTIONS:
            self.combo_speed.addItem(f"{sp}x", sp)
        self.combo_speed.currentIndexChanged.connect(self._on_speed_changed)

        lbl_scale = QLabel("画面")
        self.combo_scale = QComboBox()
        for key, text in _SCALE_OPTIONS:
            self.combo_scale.addItem(text, key)
        self.combo_scale.currentIndexChanged.connect(self._on_scale_changed)

        row_av.addWidget(lbl_vol)
        row_av.addWidget(self.slider_volume, 1)
        row_av.addWidget(self.lbl_volume_val)
        row_av.addWidget(lbl_speed)
        row_av.addWidget(self.combo_speed)
        row_av.addWidget(lbl_scale)
        row_av.addWidget(self.combo_scale)
        active_layout.addLayout(row_av)

        row_sub = QHBoxLayout()
        row_sub.setSpacing(8)
        lbl_sub = QLabel("字幕")
        self.combo_sub = QComboBox()
        self.combo_sub.currentIndexChanged.connect(self._on_sub_track_changed)
        self.btn_add_sub = QPushButton("+ 本地字幕")
        self.btn_add_sub.clicked.connect(self._pick_local_subtitle)
        self.btn_sub_minus = QPushButton("-0.5s")
        self.btn_sub_reset = QPushButton("0.0s")
        self.btn_sub_plus = QPushButton("+0.5s")
        self.btn_sub_minus.clicked.connect(lambda: self._shift_sub_delay(-500))
        self.btn_sub_reset.clicked.connect(
            lambda: self._run_cmd(CastCommandRequest(action="set_sub_delay", delayMs=0))
        )
        self.btn_sub_plus.clicked.connect(lambda: self._shift_sub_delay(500))

        row_sub.addWidget(lbl_sub)
        row_sub.addWidget(self.combo_sub, 1)
        row_sub.addWidget(self.btn_add_sub)
        row_sub.addWidget(self.btn_sub_minus)
        row_sub.addWidget(self.btn_sub_reset)
        row_sub.addWidget(self.btn_sub_plus)
        active_layout.addLayout(row_sub)

        row_audio = QHBoxLayout()
        row_audio.setSpacing(8)
        lbl_audio = QLabel("音轨")
        self.combo_audio = QComboBox()
        self.combo_audio.currentIndexChanged.connect(self._on_audio_track_changed)
        row_audio.addWidget(lbl_audio)
        row_audio.addWidget(self.combo_audio, 1)
        active_layout.addLayout(row_audio)

        self.playback_stack.addWidget(standby_page)
        self.playback_stack.addWidget(active_page)
        play_card_layout.addWidget(self.playback_stack)
        root.addWidget(play_card)

        # 3. Settings Card
        settings_card = QFrame()
        settings_card.setObjectName("Card")
        settings_layout = QVBoxLayout(settings_card)
        settings_layout.setContentsMargins(16, 14, 16, 14)
        settings_layout.setSpacing(10)

        lbl_settings = QLabel("接收端设置")
        lbl_settings.setObjectName("SectionTitle")
        settings_layout.addWidget(lbl_settings)

        row_name = QHBoxLayout()
        row_name.addWidget(QLabel("设备名称"))
        self.edit_device_name = QLineEdit(self._config.device_name)
        self.btn_apply_name = QPushButton("应用")
        self.btn_apply_name.clicked.connect(self._apply_device_name)
        row_name.addWidget(self.edit_device_name, 1)
        row_name.addWidget(self.btn_apply_name)
        settings_layout.addLayout(row_name)

        row_nic = QHBoxLayout()
        row_nic.addWidget(QLabel("广播网卡"))
        self.combo_nic = QComboBox()
        self.combo_nic.currentIndexChanged.connect(self._on_nic_changed)
        self.btn_refresh_nic = QPushButton("刷新网卡")
        self.btn_refresh_nic.clicked.connect(lambda: self._refresh_network_list(re_advertise=True))
        row_nic.addWidget(self.combo_nic, 1)
        row_nic.addWidget(self.btn_refresh_nic)
        settings_layout.addLayout(row_nic)

        row_dec = QHBoxLayout()
        row_dec.addWidget(QLabel("解码模式"))
        self.combo_decoder = QComboBox()
        for key, label in _DECODER_OPTIONS:
            self.combo_decoder.addItem(label, key)
        dec_idx = next((i for i, (k, _) in enumerate(_DECODER_OPTIONS) if k == self._config.decoder_mode), 0)
        self.combo_decoder.setCurrentIndex(dec_idx)
        self.combo_decoder.currentIndexChanged.connect(self._on_decoder_changed)
        row_dec.addWidget(self.combo_decoder, 1)
        settings_layout.addLayout(row_dec)

        row_mpv = QHBoxLayout()
        row_mpv.addWidget(QLabel("mpv 路径"))
        self.edit_mpv_path = QLineEdit(self._config.mpv_path)
        self.edit_mpv_path.setPlaceholderText("留空则自动探测系统已安装的 mpv.exe")
        self.btn_browse_mpv = QPushButton("浏览...")
        self.btn_browse_mpv.clicked.connect(self._browse_mpv)
        self.lbl_mpv_badge = QLabel("")
        row_mpv.addWidget(self.edit_mpv_path, 1)
        row_mpv.addWidget(self.btn_browse_mpv)
        row_mpv.addWidget(self.lbl_mpv_badge)
        settings_layout.addLayout(row_mpv)

        row_bottom = QHBoxLayout()
        self.chk_fullscreen = QCheckBox("投屏时自动全屏")
        self.chk_fullscreen.setChecked(self._config.start_fullscreen)
        self.chk_fullscreen.toggled.connect(self._on_fullscreen_toggled)

        self.chk_tray = QCheckBox("关闭窗口最小化到托盘")
        self.chk_tray.setChecked(self._config.minimize_to_tray)
        self.chk_tray.toggled.connect(self._on_tray_toggled)

        self.btn_firewall = QPushButton(f"放行防火墙 ({self._bound_port} / mDNS / DLNA)")
        self.btn_firewall.clicked.connect(self._configure_firewall)

        row_bottom.addWidget(self.chk_fullscreen)
        row_bottom.addWidget(self.chk_tray)
        row_bottom.addStretch(1)
        row_bottom.addWidget(self.btn_firewall)
        settings_layout.addLayout(row_bottom)

        row_dlna = QHBoxLayout()
        self.chk_dlna = QCheckBox("启用 DLNA / UPnP 接收（兼容 B站、爱奇艺等常见视频 App）")
        self.chk_dlna.setChecked(self._config.enable_dlna)
        self.chk_dlna.toggled.connect(self._on_dlna_toggled)
        row_dlna.addWidget(self.chk_dlna)
        row_dlna.addStretch(1)
        settings_layout.addLayout(row_dlna)

        root.addWidget(settings_card)
        root.addStretch(1)

        scroll.setWidget(container)
        self.setCentralWidget(scroll)

    def _setup_tray(self) -> None:
        self._tray = QSystemTrayIcon(self._app_icon, self)
        self._tray.setToolTip(self._config.device_name)
        menu = QMenu(self)

        act_show = QAction("显示主窗口", self)
        act_show.triggered.connect(self.show_and_activate)
        act_toggle = QAction("播放 / 暂停", self)
        act_toggle.triggered.connect(lambda: self._run_cmd(CastCommandRequest(action="toggle_play")))
        act_focus = QAction("聚焦视频窗口", self)
        act_focus.triggered.connect(lambda: self._player.focus_mpv_window())
        act_stop = QAction("停止投屏", self)
        act_stop.triggered.connect(lambda: self._run_async(self._player.stop))
        act_quit = QAction("退出", self)
        act_quit.triggered.connect(self.request_quit)

        menu.addAction(act_show)
        menu.addSeparator()
        menu.addAction(act_toggle)
        menu.addAction(act_focus)
        menu.addAction(act_stop)
        menu.addSeparator()
        menu.addAction(act_quit)

        self._tray.setContextMenu(menu)
        self._tray.activated.connect(self._on_tray_activated)
        self._tray.show()

    def _on_tray_activated(self, reason: QSystemTrayIcon.ActivationReason) -> None:
        if reason in (QSystemTrayIcon.ActivationReason.Trigger, QSystemTrayIcon.ActivationReason.DoubleClick):
            if self.isVisible() and not self.isMinimized():
                self.hide()
            else:
                self.show_and_activate()

    def show_and_activate(self) -> None:
        self.showNormal()
        self.raise_()
        self.activateWindow()

    def request_quit(self) -> None:
        self._force_quit = True
        self._tray.hide()
        self._on_quit_requested()

    def closeEvent(self, event: QCloseEvent) -> None:
        if not self._force_quit and self._config.minimize_to_tray and self._tray.isVisible():
            event.ignore()
            self.hide()
            return
        event.accept()

    def _run_async(self, fn: Callable[[], object]) -> None:
        threading.Thread(target=fn, daemon=True).start()

    def _run_cmd(self, cmd: CastCommandRequest) -> None:
        self._run_async(lambda: self._player.execute_command(cmd))

    def _on_load_requested_ui(self) -> None:
        self._tray.setToolTip(f"{self._config.device_name} — 正在接收投屏")

    def _on_state_updated(self, state_obj: object) -> None:
        if isinstance(state_obj, CastPlaybackState):
            self._latest_state = state_obj
            self._render_state(state_obj)

    def _render_state(self, state: CastPlaybackState) -> None:
        self._updating_ui = True
        try:
            dec_idx = next((i for i, (k, _) in enumerate(_DECODER_OPTIONS) if k == state.decoderMode), 0)
            self.combo_decoder.setCurrentIndex(dec_idx)

            if state.state == "idle":
                self.lbl_status_pill.setText("待机中")
                self.lbl_status_pill.setObjectName("StatusPillIdle")
                self.lbl_status_pill.style().unpolish(self.lbl_status_pill)
                self.lbl_status_pill.style().polish(self.lbl_status_pill)
                self.playback_stack.setCurrentIndex(0)
                self._tray.setToolTip(f"{self._config.device_name} — 待机中")
                return

            self.playback_stack.setCurrentIndex(1)
            if state.isBuffering:
                pill_text, pill_name = "缓冲中", "StatusPillBuffering"
            elif state.isPlaying:
                pill_text, pill_name = "播放中", "StatusPillPlaying"
            else:
                pill_text, pill_name = "已暂停", "StatusPillPaused"
            self.lbl_status_pill.setText(pill_text)
            self.lbl_status_pill.setObjectName(pill_name)
            self.lbl_status_pill.style().unpolish(self.lbl_status_pill)
            self.lbl_status_pill.style().polish(self.lbl_status_pill)

            self.lbl_video_title.setText(state.title or "正在播放")
            dec_label = dict(_DECODER_OPTIONS).get(state.decoderMode, state.decoderMode)
            hw_text = state.hwdecCurrent or "-"
            if state.errorMessage:
                self.lbl_playback_meta.setText(f"{state.errorMessage}  •  模式: {dec_label}  •  hwdec: {hw_text}")
                self.lbl_playback_meta.setStyleSheet("color: #fca5a5;")
            else:
                self.lbl_playback_meta.setText(f"{pill_text}  •  模式: {dec_label}  •  hwdec: {hw_text}")
                self.lbl_playback_meta.setStyleSheet("")

            self.btn_play_pause.setText("暂停" if state.isPlaying else "播放")

            if not self._dragging_seek:
                self.lbl_time_cur.setText(_format_ms(state.positionMs))
                self.lbl_time_total.setText(_format_ms(state.durationMs))
                if state.durationMs > 0:
                    prog = int((state.positionMs * 1000) / state.durationMs)
                    self.seek_slider.setValue(max(0, min(1000, prog)))
                    rem_ms = max(0, state.durationMs - state.positionMs)
                    sp = state.playbackSpeed if state.playbackSpeed > 0 else 1.0
                    end_dt = datetime.now() + timedelta(milliseconds=rem_ms / sp)
                    self.lbl_time_end.setText(f"结束于 {end_dt.strftime('%H:%M')}")
                else:
                    self.seek_slider.setValue(0)
                    self.lbl_time_end.setText("")

            if not self._dragging_volume:
                self.slider_volume.setValue(max(0, min(100, state.volume)))
                self.lbl_volume_val.setText(f"{state.volume}%")

            sp_idx = min(range(len(_SPEED_OPTIONS)), key=lambda i: abs(_SPEED_OPTIONS[i] - state.playbackSpeed))
            self.combo_speed.setCurrentIndex(sp_idx)

            sc_idx = next((i for i, (k, _) in enumerate(_SCALE_OPTIONS) if k == state.videoScaleMode), 0)
            self.combo_scale.setCurrentIndex(sc_idx)

            delay_sec = state.subtitleDelayMs / 1000.0
            self.btn_sub_reset.setText(f"{delay_sec:+.1f}s" if state.subtitleDelayMs != 0 else "0.0s")

            # Subtitle track combo
            self.combo_sub.clear()
            self.combo_sub.addItem("关闭字幕", -1)
            selected_sub_idx = 0
            for idx, track in enumerate(state.subtitleTracks, start=1):
                tag = " [外挂]" if track.external else ""
                lang = f" ({track.language})" if track.language else ""
                label = f"{track.title or f'字幕 {track.id}'}{lang}{tag}"
                self.combo_sub.addItem(label, track.id)
                if track.selected:
                    selected_sub_idx = idx
            self.combo_sub.setCurrentIndex(selected_sub_idx)

            # Audio track combo
            self.combo_audio.clear()
            if not state.audioTracks:
                self.combo_audio.addItem("默认音轨", -2)
            else:
                selected_audio_idx = 0
                for idx, track in enumerate(state.audioTracks):
                    lang = f" ({track.language})" if track.language else ""
                    label = f"{track.title or f'音轨 {track.id}'}{lang}"
                    self.combo_audio.addItem(label, track.id)
                    if track.selected:
                        selected_audio_idx = idx
                self.combo_audio.setCurrentIndex(selected_audio_idx)

            self._tray.setToolTip(f"{self._config.device_name} — {state.title or pill_text}")
        finally:
            self._updating_ui = False

    def _on_seek_pressed(self) -> None:
        self._dragging_seek = True

    def _on_seek_moved(self, val: int) -> None:
        dur = self._latest_state.durationMs
        if dur > 0:
            self.lbl_time_cur.setText(_format_ms((dur * val) // 1000))

    def _on_seek_released(self) -> None:
        self._dragging_seek = False
        dur = self._latest_state.durationMs
        if dur > 0:
            target = (dur * self.seek_slider.value()) // 1000
            self._run_cmd(CastCommandRequest(action="seek", positionMs=target))

    def _on_volume_pressed(self) -> None:
        self._dragging_volume = True

    def _on_volume_moved(self, val: int) -> None:
        self.lbl_volume_val.setText(f"{val}%")

    def _on_volume_released(self) -> None:
        self._dragging_volume = False
        vol = self.slider_volume.value()
        self.lbl_volume_val.setText(f"{vol}%")
        self._run_cmd(CastCommandRequest(action="set_volume", volume=vol))

    def _on_speed_changed(self, _index: int) -> None:
        if self._updating_ui:
            return
        sp = self.combo_speed.currentData()
        if isinstance(sp, (int, float)):
            self._run_cmd(CastCommandRequest(action="set_speed", speed=float(sp)))

    def _on_scale_changed(self, _index: int) -> None:
        if self._updating_ui:
            return
        mode = self.combo_scale.currentData()
        if isinstance(mode, str):
            self._run_cmd(CastCommandRequest(action="set_scale_mode", scaleMode=mode))

    def _on_sub_track_changed(self, _index: int) -> None:
        if self._updating_ui:
            return
        tid = self.combo_sub.currentData()
        if isinstance(tid, int):
            self._run_cmd(CastCommandRequest(action="select_track", trackType="sub", trackId=tid))

    def _on_audio_track_changed(self, _index: int) -> None:
        if self._updating_ui:
            return
        tid = self.combo_audio.currentData()
        if isinstance(tid, int) and tid != -2:
            self._run_cmd(CastCommandRequest(action="select_track", trackType="audio", trackId=tid))

    def _shift_sub_delay(self, delta_ms: int) -> None:
        next_delay = self._latest_state.subtitleDelayMs + delta_ms
        self._run_cmd(CastCommandRequest(action="set_sub_delay", delayMs=next_delay))

    def _pick_local_subtitle(self) -> None:
        file_path, _ = QFileDialog.getOpenFileName(
            self,
            "选择外挂字幕文件",
            "",
            "字幕文件 (*.ass *.ssa *.srt *.vtt *.sub);;所有文件 (*.*)",
        )
        if file_path:
            self._run_async(lambda: self._player.add_local_subtitle(file_path))

    def _apply_device_name(self) -> None:
        name = self.edit_device_name.text().strip()
        if not name:
            return
        self._config.device_name = name
        self._config.save()
        self.lbl_device_title.setText(name)
        self._re_advertise_services()

    def _refresh_network_list(self, re_advertise: bool = True) -> None:
        selected_ip, interfaces = select_lan_ip(self._config.preferred_ip)
        self._interfaces = interfaces

        self._updating_ui = True
        try:
            self.combo_nic.clear()
            active_idx = 0
            for idx, iface in enumerate(interfaces):
                self.combo_nic.addItem(f"{iface.name} — {iface.ip}", iface.ip)
                if iface.ip == selected_ip:
                    active_idx = idx
            if not interfaces:
                self.combo_nic.addItem("未检测到可用局域网网卡", "")
            self.combo_nic.setCurrentIndex(active_idx)
        finally:
            self._updating_ui = False

        if re_advertise:
            self._config.preferred_ip = selected_ip or ""
            self._config.save()
            self._re_advertise_services()
        else:
            self._update_address_banner(selected_ip)

    def _on_nic_changed(self, _index: int) -> None:
        if self._updating_ui:
            return
        ip = self.combo_nic.currentData()
        if isinstance(ip, str):
            self._config.preferred_ip = ip
            self._config.save()
            self._re_advertise_services()

    def _re_advertise_services(self) -> None:
        ip = self._config.preferred_ip or None
        ip, _ = select_lan_ip(ip or "")
        self._advertiser.start(
            device_name=self._config.device_name,
            device_id=self._config.device_id,
            port=self._bound_port,
            bind_ip=ip,
        )
        if self._config.enable_dlna:
            self._dlna_responder.start(
                device_id=self._config.device_id,
                bind_ip=ip,
                http_port=self._bound_port,
                app_version=APP_VERSION,
            )
        else:
            self._dlna_responder.stop()
        self._update_address_banner(ip)

    def _update_address_banner(self, ip: str | None) -> None:
        if ip:
            self.lbl_address.setText(f"{ip}:{self._bound_port}")
        else:
            self.lbl_address.setText(f"0.0.0.0:{self._bound_port} (未检测到局域网 IP)")
        if self._advertiser.is_running:
            mdns_part = "mDNS: 正常"
        elif self._advertiser.last_error:
            mdns_part = f"mDNS: 异常({self._advertiser.last_error})"
        else:
            mdns_part = "mDNS: 未启动"

        if not self._config.enable_dlna:
            dlna_part = "DLNA: 已关闭"
        elif self._dlna_responder.is_running:
            dlna_part = "DLNA: 正常"
        elif self._dlna_responder.last_error:
            dlna_part = f"DLNA: 异常({self._dlna_responder.last_error})"
        else:
            dlna_part = "DLNA: 未启动"

        self.lbl_mdns_status.setText(f"{mdns_part}  |  {dlna_part}")

    def _copy_address(self) -> None:
        cb = QGuiApplication.clipboard()
        if cb is not None:
            cb.setText(self.lbl_address.text())
        self.btn_copy_addr.setText("已复制")

    def _on_decoder_changed(self, _index: int) -> None:
        if self._updating_ui:
            return
        mode = self.combo_decoder.currentData()
        if isinstance(mode, str):
            self._run_async(lambda: self._player.set_decoder_mode(mode))

    def _browse_mpv(self) -> None:
        path, _ = QFileDialog.getOpenFileName(
            self,
            "选择 mpv.exe",
            self._config.mpv_path or "",
            "mpv 可执行文件 (mpv.exe);;可执行文件 (*.exe)",
        )
        if path:
            self._config.mpv_path = path
            self._config.save()
            self.edit_mpv_path.setText(path)
            self._refresh_mpv_badge()

    def _refresh_mpv_badge(self) -> None:
        resolved = self._player.get_mpv_executable()
        if resolved:
            self.lbl_mpv_badge.setText("已就绪")
            self.lbl_mpv_badge.setObjectName("BadgeOk")
            self.edit_mpv_path.setToolTip(resolved)
        else:
            self.lbl_mpv_badge.setText("未找到 mpv.exe")
            self.lbl_mpv_badge.setObjectName("BadgeWarn")
            self.edit_mpv_path.setToolTip("请安装 mpv 或点击浏览指定 mpv.exe 路径")
        self.lbl_mpv_badge.style().unpolish(self.lbl_mpv_badge)
        self.lbl_mpv_badge.style().polish(self.lbl_mpv_badge)

    def _on_fullscreen_toggled(self, checked: bool) -> None:
        self._config.start_fullscreen = checked
        self._config.save()

    def _on_tray_toggled(self, checked: bool) -> None:
        self._config.minimize_to_tray = checked
        self._config.save()

    def _on_dlna_toggled(self, checked: bool) -> None:
        self._config.enable_dlna = checked
        self._config.save()
        self._re_advertise_services()

    def _configure_firewall(self) -> None:
        ok, msg = add_windows_firewall_rules(self._bound_port)
        if ok:
            QMessageBox.information(self, APP_NAME, msg)
        else:
            QMessageBox.warning(self, APP_NAME, msg)
