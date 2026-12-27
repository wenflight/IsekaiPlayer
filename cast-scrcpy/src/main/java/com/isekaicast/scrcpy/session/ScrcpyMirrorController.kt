package com.isekaicast.scrcpy.session

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.isekaicast.scrcpy.ScrcpyConfig
import com.isekaicast.scrcpy.ScrcpyState
import com.isekaicast.scrcpy.ScrcpyVideoCodec
import com.isekaicast.scrcpy.adb.ScrcpyAdbSession
import com.isekaicast.scrcpy.decoder.LowLatencyVideoDecoder
import com.isekaicast.scrcpy.decoder.RawPcmAudioPlayer
import com.isekaicast.scrcpy.protocol.ScrcpyDemuxer
import com.isekaicast.scrcpy.protocol.ScrcpyPacket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 统筹无线 scrcpy 会话生命周期：
 * - 高速 FastAdbClient 建链 & 推送 server（后台消费 shell 日志）
 * - 网络读流与三段异步硬解完全解耦，音频独立协程运行
 * - 严格先释放旧连接与解码器再退避重连，避免重连竞态
 * - 连续快速断连时自动降级（关闭 lowLatencyEncoder -> H.264 8Mbps -> 关闭音频）
 */
class ScrcpyMirrorController(
    private val context: Context,
    private val onVideoSizeChanged: (width: Int, height: Int) -> Unit,
    private val onEffectiveConfigChanged: (ScrcpyConfig) -> Unit = {}
) {
    companion object {
        private const val TAG = "ScrcpyMirrorController"
        private const val INITIAL_RETRY_DELAY_MS = 1_000L
        private const val MAX_RETRY_DELAY_MS = 10_000L
        private const val STABLE_SESSION_MS = 10_000L
        private const val RAPID_DROP_THRESHOLD_MS = 8_000L
        private const val FALLBACK_NO_LOW_LATENCY_AFTER_DROPS = 2
        private const val FALLBACK_H264_AFTER_DROPS = 3
        private const val FALLBACK_NO_AUDIO_AFTER_DROPS = 5
        private const val FALLBACK_H264_BITRATE = 8_000_000
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var sessionJob: Job? = null

    @Volatile
    private var activeVideoDecoder: LowLatencyVideoDecoder? = null

    private val _state = MutableStateFlow<ScrcpyState>(ScrcpyState.Idle)
    val state: StateFlow<ScrcpyState> = _state.asStateFlow()

    fun currentRenderedFps(): Int = activeVideoDecoder?.renderedFps ?: 0

    fun start(config: ScrcpyConfig, surface: Surface) {
        stopSessionOnly()
        sessionJob = scope.launch {
            var effectiveConfig = config
            var attempt = 0
            var rapidDropCount = 0

            while (isActive) {
                var streamStartedAtMs = 0L
                var serverHint: String? = null
                var failure: Throwable? = null

                var adbSession: ScrcpyAdbSession? = null
                var videoDecoder: LowLatencyVideoDecoder? = null
                var audioPlayer: RawPcmAudioPlayer? = null
                var audioJob: Job? = null

                try {
                    val activeConfig = effectiveConfig
                    adbSession = ScrcpyAdbSession.open(context, activeConfig) { stage ->
                        _state.value = ScrcpyState.Connecting(stage)
                    }

                    val videoSource = adbSession.videoStream.source
                    val header = ScrcpyDemuxer.readVideoHeader(videoSource, activeConfig.protocolVersion)
                    streamStartedAtMs = SystemClock.elapsedRealtime()

                    val transport = adbSession.transportLabel
                    videoDecoder = LowLatencyVideoDecoder(
                        mimeType = header.mimeType,
                        surface = surface,
                        operatingFps = activeConfig.maxFps,
                        onVideoSizeChanged = onVideoSizeChanged
                    )
                    activeVideoDecoder = videoDecoder
                    if (header.initialWidth > 0 && header.initialHeight > 0) {
                        videoDecoder.configure(header.initialWidth, header.initialHeight)
                    }

                    _state.value = ScrcpyState.Streaming(
                        deviceName = header.deviceName.ifBlank { activeConfig.host },
                        width = header.initialWidth,
                        height = header.initialHeight,
                        codecLabel = activeConfig.videoCodec.name,
                        transportLabel = transport
                    )

                    // 启动音频协程（音频失败不影响视频主链路）
                    val audioStream = adbSession.audioStream
                    if (activeConfig.audioEnabled && audioStream != null) {
                        audioJob = launch(Dispatchers.IO) {
                            runCatching {
                                val audioSource = audioStream.source
                                val audioCodecId = ScrcpyDemuxer.readAudioCodecId(audioSource)
                                if (audioCodecId == ScrcpyDemuxer.CODEC_RAW_AUDIO) {
                                    val player = RawPcmAudioPlayer().also { it.start() }
                                    audioPlayer = player
                                    while (isActive) {
                                        val audioFrame = ScrcpyDemuxer.readAudioPacket(audioSource, activeConfig.protocolVersion)
                                        if (!audioFrame.isConfig) {
                                            player.writePcm(audioFrame.data)
                                        }
                                    }
                                } else {
                                    Log.w(TAG, "音频流未启用或非 RAW PCM: $audioCodecId")
                                }
                            }.onFailure { e ->
                                if (e !is CancellationException) {
                                    Log.w(TAG, "音频通道已结束: ${e.message}")
                                }
                            }
                        }
                    }

                    // 主循环：只做高速解包与异步 enqueue，与硬解彻底解耦
                    while (isActive) {
                        if (streamStartedAtMs > 0L &&
                            (attempt > 0 || rapidDropCount > 0) &&
                            SystemClock.elapsedRealtime() - streamStartedAtMs >= STABLE_SESSION_MS
                        ) {
                            attempt = 0
                            rapidDropCount = 0
                        }

                        when (val packet = ScrcpyDemuxer.readVideoPacket(videoSource, activeConfig.protocolVersion)) {
                            is ScrcpyPacket.SessionResize -> {
                                videoDecoder.configure(packet.width, packet.height)
                                _state.value = ScrcpyState.Streaming(
                                    deviceName = header.deviceName.ifBlank { activeConfig.host },
                                    width = packet.width,
                                    height = packet.height,
                                    codecLabel = activeConfig.videoCodec.name,
                                    transportLabel = transport
                                )
                            }
                            is ScrcpyPacket.MediaFrame -> {
                                videoDecoder.enqueue(packet)
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    failure = t
                    Log.w(TAG, "投屏链路中断，准备清理并重连", t)
                    serverHint = adbSession?.awaitShellSummary(300L)
                } finally {
                    activeVideoDecoder = null
                    audioJob?.cancel()
                    runCatching { audioPlayer?.close() }
                    runCatching { videoDecoder?.close() }
                    runCatching { adbSession?.close() }
                }

                if (failure != null && isActive) {
                    attempt++
                    var fallbackNote: String? = null
                    if (streamStartedAtMs > 0L) {
                        val elapsedMs = SystemClock.elapsedRealtime() - streamStartedAtMs
                        if (elapsedMs < RAPID_DROP_THRESHOLD_MS) {
                            rapidDropCount++
                            if (rapidDropCount >= FALLBACK_NO_LOW_LATENCY_AFTER_DROPS &&
                                effectiveConfig.lowLatencyEncoder
                            ) {
                                effectiveConfig = effectiveConfig.copy(lowLatencyEncoder = false)
                                onEffectiveConfigChanged(effectiveConfig)
                                fallbackNote = "关闭编码器低延迟键"
                                Log.w(TAG, "连续快速断连($rapidDropCount 次)，自动关闭 lowLatencyEncoder")
                            } else if (rapidDropCount >= FALLBACK_H264_AFTER_DROPS &&
                                effectiveConfig.videoCodec == ScrcpyVideoCodec.H265
                            ) {
                                effectiveConfig = effectiveConfig.copy(
                                    videoCodec = ScrcpyVideoCodec.H264,
                                    videoBitRate = FALLBACK_H264_BITRATE,
                                    disableBFrames = false,
                                    iFrameIntervalSec = 0
                                )
                                onEffectiveConfigChanged(effectiveConfig)
                                fallbackNote = "自动切 H.264"
                                Log.w(TAG, "连续快速断连($rapidDropCount 次)，自动降级为 H.264 8Mbps")
                            } else if (rapidDropCount >= FALLBACK_NO_AUDIO_AFTER_DROPS &&
                                effectiveConfig.audioEnabled
                            ) {
                                effectiveConfig = effectiveConfig.copy(audioEnabled = false)
                                onEffectiveConfigChanged(effectiveConfig)
                                fallbackNote = "自动关音频"
                                Log.w(TAG, "连续快速断连($rapidDropCount 次)，自动关闭音频重试")
                            }
                        }
                    }

                    val backoff = (INITIAL_RETRY_DELAY_MS shl (attempt - 1).coerceAtMost(4))
                        .coerceAtMost(MAX_RETRY_DELAY_MS)
                    val baseReason = failure.message?.takeIf { it.isNotBlank() } ?: failure.javaClass.simpleName
                    val reason = buildString {
                        append(baseReason)
                        if (!serverHint.isNullOrBlank()) {
                            append(" | [server] ")
                            append(serverHint)
                        }
                        if (!fallbackNote.isNullOrBlank()) {
                            append(" | ")
                            append(fallbackNote)
                        }
                    }
                    _state.value = ScrcpyState.Reconnecting(
                        attempt = attempt,
                        delayMs = backoff,
                        reason = reason
                    )
                    delay(backoff)
                }
            }
        }
    }

    fun stopSessionOnly() {
        sessionJob?.cancel()
        sessionJob = null
        activeVideoDecoder = null
        _state.value = ScrcpyState.Stopped
    }

    fun release() {
        stopSessionOnly()
        scope.cancel()
    }
}
