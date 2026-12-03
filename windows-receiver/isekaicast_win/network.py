from __future__ import annotations

import ctypes
import ipaddress
import socket
from dataclasses import dataclass

import psutil
from zeroconf import InterfaceChoice, ServiceInfo, Zeroconf

from .protocol import ISEKAI_CAST_PROTOCOL_VERSION, ISEKAI_CAST_SERVICE_TYPE

_TUN_TOKENS = ("mihomo", "clash", "sing-box", "meta", "v2ray", "tun")
_VIRTUAL_TOKENS = (
    "et_",
    "easytier",
    "tailscale",
    "zerotier",
    "wireguard",
    "vethernet",
    "wsl",
    "hyper-v",
    "vmware",
    "virtualbox",
    "radmin",
    "hamachi",
    "bluetooth",
    "tap",
    "loopback",
    "npcap",
)
_ETHERNET_TOKENS = ("以太网", "ethernet", "本地连接", "eth", "en")
_WIFI_TOKENS = ("wlan", "wi-fi", "wifi", "无线")


@dataclass(frozen=True)
class LanInterface:
    name: str
    ip: str
    score: int


def score_interface(name: str, ip: str) -> int:
    lower = name.lower()
    if ip.startswith("198.18.") or ip.startswith("198.19.") or any(tok in lower for tok in _TUN_TOKENS):
        return 20
    if any(tok in lower for tok in _VIRTUAL_TOKENS):
        return 10
    if any(tok in lower for tok in _ETHERNET_TOKENS):
        return 0
    if any(tok in lower for tok in _WIFI_TOKENS):
        return 1
    try:
        addr = ipaddress.IPv4Address(ip)
        if addr.is_private:
            return 2
    except ipaddress.AddressValueError:
        pass
    return 5


def _is_usable_ipv4(ip: str) -> bool:
    if not ip or ip.startswith("127.") or ip.startswith("169.254.") or ip == "0.0.0.0":
        return False
    try:
        addr = ipaddress.IPv4Address(ip)
        return not addr.is_loopback and not addr.is_link_local and not addr.is_unspecified
    except ipaddress.AddressValueError:
        return False


def list_lan_interfaces() -> list[LanInterface]:
    addrs = psutil.net_if_addrs()
    stats = psutil.net_if_stats()
    results: list[LanInterface] = []
    seen: set[tuple[str, str]] = set()

    for if_name, addr_list in addrs.items():
        if_stat = stats.get(if_name)
        if if_stat is not None and not if_stat.isup:
            continue
        for addr in addr_list:
            if addr.family != socket.AF_INET:
                continue
            ip = (addr.address or "").strip()
            if not _is_usable_ipv4(ip):
                continue
            key = (if_name, ip)
            if key in seen:
                continue
            seen.add(key)
            results.append(LanInterface(name=if_name, ip=ip, score=score_interface(if_name, ip)))

    results.sort(key=lambda item: (item.score, item.name.lower(), item.ip))
    return results


def select_lan_ip(preferred_ip: str = "") -> tuple[str | None, list[LanInterface]]:
    interfaces = list_lan_interfaces()
    if preferred_ip:
        for iface in interfaces:
            if iface.ip == preferred_ip:
                return iface.ip, interfaces
    if interfaces:
        return interfaces[0].ip, interfaces
    return None, interfaces


def sanitize_service_instance_name(device_name: str) -> str:
    cleaned = device_name.replace(".", "-").strip()
    if not cleaned:
        cleaned = "IsekaiCast Windows"
    # Keep DNS-SD instance label safely within UTF-8 63-byte limit
    encoded = cleaned.encode("utf-8")
    if len(encoded) > 60:
        while len(cleaned.encode("utf-8")) > 60 and len(cleaned) > 1:
            cleaned = cleaned[:-1]
    return cleaned


class MdnsAdvertiser:
    def __init__(self) -> None:
        self._zeroconf: Zeroconf | None = None
        self._service_info: ServiceInfo | None = None
        self.is_running: bool = False
        self.last_error: str | None = None
        self.bound_ip: str | None = None

    def start(self, device_name: str, device_id: str, port: int, bind_ip: str | None = None) -> bool:
        self.stop()
        instance_name = sanitize_service_instance_name(device_name)
        service_full_name = f"{instance_name}.{ISEKAI_CAST_SERVICE_TYPE}"

        addresses: list[bytes] = []
        target_ip = bind_ip
        if not target_ip:
            target_ip, _ = select_lan_ip()
        if target_ip:
            try:
                addresses.append(socket.inet_aton(target_ip))
            except OSError:
                target_ip = None

        properties = {
            "id": device_id,
            "ver": str(ISEKAI_CAST_PROTOCOL_VERSION),
            "platform": "windows",
        }

        try:
            if target_ip:
                zc = Zeroconf(interfaces=[target_ip])
            else:
                zc = Zeroconf(interfaces=InterfaceChoice.Default)
            info = ServiceInfo(
                type_=ISEKAI_CAST_SERVICE_TYPE,
                name=service_full_name,
                addresses=addresses,
                port=port,
                properties=properties,
            )
            zc.register_service(info)
            self._zeroconf = zc
            self._service_info = info
            self.is_running = True
            self.last_error = None
            self.bound_ip = target_ip
            return True
        except Exception as exc:
            self.last_error = str(exc)
            self.is_running = False
            self.stop()
            return False

    def stop(self) -> None:
        zc = self._zeroconf
        info = self._service_info
        self._zeroconf = None
        self._service_info = None
        self.is_running = False
        if zc is not None:
            if info is not None:
                try:
                    zc.unregister_service(info)
                except Exception:
                    pass
            try:
                zc.close()
            except Exception:
                pass


def add_windows_firewall_rules(port: int) -> tuple[bool, str]:
    ps_script = (
        f"$rules = @("
        f"@{{Name='IsekaiCast Windows HTTP'; Proto='TCP'; Port={int(port)}}}, "
        f"@{{Name='IsekaiCast Windows mDNS'; Proto='UDP'; Port=5353}}, "
        f"@{{Name='IsekaiCast Windows SSDP'; Proto='UDP'; Port=1900}}"
        f"); "
        f"foreach ($r in $rules) {{ "
        f"Get-NetFirewallRule -DisplayName $r.Name -ErrorAction SilentlyContinue | Remove-NetFirewallRule -ErrorAction SilentlyContinue; "
        f"New-NetFirewallRule -DisplayName $r.Name -Direction Inbound -Action Allow -Protocol $r.Proto -LocalPort $r.Port -Profile Any | Out-Null "
        f"}}"
    )
    try:
        rc = ctypes.windll.shell32.ShellExecuteW(
            None,
            "runas",
            "powershell.exe",
            f'-NoProfile -WindowStyle Hidden -Command "{ps_script}"',
            None,
            0,
        )
        if rc > 32:
            return True, f"已请求管理员权限放行 TCP {port}、UDP 5353（mDNS）与 UDP 1900（DLNA/SSDP）。"
        return False, f"请求提权失败（错误码 {rc}），请手动在防火墙放行端口 {port}、UDP 5353 与 UDP 1900。"
    except Exception as exc:
        return False, f"配置防火墙失败: {exc}"
