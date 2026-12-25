package com.isekaicast.scrcpy.decoder

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import com.isekaicast.scrcpy.protocol.ScrcpyPacket
import java.io.Closeable
import java.nio.BufferOverflowException

/**
 * 面向荣耀智慧屏 LOK-350（鸿鹄 818）优化的低延迟硬解器：
 * 1. 直接输出到 SurfaceView，不做 PTS 定时等待，出帧即上屏；
 * 2. 遇到横竖屏切换 / 分辨率变化时，执行 stop -> release -> recreate，彻底避开海思/鸿鹄系 flush 花屏问题；
 * 3. 设置 KEY_MAX_INPUT_SIZE 并对输入缓冲区容量与低延迟扩展键做安全降级，防止大 I 帧溢出中断会话。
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
        private const val MIN_INPUT_SIZE_BYTES = 2 * 1024 * 1024
        private const val EXPANDED_MIN_INPUT_SIZE_BYTES = 4 * 1024 * 1024
    }

    private var codec: MediaCodec? = null
    private var currentWidth: Int = 0
    private var currentHeight: Int = 0
    private var currentMaxInputSize: Int = MIN_INPUT_SIZE_BYTES
    private var lastConfigData: ByteArray? = null
    private val bufferInfo = MediaCodec.BufferInfo()

    @Synchronized
    fun configure(width: Int, height: Int, requestedMaxInputSize: Int = 0) {
        if (width <= 0 || height <= 0) return
        val targetMaxInputSize = maxOf(width * height, MIN_INPUT_SIZE_BYTES, requestedMaxInputSize)
        if (codec != null &&
            width == currentWidth &&
            height == currentHeight &&
            targetMaxInputSize <= currentMaxInputSize
        ) {
            return
        }

        releaseCodecInternal()
        currentWidth = width
        currentHeight = height
        currentMaxInputSize = targetMaxInputSize
        onVideoSizeChanged(width, height)

        val newCodec = createAndStartCodec(width, height, targetMaxInputSize)
        codec = newCodec

        // 若此前已缓存最新 CSD（SPS/PPS/VPS），立即补喂
        lastConfigData?.let { csd ->
            queueBufferInternal(newCodec, csd, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
        }
    }

    private fun createAndStartCodec(width: Int, height: Int, maxInputSize: Int): MediaCodec {
        val lowLatencyFormat = MediaFormat.createVideoFormat(mimeType, width, height).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputSize)
            setInteger(MediaFormat.KEY_PRIORITY, 0) // 实时优先级
            setInteger(MediaFormat.KEY_OPERATING_RATE, operatingFps.coerceAtLeast(60))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
        }

        try {
            val newCodec = MediaCodec.createDecoderByType(mimeType)
            try {
                newCodec.configure(lowLatencyFormat, surface, null, 0)
                newCodec.start()
                Log.i(TAG, "MediaCodec started (low-latency): $mimeType ${width}x${height} @${operatingFps}fps maxIn=${maxInputSize}B")
                return newCodec
            } catch (t: Throwable) {
                runCatching { newCodec.release() }
                throw t
            }
        } catch (t: Throwable) {
            Log.w(TAG, "低延迟扩展参数配置失败，降级为基础硬解格式重试", t)
            val fallbackFormat = MediaFormat.createVideoFormat(mimeType, width, height).apply {
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputSize)
            }
            val fallbackCodec = MediaCodec.createDecoderByType(mimeType)
            try {
                fallbackCodec.configure(fallbackFormat, surface, null, 0)
                fallbackCodec.start()
                Log.i(TAG, "MediaCodec started (fallback): $mimeType ${width}x${height} maxIn=${maxInputSize}B")
                return fallbackCodec
            } catch (e: Throwable) {
                runCatching { fallbackCodec.release() }
                throw e
            }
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
            // 入队前先尽量排空输出槽位，防止解码器输出队列阻塞输入饥饿
            drainOutputInternal(activeCodec)
            val needRebuild = queueBufferInternal(activeCodec, frame.data, frame.ptsUs, flags)
            if (needRebuild) {
                val w = currentWidth
                val h = currentHeight
                if (w > 0 && h > 0) {
                    val expanded = maxOf(frame.data.size * 2, EXPANDED_MIN_INPUT_SIZE_BYTES)
                    Log.w(TAG, "输入帧超过缓冲上限(${frame.data.size}B)，重建解码器 maxIn=${expanded}B")
                    configure(w, h, expanded)
                    codec?.let { rebuilt ->
                        queueBufferInternal(rebuilt, frame.data, frame.ptsUs, flags)
                        drainOutputInternal(rebuilt)
                    }
                }
                return
            }
            drainOutputInternal(activeCodec)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "MediaCodec 异常，尝试重建解码器", e)
            val w = currentWidth
            val h = currentHeight
            if (w > 0 && h > 0) {
                releaseCodecInternal()
                configure(w, h, currentMaxInputSize)
            }
        } catch (e: BufferOverflowException) {
            Log.w(TAG, "输入缓冲区溢出(${frame.data.size}B)，跳过本帧并扩容重建", e)
            val w = currentWidth
            val h = currentHeight
            if (w > 0 && h > 0) {
                val expanded = maxOf(frame.data.size * 2, EXPANDED_MIN_INPUT_SIZE_BYTES)
                configure(w, h, expanded)
            }
        }
    }

    /**
     * @return true 表示输入帧超过当前 inputBuffer 容量，需要扩容重建解码器
     */
    private fun queueBufferInternal(
        activeCodec: MediaCodec,
        data: ByteArray,
        ptsUs: Long,
        flags: Int
    ): Boolean {
        var inputIndex = activeCodec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
        if (inputIndex < 0) {
            drainOutputInternal(activeCodec)
            inputIndex = activeCodec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
        }
        if (inputIndex >= 0) {
            val inputBuffer = activeCodec.getInputBuffer(inputIndex) ?: return false
            if (data.size > inputBuffer.capacity()) {
                Log.w(TAG, "inputBuffer 容量不足: data=${data.size}B > capacity=${inputBuffer.capacity()}B")
                return true
            }
            inputBuffer.clear()
            inputBuffer.put(data)
            activeCodec.queueInputBuffer(inputIndex, 0, data.size, ptsUs, flags)
        }
        return false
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
