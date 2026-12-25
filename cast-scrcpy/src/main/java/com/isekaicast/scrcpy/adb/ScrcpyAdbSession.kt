package com.isekaicast.scrcpy.adb

import android.content.Context
import android.util.Log
import com.isekaicast.scrcpy.ScrcpyConfig
import dadb.AdbStream
import dadb.Dadb
import kotlinx.coroutines.delay
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.security.SecureRandom

/**
 * 负责通过 ADB over TCP/IP 推送并拉起手机端 scrcpy-server，
 * 然后使用 forward 模式直接打开 localabstract 音视频流。
 */
class ScrcpyAdbSession private constructor(
    private val dadb: Dadb,
    private val serverShellStream: AdbStream,
    val videoStream: AdbStream,
    val audioStream: AdbStream?
) : Closeable {

    companion object {
        private const val TAG = "ScrcpyAdbSession"
        private const val ASSET_SERVER_NAME = "scrcpy-server.jar"
        private const val REMOTE_SERVER_PATH = "/data/local/tmp/scrcpy-server.jar"

        suspend fun open(
            context: Context,
            config: ScrcpyConfig,
            onStage: (String) -> Unit
        ): ScrcpyAdbSession {
            val localServerFile = extractServerAsset(context)

            onStage("正在连接手机 ADB (${config.host}:${config.port})...")
            val keyPair = AdbKeyStore.loadOrCreate(context)
            val dadb = Dadb.create(config.host, config.port, keyPair)

            var shellStream: AdbStream? = null
            var videoStream: AdbStream? = null
            var audioStream: AdbStream? = null

            try {
                onStage("正在推送 scrcpy-server 到手机...")
                dadb.push(localServerFile, REMOTE_SERVER_PATH)

                val scid = SecureRandom().nextInt(0x7FFFFFFF)
                val scidHex = String.format("%08x", scid)
                val command = buildServerCommand(config, scidHex)
                Log.i(TAG, "Launching server: $command")

                onStage("正在启动手机端编码服务...")
                shellStream = dadb.open("shell:$command")

                val socketName = "localabstract:scrcpy_$scidHex"
                videoStream = openAbstractSocketWithRetry(dadb, socketName, maxAttempts = 40, intervalMs = 100L)

                if (config.audioEnabled) {
                    audioStream = openAbstractSocketWithRetry(dadb, socketName, maxAttempts = 20, intervalMs = 50L)
                }

                return ScrcpyAdbSession(
                    dadb = dadb,
                    serverShellStream = shellStream,
                    videoStream = videoStream,
                    audioStream = audioStream
                )
            } catch (t: Throwable) {
                runCatching { audioStream?.close() }
                runCatching { videoStream?.close() }
                runCatching { shellStream?.close() }
                runCatching { dadb.close() }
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
                add("i-frame-interval=${config.iFrameIntervalSec}")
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
                "video_codec_options=$codecOptions",
                "audio=${config.audioEnabled}",
                "send_frame_meta=true",
                "send_device_meta=true",
                "send_codec_meta=true",
                "send_dummy_byte=true",
                "cleanup=true"
            )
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
            dadb: Dadb,
            destination: String,
            maxAttempts: Int,
            intervalMs: Long
        ): AdbStream {
            var lastError: Throwable? = null
            repeat(maxAttempts) {
                try {
                    return dadb.open(destination)
                } catch (t: Throwable) {
                    lastError = t
                    delay(intervalMs)
                }
            }
            throw IOException("无法连接到手机端 $destination（请确认 scrcpy-server 版本与手机授权）", lastError)
        }
    }

    override fun close() {
        runCatching { audioStream?.close() }
        runCatching { videoStream.close() }
        runCatching { serverShellStream.close() }
        runCatching { dadb.close() }
    }
}
