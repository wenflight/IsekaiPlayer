package com.isekaicast.scrcpy.decoder

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import com.isekaicast.scrcpy.protocol.ScrcpyPacket
import java.io.Closeable

/**
 * 面向荣耀智慧屏 LOK-350（鸿鹄 818）优化的低延迟硬解器：
 * 1. 直接输出到 SurfaceView，不做 PTS 定时等待，出帧即上屏；
 * 2. 遇到横竖屏切换 / 分辨率变化时，执行 stop -> release -> recreate，彻底避开海思/鸿鹄系 flush 花屏问题。
 */
class LowLatencyVideoDecoder(
    private val mimeType: String,
    private val surface: Surface,
    private val operatingFps: Int,
    private val onVideoSizeChanged: (width: Int, height: Int) -> Unit
) : Closeable {

    companion object {
        private const val TAG = "LowLatencyVideoDecoder"
        private const val DEQUEUE_TIMEOUT_US = 10_000L
    }

    private var codec: MediaCodec? = null
    private var currentWidth: Int = 0
    private var currentHeight: Int = 0
    private var lastConfigData: ByteArray? = null
    private val bufferInfo = MediaCodec.BufferInfo()

    @Synchronized
    fun configure(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (codec != null && width == currentWidth && height == currentHeight) return

        releaseCodecInternal()
        currentWidth = width
        currentHeight = height
        onVideoSizeChanged(width, height)

        val format = MediaFormat.createVideoFormat(mimeType, width, height).apply {
            setInteger(MediaFormat.KEY_PRIORITY, 0) // 实时优先级
            setInteger(MediaFormat.KEY_OPERATING_RATE, operatingFps.coerceAtLeast(60))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
        }

        val newCodec = MediaCodec.createDecoderByType(mimeType)
        newCodec.configure(format, surface, null, 0)
        newCodec.start()
        codec = newCodec
        Log.i(TAG, "MediaCodec started: $mimeType ${width}x${height} @${operatingFps}fps")

        // 若此前已缓存最新 CSD（SPS/PPS/VPS），立即补喂
        lastConfigData?.let { csd ->
            queueBufferInternal(newCodec, csd, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
        }
    }

    @Synchronized
    fun decode(frame: ScrcpyPacket.MediaFrame) {
        if (frame.isConfig) {
            lastConfigData = frame.data
        }
        val activeCodec = codec ?: return

        val flags = when {
            frame.isConfig -> MediaCodec.BUFFER_FLAG_CODEC_CONFIG
            frame.isKeyFrame -> MediaCodec.BUFFER_FLAG_KEY_FRAME
            else -> 0
        }

        try {
            queueBufferInternal(activeCodec, frame.data, frame.ptsUs, flags)
            drainOutputInternal(activeCodec)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "MediaCodec 异常，尝试重建解码器", e)
            val w = currentWidth
            val h = currentHeight
            if (w > 0 && h > 0) {
                releaseCodecInternal()
                configure(w, h)
            }
        }
    }

    private fun queueBufferInternal(
        activeCodec: MediaCodec,
        data: ByteArray,
        ptsUs: Long,
        flags: Int
    ) {
        val inputIndex = activeCodec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
        if (inputIndex >= 0) {
            val inputBuffer = activeCodec.getInputBuffer(inputIndex) ?: return
            inputBuffer.clear()
            inputBuffer.put(data)
            activeCodec.queueInputBuffer(inputIndex, 0, data.size, ptsUs, flags)
        }
    }

    private fun drainOutputInternal(activeCodec: MediaCodec) {
        while (true) {
            val outputIndex = activeCodec.dequeueOutputBuffer(bufferInfo, 0L)
            when {
                outputIndex >= 0 -> {
                    // render = true 立即渲染到 SurfaceView，不按 PTS 阻塞等待
                    activeCodec.releaseOutputBuffer(outputIndex, true)
                }
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val outFormat = activeCodec.outputFormat
                    val w = outFormat.getInteger(MediaFormat.KEY_WIDTH)
                    val h = outFormat.getInteger(MediaFormat.KEY_HEIGHT)
                    if (w > 0 && h > 0 && (w != currentWidth || h != currentHeight)) {
                        currentWidth = w
                        currentHeight = h
                        onVideoSizeChanged(w, h)
                    }
                }
                else -> break
            }
        }
    }

    private fun releaseCodecInternal() {
        val c = codec ?: return
        codec = null
        runCatching { c.stop() }
        runCatching { c.release() }
    }

    @Synchronized
    override fun close() {
        releaseCodecInternal()
        lastConfigData = null
    }
}
