package com.isekaicast.scrcpy.protocol

import com.isekaicast.scrcpy.ScrcpyProtocolVersion
import okio.BufferedSource
import java.io.EOFException
import java.io.IOException
import java.nio.charset.StandardCharsets

data class VideoStreamHeader(
    val deviceName: String,
    val codecId: Int,
    val mimeType: String,
    val initialWidth: Int,
    val initialHeight: Int
)

sealed class ScrcpyPacket {
    data class SessionResize(val width: Int, val height: Int) : ScrcpyPacket()
    data class MediaFrame(
        val isConfig: Boolean,
        val isKeyFrame: Boolean,
        val ptsUs: Long,
        val data: ByteArray
    ) : ScrcpyPacket()
}

/**
 * 字节级精确解析 scrcpy v3.x 与 v4.0 的音视频流头部与数据包。
 */
object ScrcpyDemuxer {
    const val CODEC_H264 = 0x68323634 // "h264"
    const val CODEC_H265 = 0x68323635 // "h265"
    const val CODEC_AV1 = 0x00617631  // "av1"
    const val CODEC_RAW_AUDIO = 0x00726177 // "raw"

    private const val DEVICE_NAME_FIELD_LENGTH = 64
    private const val MAX_PACKET_SIZE = 16 * 1024 * 1024 // 16MB 安全上限

    // v3.x 标志位
    private const val V3_FLAG_CONFIG = 1L shl 63
    private const val V3_FLAG_KEYFRAME = 1L shl 62
    private const val V3_PTS_MASK = (1L shl 62) - 1L

    // v4.0+ 标志位
    private const val V4_FLAG_SESSION = 1L shl 63
    private const val V4_FLAG_CONFIG = 1L shl 62
    private const val V4_FLAG_KEYFRAME = 1L shl 61
    private const val V4_PTS_MASK = (1L shl 61) - 1L

    /**
     * 读取视频流起始头：dummy byte (1B) + device name (64B) + codec meta。
     */
    fun readVideoHeader(
        source: BufferedSource,
        protocolVersion: ScrcpyProtocolVersion
    ): VideoStreamHeader {
        // 1. tunnel_forward=true 时的 1 字节 dummy byte
        source.readByte()

        // 2. 64 字节 UTF-8 设备名（以 0 截断）
        val nameBytes = source.readByteArray(DEVICE_NAME_FIELD_LENGTH.toLong())
        val zeroIdx = nameBytes.indexOf(0)
        val deviceName = String(
            nameBytes,
            0,
            if (zeroIdx >= 0) zeroIdx else nameBytes.size,
            StandardCharsets.UTF_8
        ).trim()

        // 3. 4 字节 Codec ID
        val codecId = source.readInt()
        val mimeType = codecIdToVideoMime(codecId)

        // 4. 分辨率：v3.x 在头部直接发送 width(4B) + height(4B)；v4.0 由首个 session packet 下发
        return when (protocolVersion) {
            ScrcpyProtocolVersion.V3 -> {
                val width = source.readInt()
                val height = source.readInt()
                VideoStreamHeader(deviceName, codecId, mimeType, width, height)
            }
            ScrcpyProtocolVersion.V4 -> {
                VideoStreamHeader(deviceName, codecId, mimeType, 0, 0)
            }
        }
    }

    /**
     * 读取音频流起始 4 字节 codecId。返回 null 表示手机端禁用了音频或不支持音频采集。
     */
    fun readAudioCodecId(source: BufferedSource): Int? {
        val codecId = source.readInt()
        // scrcpy 约定：0 表示主动禁用，1 表示设备配置音频采集失败
        if (codecId == 0 || codecId == 1) {
            return null
        }
        return codecId
    }

    /**
     * 读取单个视频包（含 v4.0 SessionResize 包兼容）。
     */
    fun readVideoPacket(
        source: BufferedSource,
        protocolVersion: ScrcpyProtocolVersion
    ): ScrcpyPacket {
        return when (protocolVersion) {
            ScrcpyProtocolVersion.V3 -> {
                val ptsAndFlags = source.readLong()
                val packetSize = source.readInt()
                validatePacketSize(packetSize)
                val payload = source.readByteArray(packetSize.toLong())
                ScrcpyPacket.MediaFrame(
                    isConfig = (ptsAndFlags and V3_FLAG_CONFIG) != 0L,
                    isKeyFrame = (ptsAndFlags and V3_FLAG_KEYFRAME) != 0L,
                    ptsUs = ptsAndFlags and V3_PTS_MASK,
                    data = payload
                )
            }
            ScrcpyProtocolVersion.V4 -> {
                val firstWord = source.readInt()
                val isSessionPacket = (firstWord and Int.MIN_VALUE) != 0
                if (isSessionPacket) {
                    val width = source.readInt()
                    val height = source.readInt()
                    ScrcpyPacket.SessionResize(width, height)
                } else {
                    val secondWord = source.readInt()
                    val ptsAndFlags = (firstWord.toLong() shl 32) or (secondWord.toLong() and 0xFFFFFFFFL)
                    val packetSize = source.readInt()
                    validatePacketSize(packetSize)
                    val payload = source.readByteArray(packetSize.toLong())
                    ScrcpyPacket.MediaFrame(
                        isConfig = (ptsAndFlags and V4_FLAG_CONFIG) != 0L,
                        isKeyFrame = (ptsAndFlags and V4_FLAG_KEYFRAME) != 0L,
                        ptsUs = ptsAndFlags and V4_PTS_MASK,
                        data = payload
                    )
                }
            }
        }
    }

    /**
     * 读取单个音频包（音频流无 SessionResize 包）。
     */
    fun readAudioPacket(
        source: BufferedSource,
        protocolVersion: ScrcpyProtocolVersion
    ): ScrcpyPacket.MediaFrame {
        val ptsAndFlags = source.readLong()
        val packetSize = source.readInt()
        validatePacketSize(packetSize)
        val payload = source.readByteArray(packetSize.toLong())
        return when (protocolVersion) {
            ScrcpyProtocolVersion.V3 -> ScrcpyPacket.MediaFrame(
                isConfig = (ptsAndFlags and V3_FLAG_CONFIG) != 0L,
                isKeyFrame = (ptsAndFlags and V3_FLAG_KEYFRAME) != 0L,
                ptsUs = ptsAndFlags and V3_PTS_MASK,
                data = payload
            )
            ScrcpyProtocolVersion.V4 -> ScrcpyPacket.MediaFrame(
                isConfig = (ptsAndFlags and V4_FLAG_CONFIG) != 0L,
                isKeyFrame = (ptsAndFlags and V4_FLAG_KEYFRAME) != 0L,
                ptsUs = ptsAndFlags and V4_PTS_MASK,
                data = payload
            )
        }
    }

    private fun validatePacketSize(size: Int) {
        if (size < 0 || size > MAX_PACKET_SIZE) {
            throw IOException("异常数据包长度: $size")
        }
    }

    private fun codecIdToVideoMime(codecId: Int): String = when (codecId) {
        CODEC_H265 -> "video/hevc"
        CODEC_H264 -> "video/avc"
        CODEC_AV1 -> "video/av01"
        else -> throw EOFException("不支持的视频编码 ID: 0x${codecId.toString(16)}")
    }
}
