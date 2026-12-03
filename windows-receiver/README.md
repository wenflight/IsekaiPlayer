# IsekaiCast Windows

`IsekaiCast Windows` 是 **IsekaiPlayer** 的 Windows 平台双协议局域网投屏接收端：

- **IsekaiCast 协议**（mDNS `_isekaicast._tcp.` + HTTP JSON，默认端口 `8921`）：配合手机端 **IsekaiPlayer**，完整支持内封 ASS/PGS、外挂字幕、倍速、音轨切换与双向控制。
- **DLNA / UPnP DMR 协议**（SSDP UDP `1900` + `AVTransport` / `RenderingControl` / `ConnectionManager`）：兼容 B站、爱奇艺、腾讯视频、优酷、Infuse、VLC、MX Player 等常见 App 直接投屏到电脑。

所有媒体均由本地 `mpv.exe` 独立窗口硬/软解渲染播放。

## 环境要求

1. **mpv 播放器**：确保本机已安装 `mpv.exe`（支持 Scoop、Chocolatey、官方解压包或手动在设置中指定路径；若打包分发时把 `mpv.exe` 放在程序同级目录或 `mpv/` 子目录下会自动识别）。
2. **源码运行**（Python 3.10+）：
   ```powershell
   pip install -r requirements.txt
   python run.py
   ```

## 使用说明

1. 启动 `IsekaiCast-Windows` 后，程序会自动选择最合适的局域网网卡（优先物理以太网 / Wi-Fi，自动避开代理虚拟网卡或组网网卡）并同时广播 mDNS（IsekaiCast）与 SSDP（DLNA）。
2. 在手机端 **IsekaiPlayer** 或支持 DLNA 的视频 App 点击投屏即可自动发现本电脑；如果未能发现，可点击主界面右下角的 **「放行防火墙 (8921 / mDNS / DLNA)」**。
3. 投屏开始后会自动弹出独立 `mpv` 视频窗口；Windows 端控制面板支持：
   - 进度拖拽、快退/快进 10 秒、播放/暂停、停止投屏、全屏、聚焦视频窗口
   - 音量调节、倍速切换（0.5x ~ 2.0x）、画面缩放模式（适应/填充/原始）
   - 内封/外挂音轨与字幕轨切换、加载电脑本地字幕文件、字幕时间偏移（±0.5s）
   - 4 档解码模式（自动 / 硬解拷贝 / 软解 / Vulkan）及实时 `hwdec` 状态查看
   - 系统托盘最小化与快捷控制

## 运行测试与打包 EXE

```powershell
# 运行单元测试与本地 mpv IPC 集成测试
python -m unittest discover -s tests -v

# 使用 PyInstaller 打包为独立可执行文件与 ZIP 压缩包
powershell -ExecutionPolicy Bypass -File build_windows.ps1
```
