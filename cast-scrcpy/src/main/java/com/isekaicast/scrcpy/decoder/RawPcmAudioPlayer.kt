package com.isekaicast.scrcpy.decoder

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import java.io.Closeable

/**
 * 极简低延迟 Raw PCM 播放器（匹配 scrcpy audio_codec=raw：48kHz, 16-bit, Stereo）。
 * 优势：零编解码延迟，无需给电视 APK 增加 libopus 等原生库。
 */
class RawPcmAudioPlayer : Closeable {

    companion object {
        private const val TAG = "RawPcmAudioPlayer"
        private const val SAMPLE_RATE = 48_000
        private const val BYTES_PER_MS = SAMPLE_RATE * 2 * 2 / 1000 // 192 bytes/ms
        private const val MAX_DRIFT_DROP_MS = 45L
    }

    private var audioTrack: AudioTrack? = null
    private var lastWriteElapsedMs: Long = 0L

    fun start() {
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(BYTES_PER_MS * 20)

        val targetBuf = minBuf.coerceAtLeast(BYTES_PER_MS * 32).coerceAtMost(maxOf(minBuf, BYTES_PER_MS * 40))

        val track = try {
            buildAudioTrack(targetBuf, AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        } catch (t: Throwable) {
            Log.w(TAG, "LOW_LATENCY AudioTrack 创建失败，降级为普通模式", t)
            buildAudioTrack(targetBuf, AudioTrack.PERFORMANCE_MODE_NONE)
        }

        track.play()
        audioTrack = track
        Log.i(TAG, "AudioTrack started, buffer=${targetBuf}B (~${targetBuf / BYTES_PER_MS}ms)")
    }

    private fun buildAudioTrack(bufferSizeBytes: Int, performanceMode: Int): AudioTrack {
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bufferSizeBytes)
            .setPerformanceMode(performanceMode)
            .build()
    }

    fun writePcm(pcmBytes: ByteArray) {
        val track = audioTrack ?: return
        if (pcmBytes.isEmpty()) return

        val now = SystemClock.elapsedRealtime()
        // 非阻塞写入：如果底层缓冲满，直接丢弃旧包实现追帧，防止音画滞后越积越大
        val written = track.write(pcmBytes, 0, pcmBytes.size, AudioTrack.WRITE_NON_BLOCKING)
        if (written < pcmBytes.size && lastWriteElapsedMs > 0 && now - lastWriteElapsedMs > MAX_DRIFT_DROP_MS) {
            runCatching { track.flush() }
        }
        lastWriteElapsedMs = now
    }

    override fun close() {
        val track = audioTrack ?: return
        audioTrack = null
        runCatching { track.pause() }
        runCatching { track.flush() }
        runCatching { track.release() }
    }
}
