package com.isekaicast.scrcpy.decoder

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.isekaicast.scrcpy.protocol.ScrcpyPacket
import java.io.Closeable
import java.nio.BufferOverflowException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 面向荣耀智慧屏 LOK-350（鸿鹄 818）优化的三段异步零积压硬解管线：
 * 1. 网络读线程只做 enqueue()，与硬解完全解耦；
 * 2. 独立输入线程喂帧，遇到关键帧积压自动丢弃旧非配置帧实现瞬时追帧；
 * 3. 独立输出线程阻塞等帧，若同时有多帧就绪则丢弃旧帧、只渲染最新一帧到 SurfaceView；
 * 4. 横竖屏切换 / 分辨率变化时安全停止工作线程 -> stop -> release -> recreate -> 重启线程。
 */
class LowLatencyVideoDecoder(
    private val mimeType: String,
    private val surface: Surface,
    private val operatingFps: Int,
    private val onVideoSizeChanged: (width: Int, height: Int) -> Unit
) : Closeable {

    companion object {
        private const val TAG = "LowLatencyVideoDecoder"
        private const val FRAME_QUEUE_CAPACITY = 12
        private const val ENQUEUE_OFFER_TIMEOUT_MS = 20L
        private const val INPUT_DEQUEUE_TIMEOUT_US = 10_000L
        private const val OUTPUT_DEQUEUE_TIMEOUT_US = 10_000L
        private const val MIN_INPUT_SIZE_BYTES = 2 * 1024 * 1024
        private const val EXPANDED_MIN_INPUT_SIZE_BYTES = 4 * 1024 * 1024
    }

    private val lifecycleLock = Any()
    private val generation = AtomicInteger(0)
    private val closed = AtomicBoolean(false)
    private val frameQueue = ArrayBlockingQueue<ScrcpyPacket.MediaFrame>(FRAME_QUEUE_CAPACITY)

    @Volatile
    private var codec: MediaCodec? = null

    @Volatile
    private var inputThread: Thread? = null

    @Volatile
    private var outputThread: Thread? = null

    @Volatile
    private var currentWidth: Int = 0

    @Volatile
    private var currentHeight: Int = 0

    @Volatile
    private var currentMaxInputSize: Int = MIN_INPUT_SIZE_BYTES

    @Volatile
    private var lastConfigData: ByteArray? = null

    @Volatile
    private var fpsCounterStartMs: Long = 0L

    @Volatile
    private var fpsCounterFrames: Int = 0

    @Volatile
    var renderedFps: Int = 0
        private set

    fun configure(width: Int, height: Int, requestedMaxInputSize: Int = 0) {
        if (width <= 0 || height <= 0 || closed.get()) return
        synchronized(lifecycleLock) {
            if (closed.get()) return
            val targetMaxInputSize = maxOf(width * height, MIN_INPUT_SIZE_BYTES, requestedMaxInputSize)
            if (codec != null &&
                width == currentWidth &&
                height == currentHeight &&
                targetMaxInputSize <= currentMaxInputSize
            ) {
                return
            }

            stopAndReleaseLocked()
            currentWidth = width
            currentHeight = height
            currentMaxInputSize = targetMaxInputSize
            onVideoSizeChanged(width, height)

            val newCodec = createAndStartCodec(width, height, targetMaxInputSize)
            val gen = generation.incrementAndGet()
            codec = newCodec

            lastConfigData?.let { csd ->
                runCatching { queueBuffer(newCodec, csd, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG) }
            }

            startWorkersLocked(newCodec, gen)
        }
    }

    /**
     * 由网络读取线程调用：非阻塞/短超时入队，绝不因硬解抖动卡住 ADB 读流与 ACK。
     */
    fun enqueue(frame: ScrcpyPacket.MediaFrame) {
        if (closed.get()) return
        if (frame.isConfig) {
            lastConfigData = frame.data
            // 配置帧必须保住：若满则腾出一个非配置旧帧
            if (!frameQueue.offer(frame)) {
                evictOneNonConfigFrame()
                frameQueue.offer(frame)
            }
            return
        }

        if (frame.isKeyFrame && frameQueue.size >= 2) {
            // 收到关键帧且队列已有积压：立刻丢掉所有非 config 旧帧实现瞬时追帧
            dropQueuedNonConfigFrames()
            frameQueue.offer(frame)
            return
        }

        try {
            frameQueue.offer(frame, ENQUEUE_OFFER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun evictOneNonConfigFrame() {
        val it = frameQueue.iterator()
        while (it.hasNext()) {
            val f = it.next()
            if (!f.isConfig) {
                it.remove()
                return
            }
        }
    }

    private fun dropQueuedNonConfigFrames() {
        val preservedConfigs = mutableListOf<ScrcpyPacket.MediaFrame>()
        val drained = mutableListOf<ScrcpyPacket.MediaFrame>()
        frameQueue.drainTo(drained)
        for (item in drained) {
            if (item.isConfig) {
                preservedConfigs.add(item)
            }
        }
        for (cfg in preservedConfigs) {
            frameQueue.offer(cfg)
        }
    }

    private fun startWorkersLocked(activeCodec: MediaCodec, gen: Int) {
        val inThread = Thread(
            { runInputLoop(activeCodec, gen) },
            "scrcpy-video-in-$gen"
        ).apply {
            isDaemon = true
            start()
        }

        val outThread = Thread(
            { runOutputLoop(activeCodec, gen) },
            "scrcpy-video-out-$gen"
        ).apply {
            isDaemon = true
            start()
        }

        inputThread = inThread
        outputThread = outThread
    }

    private fun runInputLoop(activeCodec: MediaCodec, gen: Int) {
        while (!closed.get() && generation.get() == gen && !Thread.currentThread().isInterrupted) {
            val frame = try {
                frameQueue.poll(50L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            } ?: continue

            if (closed.get() || generation.get() != gen) break

            val flags = when {
                frame.isConfig -> MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                frame.isKeyFrame -> MediaCodec.BUFFER_FLAG_KEY_FRAME
                else -> 0
            }

            try {
                val needExpand = queueBuffer(activeCodec, frame.data, frame.ptsUs, flags)
                if (needExpand && generation.get() == gen) {
                    val w = currentWidth
                    val h = currentHeight
                    if (w > 0 && h > 0) {
                        val expanded = maxOf(frame.data.size * 2, EXPANDED_MIN_INPUT_SIZE_BYTES)
                        Log.w(TAG, "输入帧超过缓冲上限(${frame.data.size}B)，扩容重建解码器 maxIn=${expanded}B")
                        configure(w, h, expanded)
                        enqueue(frame)
                        break
                    }
                }
            } catch (e: BufferOverflowException) {
                if (generation.get() == gen && !closed.get()) {
                    Log.w(TAG, "输入缓冲区溢出(${frame.data.size}B)，扩容重建", e)
                    val w = currentWidth
                    val h = currentHeight
                    if (w > 0 && h > 0) {
                        val expanded = maxOf(frame.data.size * 2, EXPANDED_MIN_INPUT_SIZE_BYTES)
                        configure(w, h, expanded)
                    }
                }
                break
            } catch (e: IllegalStateException) {
                if (generation.get() == gen && !closed.get()) {
                    Log.w(TAG, "MediaCodec 输入异常，尝试重建解码器", e)
                    val w = currentWidth
                    val h = currentHeight
                    if (w > 0 && h > 0) {
                        configure(w, h, currentMaxInputSize)
                    }
                }
                break
            }
        }
    }

    private fun runOutputLoop(activeCodec: MediaCodec, gen: Int) {
        val outInfo = MediaCodec.BufferInfo()
        fpsCounterStartMs = SystemClock.elapsedRealtime()
        fpsCounterFrames = 0

        while (!closed.get() && generation.get() == gen && !Thread.currentThread().isInterrupted) {
            try {
                val firstIdx = activeCodec.dequeueOutputBuffer(outInfo, OUTPUT_DEQUEUE_TIMEOUT_US)
                if (firstIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    handleOutputFormatChanged(activeCodec)
                    continue
                }
                if (firstIdx < 0) continue

                // 立即探测是否还有更多已就绪输出帧：旧帧直接丢弃，只渲染最新一帧上屏
                var latestIdx = firstIdx
                while (!closed.get() && generation.get() == gen) {
                    val nextIdx = activeCodec.dequeueOutputBuffer(outInfo, 0L)
                    when {
                        nextIdx >= 0 -> {
                            activeCodec.releaseOutputBuffer(latestIdx, false)
                            latestIdx = nextIdx
                        }
                        nextIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            handleOutputFormatChanged(activeCodec)
                        }
                        else -> break
                    }
                }

                activeCodec.releaseOutputBuffer(latestIdx, true)
                recordRenderedFrame()
            } catch (e: IllegalStateException) {
                if (generation.get() == gen && !closed.get()) {
                    Log.d(TAG, "MediaCodec output loop ended: ${e.message}")
                }
                break
            }
        }
    }

    private fun handleOutputFormatChanged(activeCodec: MediaCodec) {
        val outFormat = activeCodec.outputFormat
        val w = outFormat.getInteger(MediaFormat.KEY_WIDTH)
        val h = outFormat.getInteger(MediaFormat.KEY_HEIGHT)
        if (w > 0 && h > 0 && (w != currentWidth || h != currentHeight)) {
            currentWidth = w
            currentHeight = h
            onVideoSizeChanged(w, h)
        }
    }

    private fun recordRenderedFrame() {
        val now = SystemClock.elapsedRealtime()
        fpsCounterFrames++
        val elapsed = now - fpsCounterStartMs
        if (elapsed >= 1_000L) {
            renderedFps = ((fpsCounterFrames * 1_000L) / elapsed).toInt()
            fpsCounterFrames = 0
            fpsCounterStartMs = now
        }
    }

    /**
     * @return true 表示输入帧超过当前 inputBuffer 容量，需要扩容重建解码器
     */
    private fun queueBuffer(
        activeCodec: MediaCodec,
        data: ByteArray,
        ptsUs: Long,
        flags: Int
    ): Boolean {
        val inputIndex = activeCodec.dequeueInputBuffer(INPUT_DEQUEUE_TIMEOUT_US)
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
                Log.i(TAG, "MediaCodec started (low-latency async): $mimeType ${width}x${height} @${operatingFps}fps maxIn=${maxInputSize}B")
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
                Log.i(TAG, "MediaCodec started (fallback async): $mimeType ${width}x${height} maxIn=${maxInputSize}B")
                return fallbackCodec
            } catch (e: Throwable) {
                runCatching { fallbackCodec.release() }
                throw e
            }
        }
    }

    private fun stopAndReleaseLocked() {
        generation.incrementAndGet()
        val inT = inputThread
        val outT = outputThread
        inputThread = null
        outputThread = null
        inT?.interrupt()
        outT?.interrupt()
        if (inT != null && inT !== Thread.currentThread()) {
            runCatching { inT.join(300L) }
        }
        if (outT != null && outT !== Thread.currentThread()) {
            runCatching { outT.join(300L) }
        }

        val c = codec
        codec = null
        if (c != null) {
            runCatching { c.stop() }
            runCatching { c.release() }
        }
        renderedFps = 0
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lifecycleLock) {
            stopAndReleaseLocked()
            frameQueue.clear()
            lastConfigData = null
        }
    }
}
