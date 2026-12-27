package com.isekaicast.scrcpy.adb

import android.content.Context
import android.util.Log
import com.isekaicast.scrcpy.ScrcpyConfig
import kotlinx.coroutines.delay
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 负责通过高速 FastAdbClient（TCP_NODELAY + delayed_ack 突发窗口）推送并拉起手机端 scrcpy-server，
 * 然后使用 forward 模式直接打开 localabstract 音视频流。
 * 同时后台持续消费 server shell 日志流，防止管道阻塞并保留退出时的真实报错。
 */
class ScrcpyAdbSession private constructor(
    private val adbClient: FastAdbClient,
    private val serverShellStream: FastAdbClient.FastAdbStream,
    val videoStream: FastAdbClient.FastAdbStream,
    val audioStream: FastAdbClient.FastAdbStream?
) : Closeable {

    val transportLabel: String get() = adbClient.transportLabel

    private val recentServerLogs = ArrayDeque<String>(MAX_LOG_LINES)
    private val shellExitedLatch = CountDownLatch(1)
    private val logThread = Thread(
        {
            try {
                val source = serverShellStream.source
                while (!Thread.currentThread().isInterrupted) {
                    val line = source.readUtf8Line() ?: break
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) {
                        Log.i(TAG, "[server] $trimmed")
                        synchronized(recentServerLogs) {
                            if (recentServerLogs.size >= MAX_LOG_LINES) {
                                recentServerLogs.removeFirst()
                            }
                            recentServerLogs.addLast(trimmed)
                        }
                    }
                }
            } catch (t: Throwable) {
                if (!Thread.currentThread().isInterrupted) {
                    Log.d(TAG, "server shell log stream ended: ${t.javaClass.simpleName}: ${t.message}")
                }
            } finally {
                shellExitedLatch.countDown()
            }
        },
        "scrcpy-server-log"
    ).apply {
        isDaemon = true
        start()
    }

    /**
     * 等待最多 [timeoutMs] 毫秒以便手机端剩余日志刷完，
     * 优先返回包含关键错误字样的最近一行；若 shell 已退出则返回最后一条非空日志。
     */
    fun awaitShellSummary(timeoutMs: Long = 300L): String? {
        runCatching { shellExitedLatch.await(timeoutMs, TimeUnit.MILLISECONDS) }
        val exited = shellExitedLatch.count == 0L
        val lines = synchronized(recentServerLogs) { recentServerLogs.toList() }
        if (lines.isEmpty()) return null

        val errorLine = lines.lastOrNull { line ->
            val lower = line.lowercase()
            lower.contains("error") ||
                lower.contains("exception") ||
                lower.contains("fatal") ||
                lower.contains("could not") ||
                lower.contains("failed")
        }
        val chosen = errorLine ?: if (exited) lines.last() else return null
        return if (chosen.length > MAX_SUMMARY_LENGTH) {
            chosen.take(MAX_SUMMARY_LENGTH) + "..."
        } else {
            chosen
        }
    }

    companion object {
        private const val TAG = "ScrcpyAdbSession"
        private const val ASSET_SERVER_NAME = "scrcpy-server.jar"
        private const val REMOTE_SERVER_PATH = "/data/local/tmp/scrcpy-server.jar"
        private const val MAX_LOG_LINES = 20
        private const val MAX_SUMMARY_LENGTH = 120

        suspend fun open(
            context: Context,
            config: ScrcpyConfig,
            onStage: (String) -> Unit
        ): ScrcpyAdbSession {
            val localServerFile = extractServerAsset(context)

            onStage("正在连接手机 ADB (${config.host}:${config.port})...")
            val credentials = AdbKeyStore.loadCredentials(context)
            var adbClient = FastAdbClient.connect(
                config.host,
                config.port,
                credentials,
                enableDelayedAck = true
            )

            var shellStream: FastAdbClient.FastAdbStream? = null
            var videoStream: FastAdbClient.FastAdbStream? = null
            var audioStream: FastAdbClient.FastAdbStream? = null

            try {
                onStage("正在推送 scrcpy-server 到手机...")
                try {
                    adbClient.pushFile(localServerFile, REMOTE_SERVER_PATH)
                } catch (e: IOException) {
                    if (adbClient.supportsDelayedAck) {
                        Log.w(TAG, "delayed_ack 模式下推送/打开流被拒，自动回退普通 TCP_NODELAY 模式重试", e)
                        runCatching { adbClient.close() }
                        adbClient = FastAdbClient.connect(
                            config.host,
                            config.port,
                            credentials,
                            enableDelayedAck = false
                        )
                        adbClient.pushFile(localServerFile, REMOTE_SERVER_PATH)
                    } else {
                        throw e
                    }
                }

                val scid = SecureRandom().nextInt(0x7FFFFFFF)
                val scidHex = String.format("%08x", scid)
                val command = buildServerCommand(config, scidHex)
                Log.i(TAG, "Launching server (${adbClient.transportLabel}): $command")

                onStage("正在启动手机端编码服务...")
                shellStream = adbClient.open("shell:$command")

                val socketName = "localabstract:scrcpy_$scidHex"
                videoStream = openAbstractSocketWithRetry(adbClient, socketName, maxAttempts = 40, intervalMs = 80L)

                if (config.audioEnabled) {
                    audioStream = openAbstractSocketWithRetry(adbClient, socketName, maxAttempts = 20, intervalMs = 40L)
                }

                return ScrcpyAdbSession(
                    adbClient = adbClient,
                    serverShellStream = shellStream,
                    videoStream = videoStream,
                    audioStream = audioStream
                )
            } catch (t: Throwable) {
                runCatching { audioStream?.close() }
                runCatching { videoStream?.close() }
                runCatching { shellStream?.close() }
                runCatching { adbClient.close() }
                throw t
            }
        }

        private fun extractServerAsset(context: Context): File {
            val outFile = File(context.cacheDir, ASSET_SERVER_NAME)
            context.assets.open(ASSET_SERVER_NAME).use { input ->
                outFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            if (outFile.length() < 4096) {
                throw IOException("assets/$ASSET_SERVER_NAME 文件异常，请放入官方 scrcpy-server")
            }
            return outFile
        }

        private fun buildServerCommand(config: ScrcpyConfig, scidHex: String): String {
            val codecOptions = buildList {
                if (config.lowLatencyEncoder) {
                    // 对应 scrcpy v4.0+ #6670：实时优先级 + 1 进 1 出低延迟无前瞻编码
                    add("priority=0")
                    add("latency=1")
                }
                if (config.iFrameIntervalSec > 0) {
                    add("i-frame-interval=${config.iFrameIntervalSec}")
                }
                if (config.disableBFrames) {
                    add("max-bframes=0")
                }
            }.joinToString(",")

            val args = mutableListOf(
                "CLASSPATH=$REMOTE_SERVER_PATH",
                "app_process", "/", "com.genymobile.scrcpy.Server",
                config.serverVersion,
                "scid=$scidHex",
                "log_level=info",
                "tunnel_forward=true",
                "control=false",
                "video=true",
                "video_codec=${config.videoCodec.serverArg}",
                "video_bit_rate=${config.videoBitRate}",
                "max_fps=${config.maxFps}",
                "audio=${config.audioEnabled}",
                "send_frame_meta=true",
                "send_device_meta=true",
                "send_codec_meta=true",
                "send_dummy_byte=true",
                // 不修改手机 stay_awake/show_touches 等系统设置，关闭 cleanup 避免 fork 第二个进程及重连删 jar 竞态
                "cleanup=false"
            )
            if (codecOptions.isNotEmpty()) {
                args.add("video_codec_options=$codecOptions")
            }
            if (config.maxSize > 0) {
                args.add("max_size=${config.maxSize}")
            }
            if (config.audioEnabled) {
                // 局域网直传 48kHz 16-bit 立体声 PCM：零编解码延迟，且 TV 端无需打包 libopus
                args.add("audio_codec=raw")
            }
            return args.joinToString(" ")
        }

        private suspend fun openAbstractSocketWithRetry(
            adbClient: FastAdbClient,
            destination: String,
            maxAttempts: Int,
            intervalMs: Long
        ): FastAdbClient.FastAdbStream {
            var lastError: Throwable? = null
            repeat(maxAttempts) {
                try {
                    return adbClient.open(destination)
                } catch (t: Throwable) {
                    lastError = t
                    delay(intervalMs)
                }
            }
            throw IOException("无法连接到手机端 $destination（请确认 scrcpy-server 版本与手机授权）", lastError)
        }
    }

    override fun close() {
        logThread.interrupt()
        runCatching { audioStream?.close() }
        runCatching { videoStream.close() }
        runCatching { serverShellStream.close() }
        runCatching { adbClient.close() }
    }
}
