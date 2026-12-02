package com.fiepi.media.data.repository.media.proxy

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import com.fiepi.media.data.utils.closeSilently
import com.fiepi.media.data.utils.resolveMimeType
import com.fiepi.media.domain.config.AppConstants
import com.fiepi.media.domain.model.media.MediaFile
import com.fiepi.media.domain.model.source.MediaSource
import com.fiepi.media.domain.model.source.RemoteSource
import com.fiepi.media.domain.model.source.SourceType
import com.fiepi.media.domain.player.CastMediaProxy
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as SmbFile
import com.hierynomus.smbj.transport.tcp.async.AsyncDirectTcpTransportFactory
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.httpMethod
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPReply
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.URLEncoder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.EnumSet
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

class CastMediaServerImpl(
    private val context: Context
) : CastMediaProxy {

    private data class CastItem(
        val id: String,
        val path: String,
        val sourceType: SourceType,
        val remoteSource: RemoteSource? = null,
        val knownSize: Long = -1L,
        val mimeType: String,
        val extraHeaders: Map<String, String> = emptyMap(),
        val smbSession: SmbStreamSession? = null,
        val ftpSession: FtpStreamSession? = null
    ) : AutoCloseable {
        override fun close() {
            smbSession?.closeSilently()
            ftpSession?.closeSilently()
        }
    }

    private var server: EmbeddedServer<*, *>? = null
    private var boundPort: Int = 0

    @Volatile
    private var activeToken: String = ""

    private var currentVideoItem: CastItem? = null
    private val subtitleItems = ConcurrentHashMap<String, CastItem>()
    private val subCounter = AtomicInteger(0)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(AppConstants.REMOTE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(AppConstants.REMOTE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .build()
    }

    private val insecureOkHttpClient: OkHttpClient by lazy {
        val trustManager = @SuppressLint("CustomX509TrustManager") object : X509TrustManager {
            @SuppressLint("TrustAllX509TrustManager")
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            @SuppressLint("TrustAllX509TrustManager")
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustManager), SecureRandom())
        }
        okHttpClient.newBuilder()
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier { _, _ -> true }
            .build()
    }

    private val smbConfig = SmbConfig.builder()
        .withDialects(
            SMB2Dialect.SMB_3_1_1,
            SMB2Dialect.SMB_3_0_2,
            SMB2Dialect.SMB_3_0,
            SMB2Dialect.SMB_2_1,
            SMB2Dialect.SMB_2_0_2,
        )
        .withTimeout(AppConstants.REMOTE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .withSoTimeout(AppConstants.REMOTE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .withBufferSize(4 * 1024 * 1024)
        .withTransportLayerFactory(AsyncDirectTcpTransportFactory())
        .withDfsEnabled(false)
        .withMultiProtocolNegotiate(true)
        .withSigningRequired(false)
        .withEncryptData(false)
        .build()

    @Synchronized
    override fun start(): Int {
        if (server != null && boundPort > 0) return boundPort

        val port = findFreePort()
        boundPort = port
        if (activeToken.isBlank()) {
            activeToken = UUID.randomUUID().toString().replace("-", "")
        }

        server = embeddedServer(CIO, port = port, host = "0.0.0.0") {
            routing {
                get("/cast/{token}/video/{fileName}") {
                    handleVideo(call, isHead = false)
                }
                head("/cast/{token}/video/{fileName}") {
                    handleVideo(call, isHead = true)
                }
                get("/cast/{token}/subtitle/{subId}/{fileName}") {
                    handleSubtitle(call, isHead = false)
                }
                head("/cast/{token}/subtitle/{subId}/{fileName}") {
                    handleSubtitle(call, isHead = true)
                }
            }
        }.apply {
            start(wait = false)
        }
        return boundPort
    }

    @Synchronized
    override fun stop() {
        clearItems()
        activeToken = ""
        val currentServer = server
        server = null
        boundPort = 0
        if (currentServer != null) {
            scope.launch {
                runCatching { currentServer.stop(300, 1000) }
            }
        }
    }

    override fun isRunning(): Boolean = server != null && boundPort > 0

    override fun getLanHost(): String? {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .sortedBy { iface ->
                    val name = iface.name.lowercase()
                    when {
                        name.startsWith("wlan") -> 0
                        name.startsWith("eth") -> 1
                        name.startsWith("ap") -> 2
                        else -> 3
                    }
                }
            for (iface in interfaces) {
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        return@runCatching addr.hostAddress
                    }
                }
            }
            for (iface in interfaces) {
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return@runCatching addr.hostAddress
                    }
                }
            }
            null
        }.getOrNull()
    }

    @Synchronized
    override fun registerVideoAndSubtitles(
        video: MediaFile.Video,
        source: MediaSource
    ): CastMediaProxy.ProxiedCastMedia? {
        if (!isRunning()) start()
        val lanHost = getLanHost() ?: return null

        clearItems()
        activeToken = UUID.randomUUID().toString().replace("-", "")

        val remote = (source as? MediaSource.Remote)?.source
        val videoItem = createCastItem(
            id = "video",
            path = video.path,
            sourceType = video.sourceType,
            remoteSource = remote,
            knownSize = video.size ?: -1L,
            defaultMime = video.mimeType ?: resolveMimeType(video.extension ?: video.name) ?: "video/mp4",
            extraHeaders = video.extraHeaders
        )
        currentVideoItem = videoItem

        val safeVideoFileName = encodeSegment(
            sanitizeFileName(
                name = video.name,
                ext = video.extension
            )
        )
        val videoUrl = "http://$lanHost:$boundPort/cast/$activeToken/video/$safeVideoFileName"

        val proxiedSubtitles = video.externalSubtitles.map { sub ->
            val subRemote = if (remote != null && sub.sourceType == remote.type) remote else null
            registerSubtitleInternal(
                lanHost = lanHost,
                path = sub.path,
                sourceType = sub.sourceType,
                remoteSource = subRemote,
                knownSize = sub.size ?: -1L,
                title = sub.name,
                extension = sub.extension ?: sub.path.substringAfterLast('.', ""),
                language = sub.language
            )
        }

        return CastMediaProxy.ProxiedCastMedia(
            videoUrl = videoUrl,
            videoMimeType = videoItem.mimeType,
            subtitles = proxiedSubtitles
        )
    }

    @Synchronized
    override fun registerExtraSubtitle(
        uriString: String,
        title: String,
        extension: String,
        language: String?
    ): CastMediaProxy.ProxiedSubtitle? {
        if (!isRunning() || activeToken.isBlank()) return null
        val lanHost = getLanHost() ?: return null
        return registerSubtitleInternal(
            lanHost = lanHost,
            path = uriString,
            sourceType = SourceType.External,
            remoteSource = null,
            knownSize = -1L,
            title = title,
            extension = extension,
            language = language
        )
    }

    private fun registerSubtitleInternal(
        lanHost: String,
        path: String,
        sourceType: SourceType,
        remoteSource: RemoteSource?,
        knownSize: Long,
        title: String,
        extension: String,
        language: String?
    ): CastMediaProxy.ProxiedSubtitle {
        val subId = subCounter.incrementAndGet().toString()
        val ext = extension.trimStart('.').ifBlank { "srt" }
        val mime = resolveMimeType(ext) ?: "text/plain; charset=utf-8"
        val item = createCastItem(
            id = subId,
            path = path,
            sourceType = sourceType,
            remoteSource = remoteSource,
            knownSize = knownSize,
            defaultMime = mime
        )
        subtitleItems[subId] = item

        val safeSubFileName = encodeSegment(sanitizeFileName(title, ext))
        val url = "http://$lanHost:$boundPort/cast/$activeToken/subtitle/$subId/$safeSubFileName"
        return CastMediaProxy.ProxiedSubtitle(
            url = url,
            title = title,
            language = language,
            extension = ext,
            originalPath = path
        )
    }

    private fun createCastItem(
        id: String,
        path: String,
        sourceType: SourceType,
        remoteSource: RemoteSource?,
        knownSize: Long,
        defaultMime: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): CastItem {
        val smbSession = if (remoteSource?.type == SourceType.Smb) {
            SmbStreamSession(remoteSource, path, knownSize)
        } else null
        val ftpSession = if (remoteSource?.type == SourceType.Ftp) {
            FtpStreamSession(remoteSource, path, knownSize)
        } else null

        return CastItem(
            id = id,
            path = path,
            sourceType = sourceType,
            remoteSource = remoteSource,
            knownSize = knownSize,
            mimeType = defaultMime,
            extraHeaders = extraHeaders,
            smbSession = smbSession,
            ftpSession = ftpSession
        )
    }

    @Synchronized
    private fun clearItems() {
        val toClose = mutableListOf<AutoCloseable>()
        currentVideoItem?.let { toClose.add(it) }
        currentVideoItem = null
        toClose.addAll(subtitleItems.values)
        subtitleItems.clear()
        if (toClose.isNotEmpty()) {
            scope.launch {
                toClose.forEach { it.closeSilently() }
            }
        }
    }

    private suspend fun handleVideo(call: ApplicationCall, isHead: Boolean) {
        if (call.parameters["token"] != activeToken) {
            call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
            return
        }
        val item = currentVideoItem
        if (item == null) {
            call.respondText("No active cast media", status = HttpStatusCode.NotFound)
            return
        }
        serveCastItem(call, item, isHead)
    }

    private suspend fun handleSubtitle(call: ApplicationCall, isHead: Boolean) {
        if (call.parameters["token"] != activeToken) {
            call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
            return
        }
        val subId = call.parameters["subId"]
        val item = subId?.let { subtitleItems[it] }
        if (item == null) {
            call.respondText("Subtitle not found", status = HttpStatusCode.NotFound)
            return
        }
        serveCastItem(call, item, isHead)
    }

    private suspend fun serveCastItem(call: ApplicationCall, item: CastItem, isHead: Boolean) {
        withContext(Dispatchers.IO) {
            try {
                call.response.header(HttpHeaders.AcceptRanges, "bytes")
                call.response.header("transferMode.dlna.org", "Streaming")
                call.response.header(
                    "contentFeatures.dlna.org",
                    "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
                )

                when {
                    item.smbSession != null -> serveSmb(call, item, item.smbSession, isHead)
                    item.ftpSession != null -> serveFtp(call, item, item.ftpSession, isHead)
                    item.remoteSource?.type == SourceType.WebDav ||
                        item.path.startsWith("http://", ignoreCase = true) ||
                        item.path.startsWith("https://", ignoreCase = true) -> {
                        serveHttpOrWebDav(call, item, isHead)
                    }
                    item.path.startsWith("content://", ignoreCase = true) -> {
                        serveContentUri(call, item, isHead)
                    }
                    else -> serveLocalFile(call, item, isHead)
                }
            } catch (e: Exception) {
                call.respondText(
                    "Cast proxy error: ${e.message}",
                    status = HttpStatusCode.InternalServerError
                )
            }
        }
    }

    private suspend fun serveLocalFile(call: ApplicationCall, item: CastItem, isHead: Boolean) {
        val cleanPath = if (item.path.startsWith("file://")) {
            Uri.parse(item.path).path ?: item.path.removePrefix("file://")
        } else {
            item.path
        }
        val file = File(cleanPath)
        if (!file.exists() || !file.isFile) {
            call.respondText("File not found", status = HttpStatusCode.NotFound)
            return
        }
        val totalLength = file.length()
        call.response.header(HttpHeaders.ContentType, item.mimeType)

        if (isHead || call.request.httpMethod == HttpMethod.Head) {
            call.respond(noBodyContent(totalLength, item.mimeType))
            return
        }

        val range = parseRange(call.request.headers[HttpHeaders.Range], totalLength)
        if (range != null) {
            val (start, end) = range
            val contentLength = end - start + 1
            call.response.header(HttpHeaders.ContentRange, "bytes $start-$end/$totalLength")
            call.response.header(HttpHeaders.ContentLength, contentLength.toString())
            call.respond(
                HttpStatusCode.PartialContent,
                randomAccessContent(file, start, contentLength)
            )
        } else {
            call.response.header(HttpHeaders.ContentLength, totalLength.toString())
            call.respond(
                HttpStatusCode.OK,
                randomAccessContent(file, 0L, totalLength)
            )
        }
    }

    private fun randomAccessContent(
        file: File,
        startOffset: Long,
        contentLength: Long
    ): OutgoingContent.WriteChannelContent = object : OutgoingContent.WriteChannelContent() {
        override val contentLength: Long = contentLength

        override suspend fun writeTo(channel: ByteWriteChannel) {
            withContext(Dispatchers.IO) {
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(startOffset)
                    val buffer = ByteArray(256 * 1024)
                    var remaining = contentLength
                    while (remaining > 0L) {
                        val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                        val read = raf.read(buffer, 0, toRead)
                        if (read <= 0) break
                        channel.writeFully(buffer, 0, read)
                        remaining -= read
                    }
                }
            }
        }
    }

    private suspend fun serveContentUri(call: ApplicationCall, item: CastItem, isHead: Boolean) {
        val uri = Uri.parse(item.path)
        val pfd = context.contentResolver.openFileDescriptor(uri, "r")
        if (pfd == null) {
            call.respondText("Cannot open content URI", status = HttpStatusCode.NotFound)
            return
        }

        val totalLength = pfd.use { descriptor ->
            val statSize = descriptor.statSize
            if (statSize > 0L) statSize else {
                FileInputStream(descriptor.fileDescriptor).channel.size()
            }
        }
        call.response.header(HttpHeaders.ContentType, item.mimeType)

        if (isHead || call.request.httpMethod == HttpMethod.Head) {
            call.respond(noBodyContent(totalLength, item.mimeType))
            return
        }

        val range = parseRange(call.request.headers[HttpHeaders.Range], totalLength)
        val start = range?.first ?: 0L
        val end = range?.second ?: (totalLength - 1)
        val contentLength = (end - start + 1).coerceAtLeast(0L)

        if (range != null) {
            call.response.header(HttpHeaders.ContentRange, "bytes $start-$end/$totalLength")
            call.response.header(HttpHeaders.ContentLength, contentLength.toString())
            call.respond(
                HttpStatusCode.PartialContent,
                contentUriContent(uri, start, contentLength)
            )
        } else {
            call.response.header(HttpHeaders.ContentLength, totalLength.toString())
            call.respond(
                HttpStatusCode.OK,
                contentUriContent(uri, 0L, totalLength)
            )
        }
    }

    private fun contentUriContent(
        uri: Uri,
        startOffset: Long,
        contentLength: Long
    ): OutgoingContent.WriteChannelContent = object : OutgoingContent.WriteChannelContent() {
        override val contentLength: Long = contentLength

        override suspend fun writeTo(channel: ByteWriteChannel) {
            withContext(Dispatchers.IO) {
                val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                    ?: return@withContext
                pfd.use { descriptor ->
                    FileInputStream(descriptor.fileDescriptor).use { fis ->
                        fis.channel.position(startOffset)
                        val buffer = ByteArray(256 * 1024)
                        var remaining = contentLength
                        while (remaining > 0L) {
                            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                            val read = fis.read(buffer, 0, toRead)
                            if (read <= 0) break
                            channel.writeFully(buffer, 0, read)
                            remaining -= read
                        }
                    }
                }
            }
        }
    }

    private suspend fun serveSmb(
        call: ApplicationCall,
        item: CastItem,
        session: SmbStreamSession,
        isHead: Boolean
    ) {
        val shareName = session.source.path?.trim('/')?.substringBefore('/') ?: ""
        var totalLength = session.fileSize
        if (totalLength <= 0L) {
            val diskShare = session.getDiskShare(smbConfig, shareName)
            totalLength = resolveSmbFileSize(diskShare, session.source, session.filePath)
            session.fileSize = totalLength
        }
        call.response.header(HttpHeaders.ContentType, item.mimeType)

        if (isHead || call.request.httpMethod == HttpMethod.Head) {
            call.respond(noBodyContent(totalLength, item.mimeType))
            return
        }

        val range = parseRange(call.request.headers[HttpHeaders.Range], totalLength)
        if (range != null) {
            val (start, end) = range
            val contentLength = end - start + 1
            call.response.header(HttpHeaders.ContentRange, "bytes $start-$end/$totalLength")
            call.response.header(HttpHeaders.ContentLength, contentLength.toString())
            call.respond(
                HttpStatusCode.PartialContent,
                ResilientSmbStreamContent(session, smbConfig, start, end, contentLength)
            )
        } else {
            call.response.header(HttpHeaders.ContentLength, totalLength.toString())
            call.respond(
                HttpStatusCode.OK,
                ResilientSmbStreamContent(session, smbConfig, 0L, totalLength - 1, totalLength)
            )
        }
    }

    private suspend fun serveFtp(
        call: ApplicationCall,
        item: CastItem,
        session: FtpStreamSession,
        isHead: Boolean
    ) {
        var totalLength = session.fileSize
        if (totalLength <= 0L) {
            totalLength = resolveFtpFileSize(session.source, session.filePath)
            session.fileSize = totalLength
        }
        call.response.header(HttpHeaders.ContentType, item.mimeType)

        if (isHead || call.request.httpMethod == HttpMethod.Head) {
            call.respond(noBodyContent(totalLength, item.mimeType))
            return
        }

        val range = parseRange(call.request.headers[HttpHeaders.Range], totalLength)
        if (range != null) {
            val (start, end) = range
            val contentLength = end - start + 1
            call.response.header(HttpHeaders.ContentRange, "bytes $start-$end/$totalLength")
            call.response.header(HttpHeaders.ContentLength, contentLength.toString())
            call.respond(
                HttpStatusCode.PartialContent,
                ResilientFtpStreamContent(session, start, end, contentLength)
            )
        } else {
            call.response.header(HttpHeaders.ContentLength, totalLength.toString())
            call.respond(
                HttpStatusCode.OK,
                ResilientFtpStreamContent(session, 0L, totalLength - 1, totalLength)
            )
        }
    }

    private suspend fun serveHttpOrWebDav(
        call: ApplicationCall,
        item: CastItem,
        isHead: Boolean
    ) {
        val remote = item.remoteSource
        val targetUrl = if (remote?.type == SourceType.WebDav) {
            buildWebDavUrl(remote, item.path)
        } else {
            item.path
        }

        val reqBuilder = Request.Builder().url(targetUrl)
        if (isHead || call.request.httpMethod == HttpMethod.Head) {
            reqBuilder.head()
        } else {
            reqBuilder.get()
            call.request.headers[HttpHeaders.Range]?.let { reqBuilder.header("Range", it) }
        }
        if (remote?.username != null) {
            reqBuilder.header("Authorization", Credentials.basic(remote.username!!, remote.password ?: ""))
        }
        item.extraHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }

        val client = if (remote?.useHttps == true && remote.trustInsecureCertificate) {
            insecureOkHttpClient
        } else {
            okHttpClient
        }

        val response = client.newCall(reqBuilder.build()).execute()
        if (!response.isSuccessful && response.code != 206) {
            val code = HttpStatusCode.fromValue(response.code)
            response.close()
            call.respondText("Upstream error: ${response.code}", status = code)
            return
        }

        val upstreamLen = response.header("Content-Length")?.toLongOrNull()
        val upstreamRange = response.header("Content-Range")
        val contentType = response.header("Content-Type") ?: item.mimeType

        call.response.header(HttpHeaders.ContentType, contentType)
        upstreamRange?.let { call.response.header(HttpHeaders.ContentRange, it) }
        upstreamLen?.let { call.response.header(HttpHeaders.ContentLength, it.toString()) }

        if (isHead || call.request.httpMethod == HttpMethod.Head) {
            response.close()
            call.respond(noBodyContent(upstreamLen ?: 0L, contentType))
            return
        }

        val status = if (response.code == 206) HttpStatusCode.PartialContent else HttpStatusCode.OK
        call.respond(
            status,
            object : OutgoingContent.WriteChannelContent() {
                override val contentLength: Long? = upstreamLen
                override suspend fun writeTo(channel: ByteWriteChannel) {
                    withContext(Dispatchers.IO) {
                        response.use { resp ->
                            val stream = resp.body.byteStream()
                            val buffer = ByteArray(256 * 1024)
                            while (true) {
                                val read = stream.read(buffer)
                                if (read <= 0) break
                                channel.writeFully(buffer, 0, read)
                            }
                        }
                    }
                }
            }
        )
    }

    private fun buildWebDavUrl(source: RemoteSource, filePath: String): String {
        return URLBuilder().apply {
            protocol = if (source.useHttps) URLProtocol.HTTPS else URLProtocol.HTTP
            host = source.host
            source.port?.let { port = it }
            val cleanPath = filePath.trim('/')
            if (cleanPath.isNotEmpty()) {
                pathSegments = cleanPath.split("/")
            }
        }.buildString()
    }

    private fun noBodyContent(length: Long, mime: String): OutgoingContent.NoContent =
        object : OutgoingContent.NoContent() {
            override val contentLength: Long? = if (length >= 0L) length else null
            override val contentType: ContentType? = runCatching { ContentType.parse(mime) }.getOrNull()
            override val status: HttpStatusCode = HttpStatusCode.OK
        }

    private fun resolveSmbFileSize(
        diskShare: DiskShare,
        source: RemoteSource,
        filePath: String
    ): Long {
        val shareName = source.path?.trim('/')?.substringBefore('/') ?: ""
        val baseSubPath = source.path?.trim('/')?.substringAfter('/', "") ?: ""
        val cleanPath = filePath.trim('/')
        val relativePath = if (cleanPath.isEmpty()) {
            baseSubPath
        } else {
            cleanPath.removePrefix(shareName).trim('/')
        }.replace('/', '\\')

        var file: SmbFile? = null
        try {
            file = diskShare.openFile(
                relativePath,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
                SMB2CreateDisposition.FILE_OPEN,
                null
            )
            return file.fileInformation.standardInformation.endOfFile
        } finally {
            file?.closeSilently()
        }
    }

    private fun resolveFtpFileSize(source: RemoteSource, filePath: String): Long {
        val tempClient = FTPClient().apply {
            controlEncoding = "UTF-8"
            connectTimeout = AppConstants.REMOTE_TIMEOUT_MS.toInt()
            defaultTimeout = AppConstants.REMOTE_TIMEOUT_MS.toInt()
        }
        return try {
            tempClient.connect(source.host, source.port ?: 21)
            if (!FTPReply.isPositiveCompletion(tempClient.replyCode)) return -1L
            val loginSuccess = if (source.username != null) {
                tempClient.login(source.username, source.password ?: "")
            } else {
                tempClient.login("anonymous", "")
            }
            if (!loginSuccess) return -1L
            tempClient.setFileType(FTP.BINARY_FILE_TYPE)
            tempClient.enterLocalPassiveMode()
            if (tempClient.sendCommand("SIZE", filePath) == FTPReply.FILE_STATUS) {
                tempClient.replyString.trim().substringAfterLast(' ').toLongOrNull() ?: -1L
            } else {
                val parent = filePath.substringBeforeLast('/', "").ifEmpty { "/" }
                val name = filePath.substringAfterLast('/')
                tempClient.listFiles(parent)
                    .firstOrNull { it.name == name && !it.isDirectory }?.size ?: -1L
            }
        } catch (_: Exception) {
            -1L
        } finally {
            runCatching {
                if (tempClient.isConnected) {
                    tempClient.logout()
                    tempClient.disconnect()
                }
            }
        }
    }

    private fun parseRange(rangeHeader: String?, totalLength: Long): Pair<Long, Long>? {
        if (totalLength <= 0L) return null
        if (rangeHeader.isNullOrBlank() || !rangeHeader.startsWith("bytes=")) return null

        val rangeValue = rangeHeader.removePrefix("bytes=").split("-")
        if (rangeValue.size != 2) return null

        val start = rangeValue[0].toLongOrNull() ?: 0L
        val end = rangeValue[1].toLongOrNull() ?: (totalLength - 1)

        val validStart = start.coerceIn(0L, totalLength - 1)
        val validEnd = end.coerceIn(validStart, totalLength - 1)
        return Pair(validStart, validEnd)
    }

    private fun sanitizeFileName(name: String, ext: String?): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[?#]"), "_")
            .ifBlank { "media" }
        val cleanExt = ext?.trimStart('.')?.takeIf { it.isNotBlank() }
        return if (cleanExt != null && !base.endsWith(".$cleanExt", ignoreCase = true)) {
            "$base.$cleanExt"
        } else {
            base
        }
    }

    private fun encodeSegment(segment: String): String {
        return URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
    }

    private fun findFreePort(): Int = ServerSocket(0).use { it.localPort }
}
