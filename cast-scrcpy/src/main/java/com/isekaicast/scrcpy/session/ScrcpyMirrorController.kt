package com.isekaicast.scrcpy.session

import android.content.Context
import android.util.Log
import android.view.Surface
import com.isekaicast.scrcpy.ScrcpyConfig
import com.isekaicast.scrcpy.ScrcpyState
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
 * - ADB 建链 & 推送 server
 * - 视频/音频双协程并发解码
 * - 断线指数退避自动重连（不把静止画面误判为断线）
 * - 严格释放 MediaCodec / AudioTrack，防止 2GB 电视内存与硬解槽位泄漏
 */
class ScrcpyMirrorController(
    private val context: Context,
    private val onVideoSizeChanged: (width: Int, height: Int) -> Unit
) {
    companion object {
        private const val TAG = "ScrcpyMirrorController"
        private const val INITIAL_RETRY_DELAY_MS = 1_000L
        private const val MAX_RETRY_DELAY_MS = 10_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var sessionJob: Job? = null

    private val _state = MutableStateFlow<ScrcpyState>(ScrcpyState.Idle)
    val state: StateFlow<ScrcpyState> = _state.asStateFlow()

    fun start(config: ScrcpyConfig, surface: Surface) {
        stopSessionOnly()
        sessionJob = scope.launch {
            var attempt = 0
            while (isActive) {
                var adbSession: ScrcpyAdbSession? = null
                var videoDecoder: LowLatencyVideoDecoder? = null
                var audioPlayer: RawPcmAudioPlayer? = null
                var audioJob: Job? = null

                try {
                    adbSession = ScrcpyAdbSession.open(context, config) { stage ->
                        _state.value = ScrcpyState.Connecting(stage)
                    }

                    val videoSource = adbSession.videoStream.source
                    val header = ScrcpyDemuxer.readVideoHeader(videoSource, config.protocolVersion)
                    attempt = 0 // 建链成功，重置退避计数

                    videoDecoder = LowLatencyVideoDecoder(
                        mimeType = header.mimeType,
                        surface = surface,
                        operatingFps = config.maxFps,
                        onVideoSizeChanged = onVideoSizeChanged
                    )
                    if (header.initialWidth > 0 && header.initialHeight > 0) {
                        videoDecoder.configure(header.initialWidth, header.initialHeight)
                    }

                    _state.value = ScrcpyState.Streaming(
                        deviceName = header.deviceName.ifBlank { config.host },
                        width = header.initialWidth,
                        height = header.initialHeight,
                        codecLabel = config.videoCodec.name
                    )

                    // 启动音频协程（音频失败不影响视频主链路）
                    val audioStream = adbSession.audioStream
                    if (config.audioEnabled && audioStream != null) {
                        audioJob = launch(Dispatchers.IO) {
                            runCatching {
                                val audioSource = audioStream.source
                                val audioCodecId = ScrcpyDemuxer.readAudioCodecId(audioSource)
                                if (audioCodecId == ScrcpyDemuxer.CODEC_RAW_AUDIO) {
                                    audioPlayer = RawPcmAudioPlayer().also { it.start() }
                                    while (isActive) {
                                        val audioFrame = ScrcpyDemuxer.readAudioPacket(audioSource, config.protocolVersion)
                                        if (!audioFrame.isConfig) {
                                            audioPlayer?.writePcm(audioFrame.data)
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

                    // 主循环：持续读取视频包并立即喂入硬解器
                    while (isActive) {
                        when (val packet = ScrcpyDemuxer.readVideoPacket(videoSource, config.protocolVersion)) {
                            is ScrcpyPacket.SessionResize -> {
                                videoDecoder.configure(packet.width, packet.height)
                                _state.value = ScrcpyState.Streaming(
                                    deviceName = header.deviceName.ifBlank { config.host },
                                    width = packet.width,
                                    height = packet.height,
                                    codecLabel = config.videoCodec.name
                                )
                            }
                            is ScrcpyPacket.MediaFrame -> {
                                videoDecoder.decode(packet)
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w(TAG, "投屏链路中断，准备重连", t)
                    attempt++
                    val backoff = (INITIAL_RETRY_DELAY_MS shl (attempt - 1).coerceAtMost(4))
                        .coerceAtMost(MAX_RETRY_DELAY_MS)
                    _state.value = ScrcpyState.Reconnecting(
                        attempt = attempt,
                        delayMs = backoff,
                        reason = t.message ?: t.javaClass.simpleName
                    )
                    delay(backoff)
                } finally {
                    audioJob?.cancel()
                    runCatching { audioPlayer?.close() }
                    runCatching { videoDecoder?.close() }
                    runCatching { adbSession?.close() }
                }
            }
        }
    }

    fun stopSessionOnly() {
        sessionJob?.cancel()
        sessionJob = null
        _state.value = ScrcpyState.Stopped
    }

    fun release() {
        stopSessionOnly()
        scope.cancel()
    }
}
