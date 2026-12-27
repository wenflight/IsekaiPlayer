package com.isekaicast.scrcpy.adb

import android.util.Log
import okio.BufferedSource
import okio.buffer
import okio.source
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 面向低延迟无线投屏优化的纯 Kotlin ADB-over-TCP 客户端：
 * 1. 显式开启 TCP_NODELAY（消除 Nagle + Delayed-ACK 40ms 停顿）与大缓冲；
 * 2. 协商 A_VERSION_SKIP_CHECKSUM (0x01000001)，免除每包逐字节 CRC 校验 CPU 开销；
 * 3. 协商并完整实现 Android 13+ delayed_ack 突发流控窗口（4MB 初始窗口 + 批量 ACK），
 *    彻底消除传统 ADB 一包一停等（stop-and-wait）的 Wi-Fi RTT 吞吐瓶颈；
 * 4. 独立 reader 守护线程异步解复用并立即回发 ACK，杜绝下游硬解反压阻塞控制与音频流。
 */
class FastAdbClient private constructor(
    private val socket: Socket,
    private val input: BufferedInputStream,
    private val output: BufferedOutputStream,
    private val skipChecksum: Boolean,
    private val maxPayloadSize: Int,
    val supportsDelayedAck: Boolean
) : Closeable {

    val transportLabel: String = if (supportsDelayedAck) {
        "ADB Burst (delayed_ack)"
    } else {
        "ADB TCP_NODELAY"
    }

    private val writeLock = Any()
    private val closed = AtomicBoolean(false)
    private val nextLocalId = AtomicInteger(1)
    private val streams = ConcurrentHashMap<Int, FastAdbStream>()

    @Volatile
    private var readerFailure: Throwable? = null

    private val readerThread = Thread(
        {
            try {
                val headerBuf = ByteArray(HEADER_SIZE)
                while (!closed.get()) {
                    val header = readPacketHeader(input, headerBuf) ?: break
                    val payload = if (header.dataLength > 0) {
                        if (header.dataLength > MAX_ACCEPTED_PAYLOAD) {
                            throw IOException("异常 ADB payload 长度: ${header.dataLength}")
                        }
                        ByteArray(header.dataLength).also { readFully(input, it, 0, it.size) }
                    } else {
                        EMPTY_BYTES
                    }
                    dispatchIncoming(header, payload)
                }
            } catch (t: Throwable) {
                if (!closed.get()) {
                    readerFailure = t
                    Log.w(TAG, "ADB reader ended: ${t.javaClass.simpleName}: ${t.message}")
                }
            } finally {
                val cause = readerFailure ?: EOFException("ADB connection closed")
                for (stream in streams.values) {
                    stream.onTransportClosed(cause)
                }
                streams.clear()
            }
        },
        "scrcpy-adb-reader"
    ).apply {
        isDaemon = true
        start()
    }

    private fun dispatchIncoming(header: AdbHeader, payload: ByteArray) {
        val localId = header.arg1
        val stream = streams[localId] ?: run {
            if (header.command == CMD_WRTE || header.command == CMD_OKAY) {
                // 收到未知/已关闭流的包，静默回复 CLSE 防止对端挂起
                runCatching { sendFrame(CMD_CLSE, 0, header.arg0, null, 0, 0) }
            }
            return
        }

        when (header.command) {
            CMD_OKAY -> {
                val ackedBytes = if (payload.size == 4) {
                    readIntLe(payload, 0)
                } else {
                    0
                }
                stream.onOkay(remoteId = header.arg0, ackedBytes = ackedBytes)
            }
            CMD_WRTE -> {
                if (payload.isNotEmpty()) {
                    stream.enqueueIncoming(payload)
                    if (supportsDelayedAck) {
                        val toAck = stream.accumulateAndTakeAck(payload.size, DELAYED_ACK_BATCH_BYTES)
                        if (toAck > 0) {
                            sendOkayWithAck(localId, stream.remoteId, toAck)
                        }
                    } else {
                        sendFrame(CMD_OKAY, localId, stream.remoteId, null, 0, 0)
                    }
                } else if (!supportsDelayedAck) {
                    sendFrame(CMD_OKAY, localId, stream.remoteId, null, 0, 0)
                }
            }
            CMD_CLSE -> {
                streams.remove(localId)
                stream.onRemoteClose()
                if (header.arg0 != 0) {
                    runCatching { sendFrame(CMD_CLSE, localId, header.arg0, null, 0, 0) }
                }
            }
        }
    }

    fun open(destination: String): FastAdbStream {
        if (closed.get()) {
            throw IOException("ADB connection is closed", readerFailure)
        }
        val localId = nextLocalId.getAndIncrement()
        val stream = FastAdbStream(localId, destination)
        streams[localId] = stream

        val destBytes = (destination + "\u0000").toByteArray(StandardCharsets.UTF_8)
        val openArg1 = if (supportsDelayedAck) INITIAL_DELAYED_ACK_BYTES else 0
        try {
            sendFrame(CMD_OPEN, localId, openArg1, destBytes, 0, destBytes.size)
        } catch (t: Throwable) {
            streams.remove(localId)
            throw t
        }

        if (!stream.awaitOpen(OPEN_TIMEOUT_MS)) {
            streams.remove(localId)
            throw IOException("打开 ADB 流超时: $destination", readerFailure)
        }
        stream.openError?.let {
            streams.remove(localId)
            throw it
        }
        return stream
    }

    /**
     * 通过同一条连接打开 sync: 通道推送文件到手机端（64KB 分块突发传输）。
     */
    fun pushFile(localFile: File, remotePath: String, mode: Int = DEFAULT_FILE_MODE) {
        val syncStream = open("sync:")
        try {
            val remoteSpec = "$remotePath,$mode".toByteArray(StandardCharsets.UTF_8)
            syncStream.write(buildSyncHeader("SEND", remoteSpec.size))
            syncStream.write(remoteSpec)

            val chunkLimit = minOf(SYNC_DATA_MAX_SIZE, maxPayloadSize - 8).coerceAtLeast(1024)
            val dataBuf = ByteArray(8 + chunkLimit)
            dataBuf[0] = 'D'.code.toByte()
            dataBuf[1] = 'A'.code.toByte()
            dataBuf[2] = 'T'.code.toByte()
            dataBuf[3] = 'A'.code.toByte()

            localFile.inputStream().use { fis ->
                while (true) {
                    val read = fis.read(dataBuf, 8, chunkLimit)
                    if (read <= 0) break
                    writeIntLe(dataBuf, 4, read)
                    syncStream.write(dataBuf, 0, 8 + read)
                }
            }

            val mtimeSec = (localFile.lastModified() / 1000L).toInt()
            syncStream.write(buildSyncHeader("DONE", mtimeSec))

            val src = syncStream.source
            val status = src.readUtf8(4)
            val respLen = src.readIntLe()
            if (status == "FAIL") {
                val msg = if (respLen > 0) src.readUtf8(respLen.toLong()) else "sync FAIL"
                throw IOException("推送 $remotePath 失败: $msg")
            }
            if (status != "OKAY") {
                throw IOException("推送 $remotePath 收到异常响应: $status ($respLen)")
            }
            runCatching { syncStream.write(buildSyncHeader("QUIT", 0)) }
        } finally {
            syncStream.close()
        }
    }

    private fun sendOkayWithAck(localId: Int, remoteId: Int, ackedBytes: Int) {
        if (ackedBytes <= 0) return
        val payload = ByteArray(4)
        writeIntLe(payload, 0, ackedBytes)
        runCatching { sendFrame(CMD_OKAY, localId, remoteId, payload, 0, 4) }
    }

    private fun sendFrame(
        command: Int,
        arg0: Int,
        arg1: Int,
        payload: ByteArray?,
        offset: Int,
        length: Int,
        forceChecksum: Boolean = false
    ) {
        val checksum = if (payload != null && length > 0 && (forceChecksum || !skipChecksum)) {
            payloadChecksum(payload, offset, length)
        } else {
            0
        }
        synchronized(writeLock) {
            if (closed.get()) throw IOException("ADB connection closed")
            val hdr = ByteArray(HEADER_SIZE)
            writeIntLe(hdr, 0, command)
            writeIntLe(hdr, 4, arg0)
            writeIntLe(hdr, 8, arg1)
            writeIntLe(hdr, 12, length)
            writeIntLe(hdr, 16, checksum)
            writeIntLe(hdr, 20, command xor -1)
            output.write(hdr)
            if (payload != null && length > 0) {
                output.write(payload, offset, length)
            }
            output.flush()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        readerThread.interrupt()
        runCatching { socket.close() }
        val err = EOFException("ADB connection closed")
        for (stream in streams.values) {
            stream.onTransportClosed(err)
        }
        streams.clear()
    }

    inner class FastAdbStream internal constructor(
        val localId: Int,
        private val destination: String
    ) : Closeable {
        @Volatile
        internal var remoteId: Int = 0

        @Volatile
        internal var openError: Throwable? = null

        private val openLatch = CountDownLatch(1)
        private val opened = AtomicBoolean(false)
        private val localClosed = AtomicBoolean(false)
        private val remoteClosed = AtomicBoolean(false)

        private val incomingQueue = LinkedBlockingQueue<ByteArray>()
        private val unackedBytes = AtomicInteger(0)

        private val writeWindowLock = Object()
        private var availableSendBytes: Long = 0L
        private var legacyReadyForWrite: Boolean = false

        private val queueInputStream = object : InputStream() {
            private var current: ByteArray? = null
            private var pos: Int = 0

            override fun read(): Int {
                val single = ByteArray(1)
                val n = read(single, 0, 1)
                return if (n <= 0) -1 else single[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                while (true) {
                    val cur = current
                    if (cur != null && pos < cur.size) {
                        val copy = minOf(len, cur.size - pos)
                        System.arraycopy(cur, pos, b, off, copy)
                        pos += copy
                        if (pos >= cur.size) {
                            current = null
                            pos = 0
                            maybeFlushPendingAck()
                        }
                        return copy
                    }
                    if (localClosed.get()) return -1
                    // 排空队列前顺手把已收到的字节 ACK 掉，确保手机 adbd 发送窗口持续满额
                    maybeFlushPendingAck(forceWhenEmpty = true)
                    val next = try {
                        incomingQueue.take()
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return -1
                    }
                    if (next === EOF_SENTINEL) {
                        incomingQueue.offer(EOF_SENTINEL)
                        return -1
                    }
                    current = next
                    pos = 0
                }
            }

            override fun close() {
                this@FastAdbStream.close()
            }
        }

        val source: BufferedSource = queueInputStream.source().buffer()

        internal fun awaitOpen(timeoutMs: Long): Boolean {
            return openLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
        }

        internal fun onOkay(remoteId: Int, ackedBytes: Int) {
            if (opened.compareAndSet(false, true)) {
                this.remoteId = remoteId
                synchronized(writeWindowLock) {
                    if (supportsDelayedAck) {
                        availableSendBytes += ackedBytes.toLong()
                    } else {
                        legacyReadyForWrite = true
                    }
                    writeWindowLock.notifyAll()
                }
                openLatch.countDown()
                return
            }
            synchronized(writeWindowLock) {
                if (supportsDelayedAck) {
                    availableSendBytes += ackedBytes.toLong()
                } else {
                    legacyReadyForWrite = true
                }
                writeWindowLock.notifyAll()
            }
        }

        internal fun enqueueIncoming(data: ByteArray) {
            incomingQueue.offer(data)
        }

        internal fun accumulateAndTakeAck(addedBytes: Int, threshold: Int): Int {
            val total = unackedBytes.addAndGet(addedBytes)
            if (total >= threshold) {
                return unackedBytes.getAndSet(0)
            }
            return 0
        }

        private fun maybeFlushPendingAck(forceWhenEmpty: Boolean = false) {
            if (!supportsDelayedAck || localClosed.get() || remoteClosed.get()) return
            val pending = unackedBytes.get()
            if (pending <= 0) return
            val shouldFlush = pending >= DELAYED_ACK_CONSUMER_FLUSH_BYTES ||
                (forceWhenEmpty && incomingQueue.isEmpty())
            if (shouldFlush) {
                val acked = unackedBytes.getAndSet(0)
                if (acked > 0) {
                    sendOkayWithAck(localId, remoteId, acked)
                }
            }
        }

        internal fun onRemoteClose() {
            remoteClosed.set(true)
            if (opened.compareAndSet(false, true)) {
                openError = IOException("ADB 流被手机端拒绝或关闭 ($destination, delayedAck=$supportsDelayedAck)")
                openLatch.countDown()
            }
            synchronized(writeWindowLock) {
                writeWindowLock.notifyAll()
            }
            incomingQueue.offer(EOF_SENTINEL)
        }

        internal fun onTransportClosed(cause: Throwable) {
            remoteClosed.set(true)
            if (opened.compareAndSet(false, true)) {
                openError = cause
                openLatch.countDown()
            }
            synchronized(writeWindowLock) {
                writeWindowLock.notifyAll()
            }
            incomingQueue.offer(EOF_SENTINEL)
        }

        fun write(data: ByteArray, offset: Int = 0, length: Int = data.size) {
            var pos = offset
            val end = offset + length
            while (pos < end) {
                val chunk = minOf(maxPayloadSize, end - pos)
                synchronized(writeWindowLock) {
                    if (supportsDelayedAck) {
                        while (availableSendBytes <= 0L && !localClosed.get() && !remoteClosed.get()) {
                            writeWindowLock.wait(1000L)
                        }
                        if (localClosed.get() || remoteClosed.get()) {
                            throw IOException("ADB stream closed during write")
                        }
                        val allowed = minOf(chunk.toLong(), availableSendBytes).toInt()
                        availableSendBytes -= allowed.toLong()
                        sendFrame(CMD_WRTE, localId, remoteId, data, pos, allowed)
                        pos += allowed
                    } else {
                        while (!legacyReadyForWrite && !localClosed.get() && !remoteClosed.get()) {
                            writeWindowLock.wait(1000L)
                        }
                        if (localClosed.get() || remoteClosed.get()) {
                            throw IOException("ADB stream closed during write")
                        }
                        legacyReadyForWrite = false
                        sendFrame(CMD_WRTE, localId, remoteId, data, pos, chunk)
                        pos += chunk
                    }
                }
            }
        }

        override fun close() {
            if (!localClosed.compareAndSet(false, true)) return
            streams.remove(localId)
            incomingQueue.offer(EOF_SENTINEL)
            synchronized(writeWindowLock) {
                writeWindowLock.notifyAll()
            }
            if (!remoteClosed.get() && opened.get() && !closed.get()) {
                runCatching { sendFrame(CMD_CLSE, localId, remoteId, null, 0, 0) }
            }
        }
    }

    private data class AdbHeader(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val dataLength: Int
    )

    companion object {
        private const val TAG = "FastAdbClient"

        private const val CMD_AUTH = 0x48545541 // "AUTH"
        private const val CMD_CNXN = 0x4E584E43 // "CNXN"
        private const val CMD_OPEN = 0x4E45504F // "OPEN"
        private const val CMD_OKAY = 0x59414B4F // "OKAY"
        private const val CMD_CLSE = 0x45534C43 // "CLSE"
        private const val CMD_WRTE = 0x45545257 // "WRTE"

        private const val AUTH_TYPE_TOKEN = 1
        private const val AUTH_TYPE_SIGNATURE = 2
        private const val AUTH_TYPE_RSAPUBLICKEY = 3

        private const val A_VERSION_SKIP_CHECKSUM = 0x01000001
        private const val MAX_PAYLOAD_SIZE = 1024 * 1024 // 1MB
        private const val MAX_ACCEPTED_PAYLOAD = 2 * 1024 * 1024
        private const val HEADER_SIZE = 24

        // delayed_ack 流控窗口：初始 4MB 突发额度，每 64KB 批量 ACK（读空队列时立即补发）
        private const val INITIAL_DELAYED_ACK_BYTES = 4 * 1024 * 1024
        private const val DELAYED_ACK_BATCH_BYTES = 64 * 1024
        private const val DELAYED_ACK_CONSUMER_FLUSH_BYTES = 16 * 1024

        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val OPEN_TIMEOUT_MS = 10_000L
        private const val SOCKET_RECV_BUF = 1024 * 1024
        private const val SOCKET_SEND_BUF = 256 * 1024
        private const val INPUT_STREAM_BUF = 256 * 1024
        private const val OUTPUT_STREAM_BUF = 64 * 1024
        private const val SYNC_DATA_MAX_SIZE = 64 * 1024
        private const val DEFAULT_FILE_MODE = 33188 // 0100644

        // 注意：AOSP adbd parse_banner 按 payload 长度构造 std::string_view，末尾不可带 \u0000，
        // 否则最后一个特性名会变成 "delayed_ack\0" 导致协商失败并拒绝 A_OPEN(arg1!=0)。
        private const val CLIENT_BANNER_BURST =
            "host::features=delayed_ack,shell_v2,cmd,stat_v2,ls_v2,fixed_push_mkdir,apex,abb,fixed_push_symlink_timestamp,abb_exec"
        private const val CLIENT_BANNER_LEGACY = "host::"

        private val EMPTY_BYTES = ByteArray(0)
        private val EOF_SENTINEL = ByteArray(0)

        fun connect(
            host: String,
            port: Int,
            credentials: AdbRsaCredentials,
            enableDelayedAck: Boolean = true
        ): FastAdbClient {
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.receiveBufferSize = SOCKET_RECV_BUF
                socket.sendBufferSize = SOCKET_SEND_BUF
                socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)

                val input = BufferedInputStream(socket.getInputStream(), INPUT_STREAM_BUF)
                val output = BufferedOutputStream(socket.getOutputStream(), OUTPUT_STREAM_BUF)

                val banner = if (enableDelayedAck) CLIENT_BANNER_BURST else CLIENT_BANNER_LEGACY
                val bannerBytes = banner.toByteArray(StandardCharsets.UTF_8)
                writeHandshakeFrame(output, CMD_CNXN, A_VERSION_SKIP_CHECKSUM, MAX_PAYLOAD_SIZE, bannerBytes)

                val headerBuf = ByteArray(HEADER_SIZE)
                var sentSignature = false
                var sentPublicKey = false

                while (true) {
                    val hdr = readPacketHeader(input, headerBuf)
                        ?: throw EOFException("ADB 握手阶段连接被关闭")
                    val payload = if (hdr.dataLength > 0) {
                        if (hdr.dataLength > MAX_ACCEPTED_PAYLOAD) {
                            throw IOException("异常 ADB 握手包长度: ${hdr.dataLength}")
                        }
                        ByteArray(hdr.dataLength).also { readFully(input, it, 0, it.size) }
                    } else {
                        EMPTY_BYTES
                    }

                    when (hdr.command) {
                        CMD_AUTH -> {
                            if (hdr.arg0 != AUTH_TYPE_TOKEN) {
                                throw IOException("不支持的 ADB 认证类型: ${hdr.arg0}")
                            }
                            if (!sentSignature) {
                                sentSignature = true
                                val sig = credentials.signToken(payload)
                                writeHandshakeFrame(output, CMD_AUTH, AUTH_TYPE_SIGNATURE, 0, sig)
                            } else if (!sentPublicKey) {
                                sentPublicKey = true
                                // 首次连接需等待用户在手机端点击“一律允许”，此处放开超时
                                writeHandshakeFrame(output, CMD_AUTH, AUTH_TYPE_RSAPUBLICKEY, 0, credentials.publicKeyWithNull)
                            } else {
                                throw IOException("ADB 公钥认证被拒绝，请在手机上确认授权弹窗")
                            }
                        }
                        CMD_CNXN -> {
                            val deviceVersion = hdr.arg0
                            val deviceMaxPayload = hdr.arg1.coerceIn(4096, MAX_PAYLOAD_SIZE)
                            val connStr = String(payload, StandardCharsets.UTF_8)
                            val features = parseFeatures(connStr)
                            val skipChecksum = deviceVersion >= A_VERSION_SKIP_CHECKSUM
                            val supportsDelayedAck = enableDelayedAck && features.contains("delayed_ack")
                            Log.i(
                                TAG,
                                "ADB connected: version=0x${deviceVersion.toString(16)} maxPayload=$deviceMaxPayload skipCrc=$skipChecksum delayedAck=$supportsDelayedAck"
                            )
                            return FastAdbClient(
                                socket = socket,
                                input = input,
                                output = output,
                                skipChecksum = skipChecksum,
                                maxPayloadSize = deviceMaxPayload,
                                supportsDelayedAck = supportsDelayedAck
                            )
                        }
                        else -> throw IOException("ADB 握手收到异常命令: 0x${hdr.command.toString(16)}")
                    }
                }
            } catch (t: Throwable) {
                runCatching { socket.close() }
                throw t
            }
        }

        private fun parseFeatures(connStr: String): Set<String> {
            val clean = connStr.trimEnd('\u0000')
            val body = clean.substringAfter("device::", clean)
            val result = mutableSetOf<String>()
            for (part in body.split(';')) {
                if (part.startsWith("features=")) {
                    val list = part.removePrefix("features=")
                    for (feat in list.split(',')) {
                        val trimmed = feat.trim()
                        if (trimmed.isNotEmpty()) result.add(trimmed)
                    }
                }
            }
            return result
        }

        private fun writeHandshakeFrame(
            output: BufferedOutputStream,
            command: Int,
            arg0: Int,
            arg1: Int,
            payload: ByteArray
        ) {
            val hdr = ByteArray(HEADER_SIZE)
            writeIntLe(hdr, 0, command)
            writeIntLe(hdr, 4, arg0)
            writeIntLe(hdr, 8, arg1)
            writeIntLe(hdr, 12, payload.size)
            writeIntLe(hdr, 16, payloadChecksum(payload, 0, payload.size))
            writeIntLe(hdr, 20, command xor -1)
            output.write(hdr)
            if (payload.isNotEmpty()) {
                output.write(payload)
            }
            output.flush()
        }

        private fun readPacketHeader(input: InputStream, buf: ByteArray): AdbHeader? {
            val first = input.read()
            if (first < 0) return null
            buf[0] = first.toByte()
            readFully(input, buf, 1, HEADER_SIZE - 1)
            val command = readIntLe(buf, 0)
            val arg0 = readIntLe(buf, 4)
            val arg1 = readIntLe(buf, 8)
            val dataLength = readIntLe(buf, 12)
            return AdbHeader(command, arg0, arg1, dataLength)
        }

        private fun readFully(input: InputStream, dest: ByteArray, offset: Int, length: Int) {
            var pos = offset
            val end = offset + length
            while (pos < end) {
                val n = input.read(dest, pos, end - pos)
                if (n < 0) throw EOFException("ADB socket unexpected EOF")
                pos += n
            }
        }

        private fun buildSyncHeader(id: String, value: Int): ByteArray {
            return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
                put(id.toByteArray(StandardCharsets.US_ASCII))
                putInt(value)
            }.array()
        }

        private fun payloadChecksum(payload: ByteArray, offset: Int, length: Int): Int {
            var sum = 0
            val end = offset + length
            for (i in offset until end) {
                sum += payload[i].toInt() and 0xFF
            }
            return sum
        }

        private fun readIntLe(buf: ByteArray, offset: Int): Int {
            return (buf[offset].toInt() and 0xFF) or
                ((buf[offset + 1].toInt() and 0xFF) shl 8) or
                ((buf[offset + 2].toInt() and 0xFF) shl 16) or
                ((buf[offset + 3].toInt() and 0xFF) shl 24)
        }

        private fun writeIntLe(buf: ByteArray, offset: Int, value: Int) {
            buf[offset] = (value and 0xFF).toByte()
            buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
            buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
            buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
        }
    }
}
