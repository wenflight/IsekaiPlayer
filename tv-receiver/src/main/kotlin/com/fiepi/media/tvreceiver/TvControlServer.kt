package com.fiepi.media.tvreceiver

import android.os.Build
import com.fiepi.media.cast.protocol.CastCommandRequest
import com.fiepi.media.cast.protocol.CastDeviceInfo
import com.fiepi.media.cast.protocol.CastJson
import com.fiepi.media.cast.protocol.CastLoadRequest
import com.fiepi.media.cast.protocol.ISEKAI_CAST_DEFAULT_PORT
import com.fiepi.media.cast.protocol.ISEKAI_CAST_PROTOCOL_VERSION
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.net.ServerSocket

class TvControlServer(
    private val deviceId: String,
    private val deviceName: String,
    private val player: TvMpvPlayer,
    private val onLoadRequested: () -> Unit
) {
    private var server: EmbeddedServer<*, *>? = null
    var boundPort: Int = ISEKAI_CAST_DEFAULT_PORT
        private set

    fun start(): Int {
        if (server != null) return boundPort

        val port = if (isPortAvailable(ISEKAI_CAST_DEFAULT_PORT)) {
            ISEKAI_CAST_DEFAULT_PORT
        } else {
            ServerSocket(0).use { it.localPort }
        }
        boundPort = port

        server = embeddedServer(CIO, port = port, host = "0.0.0.0") {
            routing {
                get("/api/info") {
                    val info = CastDeviceInfo(
                        id = deviceId,
                        name = deviceName,
                        port = boundPort,
                        protocolVersion = ISEKAI_CAST_PROTOCOL_VERSION,
                        appVersion = Build.VERSION.RELEASE ?: "TV"
                    )
                    call.respondText(
                        CastJson.encodeToString(CastDeviceInfo.serializer(), info),
                        ContentType.Application.Json,
                        HttpStatusCode.OK
                    )
                }

                get("/api/state") {
                    val state = player.state.value
                    call.respondText(
                        CastJson.encodeToString(com.fiepi.media.cast.protocol.CastPlaybackState.serializer(), state),
                        ContentType.Application.Json,
                        HttpStatusCode.OK
                    )
                }

                post("/api/load") {
                    val body = call.receiveText()
                    val req = CastJson.decodeFromString(CastLoadRequest.serializer(), body)
                    onLoadRequested()
                    val state = player.load(req)
                    call.respondText(
                        CastJson.encodeToString(com.fiepi.media.cast.protocol.CastPlaybackState.serializer(), state),
                        ContentType.Application.Json,
                        HttpStatusCode.OK
                    )
                }

                post("/api/command") {
                    val body = call.receiveText()
                    val cmd = CastJson.decodeFromString(CastCommandRequest.serializer(), body)
                    val state = player.executeCommand(cmd)
                    call.respondText(
                        CastJson.encodeToString(com.fiepi.media.cast.protocol.CastPlaybackState.serializer(), state),
                        ContentType.Application.Json,
                        HttpStatusCode.OK
                    )
                }
            }
        }.apply {
            start(wait = false)
        }

        return boundPort
    }

    fun stop() {
        server?.stop(300, 1000)
        server = null
    }

    private fun isPortAvailable(port: Int): Boolean {
        return runCatching {
            ServerSocket(port).use { true }
        }.getOrDefault(false)
    }
}
