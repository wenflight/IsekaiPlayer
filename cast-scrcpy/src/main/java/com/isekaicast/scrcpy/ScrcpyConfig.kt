package com.isekaicast.scrcpy

import java.io.Serializable

enum class ScrcpyVideoCodec(val serverArg: String, val mimeType: String) {
    H265("h265", "video/hevc"),
    H264("h264", "video/avc")
}

enum class ScrcpyProtocolVersion {
    /** scrcpy 3.x: video meta 为 codec(4B) + width(4B) + height(4B)，帧头 bit63=Config, bit62=KeyFrame */
    V3,
    /** scrcpy 4.0+: video meta 仅 codec(4B)，分辨率通过 12B session packet(bit63=1) 下发，帧头 bit62=Config, bit61=KeyFrame */
    V4
}

/**
 * 针对 荣耀智慧屏 LOK-350 (鸿鹄 818, 60Hz, 2GB RAM) + 红米 AX6000 5GHz 优化的默认参数。
 */
data class ScrcpyConfig(
    val host: String,
    val port: Int = 5555,
    /** 与 assets/scrcpy-server.jar 的版本严格一致 */
    val serverVersion: String = "3.3.4",
    val protocolVersion: ScrcpyProtocolVersion = ScrcpyProtocolVersion.V3,
    /** 默认 H.264：零重排缓冲、鸿鹄 818 硬解延迟最低；可在快捷浮层一键切 H.265 */
    val videoCodec: ScrcpyVideoCodec = ScrcpyVideoCodec.H264,
    /** 1920 表示 1080p 低延迟档；设为 0 表示手机原生分辨率 */
    val maxSize: Int = 1920,
    /** LOK-350 面板为 60Hz，锁定 60fps 避免无谓积压 */
    val maxFps: Int = 60,
    /** 局域网 5GHz 推荐 8M (H.264) / 10M (H.265)，兼顾清晰度与超低延迟 */
    val videoBitRate: Int = 8_000_000,
    /** 开启音频并通过 raw PCM 传输（零编解码延迟、零第三方音频库体积） */
    val audioEnabled: Boolean = true,
    /** 帧内间隔（秒），0 表示不强制下发，沿用手机编码器原生稳定设置 */
    val iFrameIntervalSec: Int = 0,
    /** 禁止 B 帧；默认 false 避免 max-bframes=0 与部分手机硬编冲突 */
    val disableBFrames: Boolean = false,
    /** 下发 priority=0,latency=1（对应 scrcpy v4.0+ #6670），强制编码器 1 进 1 出零前瞻缓冲 */
    val lowLatencyEncoder: Boolean = true
) : Serializable
