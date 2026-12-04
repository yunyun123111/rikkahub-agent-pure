package me.rerere.rikkahub.data.qq

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference

/**
 * Lightweight embedded RFC 6455 WebSocket server for OneBot v11 Reverse WebSocket mode.
 *
 * NapCat / Lagrange / LLOneBot connect inbound to `ws://<phone-ip>:<port><path>` (optionally
 * presenting `Authorization: Bearer <token>` or `?access_token=<token>`). Pure JDK sockets +
 * coroutines — zero extra third-party server dependencies and plain-JVM unit testable.
 */
class OneBotReverseWsServer(
    private val port: Int,
    private val expectedPath: String = "/onebot/v11/ws",
    private val accessToken: String = "",
    private val scope: CoroutineScope,
    private val onConnected: (remoteAddress: String) -> Unit = {},
    private val onDisconnected: (reason: String) -> Unit = {},
    private val onTextMessage: suspend (String) -> Unit,
) {
    private val tag = "OneBotReverseWsServer"

    @Volatile private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private val activeSession = AtomicReference<ClientSession?>(null)

    val localPort: Int get() = serverSocket?.localPort ?: port
    val hasActiveClient: Boolean get() = activeSession.get()?.isOpen == true

    fun start() {
        stop()
        val ss = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress("0.0.0.0", port))
        }
        serverSocket = ss
        acceptJob = scope.launch {
            while (isActive && !ss.isClosed) {
                val socket = try {
                    ss.accept()
                } catch (_: IOException) {
                    break
                }
                launch { handleSocket(socket) }
            }
        }
    }

    suspend fun sendText(text: String): Boolean {
        val session = activeSession.get() ?: return false
        return session.sendFrame(OPCODE_TEXT, text.toByteArray(Charsets.UTF_8))
    }

    fun stop() {
        runCatching { acceptJob?.cancel() }
        acceptJob = null
        activeSession.getAndSet(null)?.close()
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private suspend fun handleSocket(socket: Socket) {
        var session: ClientSession? = null
        try {
            socket.soTimeout = 0
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2 || !parts[0].equals("GET", ignoreCase = true)) {
                writeHttpError(output, 400, "Bad Request")
                return
            }

            val rawTarget = parts[1]
            val qIdx = rawTarget.indexOf('?')
            val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
            val query = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""

            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: return
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }

            if (!matchesPath(path, expectedPath)) {
                writeHttpError(output, 404, "Not Found")
                return
            }
            if (!isAuthorized(headers, query, accessToken)) {
                writeHttpError(output, 401, "Unauthorized")
                return
            }

            val wsKey = headers["sec-websocket-key"]
            val upgrade = headers["upgrade"]
            if (wsKey.isNullOrBlank() || !upgrade.equals("websocket", ignoreCase = true)) {
                writeHttpError(output, 400, "Upgrade Required")
                return
            }

            val acceptKey = computeAcceptKey(wsKey)
            val handshakeResp = buildString {
                append("HTTP/1.1 101 Switching Protocols\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Accept: ").append(acceptKey).append("\r\n\r\n")
            }
            output.write(handshakeResp.toByteArray(Charsets.US_ASCII))
            output.flush()

            session = ClientSession(socket, output)
            activeSession.getAndSet(session)?.close()
            onConnected(socket.inetAddress?.hostAddress ?: "unknown")

            val textAccumulator = ByteArrayOutputStream()
            var readingTextContinuation = false

            while (session.isOpen) {
                val frame = readFrame(input) ?: break
                when (frame.opcode) {
                    OPCODE_TEXT -> {
                        if (frame.fin) {
                            onTextMessage(frame.payload.toString(Charsets.UTF_8))
                        } else {
                            textAccumulator.reset()
                            textAccumulator.write(frame.payload)
                            readingTextContinuation = true
                        }
                    }
                    OPCODE_CONTINUATION -> {
                        if (readingTextContinuation) {
                            textAccumulator.write(frame.payload)
                            if (frame.fin) {
                                readingTextContinuation = false
                                val msg = textAccumulator.toByteArray().toString(Charsets.UTF_8)
                                textAccumulator.reset()
                                onTextMessage(msg)
                            }
                        }
                    }
                    OPCODE_PING -> {
                        session.sendFrame(OPCODE_PONG, frame.payload)
                    }
                    OPCODE_PONG -> Unit
                    OPCODE_CLOSE -> {
                        session.sendFrame(OPCODE_CLOSE, ByteArray(0))
                        break
                    }
                    else -> Unit
                }
            }
        } catch (t: Throwable) {
            runCatching { Log.d(tag, "client session ended: ${t.message}") }
        } finally {
            if (session != null && activeSession.compareAndSet(session, null)) {
                onDisconnected("closed")
            }
            session?.close() ?: runCatching { socket.close() }
        }
    }

    private class ClientSession(
        private val socket: Socket,
        private val output: OutputStream,
    ) {
        private val writeMutex = Mutex()
        @Volatile var isOpen: Boolean = true
            private set

        suspend fun sendFrame(opcode: Int, payload: ByteArray): Boolean {
            if (!isOpen) return false
            return writeMutex.withLock {
                if (!isOpen) return@withLock false
                try {
                    writeUnmaskedFrame(output, opcode, payload)
                    true
                } catch (_: IOException) {
                    close()
                    false
                }
            }
        }

        fun close() {
            isOpen = false
            runCatching { socket.close() }
        }
    }

    internal data class WsFrame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    companion object {
        private const val WS_MAGIC_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        internal const val OPCODE_CONTINUATION = 0x0
        internal const val OPCODE_TEXT = 0x1
        internal const val OPCODE_CLOSE = 0x8
        internal const val OPCODE_PING = 0x9
        internal const val OPCODE_PONG = 0xA
        private const val MAX_PAYLOAD_BYTES = 16 * 1024 * 1024

        internal fun computeAcceptKey(secWebSocketKey: String): String {
            val digest = MessageDigest.getInstance("SHA-1")
                .digest((secWebSocketKey.trim() + WS_MAGIC_GUID).toByteArray(Charsets.US_ASCII))
            return Base64.getEncoder().encodeToString(digest)
        }

        internal fun matchesPath(actualPath: String, expectedPath: String): Boolean {
            val normActual = actualPath.trim().trimEnd('/').ifEmpty { "/" }
            val normExpected = expectedPath.trim().trimEnd('/').ifEmpty { "/" }
            if (normExpected == "/") return true
            return normActual == normExpected || normActual == "$normExpected/event" || normActual == "$normExpected/"
        }

        internal fun isAuthorized(
            headers: Map<String, String>,
            query: String,
            expectedToken: String,
        ): Boolean {
            if (expectedToken.isBlank()) return true
            val auth = headers["authorization"].orEmpty().trim()
            if (auth.equals("Bearer $expectedToken", ignoreCase = false) ||
                auth.equals("Token $expectedToken", ignoreCase = false)
            ) {
                return true
            }
            if (query.isNotEmpty()) {
                for (pair in query.split('&')) {
                    val eq = pair.indexOf('=')
                    if (eq > 0) {
                        val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                        val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                        if (k == "access_token" && v == expectedToken) return true
                    }
                }
            }
            return false
        }

        internal fun writeUnmaskedFrame(output: OutputStream, opcode: Int, payload: ByteArray) {
            output.write(0x80 or (opcode and 0x0F))
            val len = payload.size
            when {
                len <= 125 -> output.write(len)
                len <= 0xFFFF -> {
                    output.write(126)
                    output.write((len ushr 8) and 0xFF)
                    output.write(len and 0xFF)
                }
                else -> {
                    output.write(127)
                    val l = len.toLong()
                    for (shift in 56 downTo 0 step 8) {
                        output.write(((l ushr shift) and 0xFF).toInt())
                    }
                }
            }
            output.write(payload)
            output.flush()
        }

        internal fun readFrame(input: InputStream): WsFrame? {
            val b0 = input.read()
            if (b0 < 0) return null
            val b1 = input.read()
            if (b1 < 0) return null

            val fin = (b0 and 0x80) != 0
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var len = (b1 and 0x7F).toLong()

            if (len == 126L) {
                val hi = readByteOrThrow(input)
                val lo = readByteOrThrow(input)
                len = ((hi shl 8) or lo).toLong()
            } else if (len == 127L) {
                var acc = 0L
                repeat(8) {
                    acc = (acc shl 8) or readByteOrThrow(input).toLong()
                }
                len = acc
            }
            if (len < 0 || len > MAX_PAYLOAD_BYTES) {
                throw IOException("WebSocket payload too large: $len")
            }

            val maskKey = if (masked) {
                ByteArray(4) { readByteOrThrow(input).toByte() }
            } else null

            val payload = ByteArray(len.toInt())
            var readTotal = 0
            while (readTotal < payload.size) {
                val n = input.read(payload, readTotal, payload.size - readTotal)
                if (n < 0) throw EOFException("Unexpected EOF inside WebSocket frame")
                readTotal += n
            }
            if (maskKey != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
                }
            }
            return WsFrame(fin, opcode, payload)
        }

        private fun readByteOrThrow(input: InputStream): Int {
            val b = input.read()
            if (b < 0) throw EOFException("Unexpected EOF")
            return b
        }

        private fun readAsciiLine(input: InputStream): String? {
            val out = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return if (out.size() == 0) null else out.toString("US-ASCII")
                if (b == '\n'.code) break
                if (b != '\r'.code) out.write(b)
            }
            return out.toString("US-ASCII")
        }

        private fun writeHttpError(output: OutputStream, code: Int, reason: String) {
            runCatching {
                val msg = "HTTP/1.1 $code $reason\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"
                output.write(msg.toByteArray(Charsets.US_ASCII))
                output.flush()
            }
        }
    }
}
