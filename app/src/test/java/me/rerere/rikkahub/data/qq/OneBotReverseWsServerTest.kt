package me.rerere.rikkahub.data.qq

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket

class OneBotReverseWsServerTest {

    @Test
    fun `computes RFC 6455 Sec-WebSocket-Accept vector`() {
        assertEquals(
            "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=",
            OneBotReverseWsServer.computeAcceptKey("dGhlIHNhbXBsZSBub25jZQ=="),
        )
    }

    @Test
    fun `validates bearer header and access_token query param`() {
        assertTrue(OneBotReverseWsServer.isAuthorized(emptyMap(), "", ""))
        assertTrue(
            OneBotReverseWsServer.isAuthorized(
                mapOf("authorization" to "Bearer secret_1"),
                "",
                "secret_1",
            )
        )
        assertTrue(
            OneBotReverseWsServer.isAuthorized(
                emptyMap(),
                "foo=1&access_token=secret_1",
                "secret_1",
            )
        )
        assertFalse(
            OneBotReverseWsServer.isAuthorized(
                mapOf("authorization" to "Bearer wrong"),
                "access_token=wrong",
                "secret_1",
            )
        )
    }

    @Test
    fun `matches normalized paths`() {
        assertTrue(OneBotReverseWsServer.matchesPath("/onebot/v11/ws", "/onebot/v11/ws"))
        assertTrue(OneBotReverseWsServer.matchesPath("/onebot/v11/ws/", "/onebot/v11/ws"))
        assertTrue(OneBotReverseWsServer.matchesPath("/onebot/v11/ws/event", "/onebot/v11/ws"))
        assertFalse(OneBotReverseWsServer.matchesPath("/other", "/onebot/v11/ws"))
    }

    @Test
    fun `loopback handshake exchanges masked client frame and unmasked server frame`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val receivedOnServer = CompletableDeferred<String>()
        val connectedSignal = CompletableDeferred<Unit>()

        val server = OneBotReverseWsServer(
            port = 0,
            expectedPath = "/onebot/v11/ws",
            accessToken = "tok123",
            scope = scope,
            onConnected = { connectedSignal.complete(Unit) },
            onTextMessage = { msg -> receivedOnServer.complete(msg) },
        )
        server.start()
        try {
            val port = server.localPort
            Socket("127.0.0.1", port).use { sock ->
                val out = sock.getOutputStream()
                val inp = sock.getInputStream()
                val req = buildString {
                    append("GET /onebot/v11/ws?access_token=tok123 HTTP/1.1\r\n")
                    append("Host: 127.0.0.1:$port\r\n")
                    append("Upgrade: websocket\r\n")
                    append("Connection: Upgrade\r\n")
                    append("Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n")
                    append("Sec-WebSocket-Version: 13\r\n\r\n")
                }
                out.write(req.toByteArray(Charsets.US_ASCII))
                out.flush()

                val respHeader = readHttpResponseHeaders(inp)
                assertTrue(respHeader.startsWith("HTTP/1.1 101"))
                assertTrue(respHeader.contains("s3pPLMBiTxaQ9kYGzzhZRbK+xOo="))

                withTimeout(3_000) { connectedSignal.await() }
                writeMaskedClientFrame(out, OneBotReverseWsServer.OPCODE_TEXT, "hello-ob".toByteArray(Charsets.UTF_8))
                assertEquals("hello-ob", withTimeout(3_000) { receivedOnServer.await() })

                assertTrue(server.sendText("reply-ob"))
                val frame = OneBotReverseWsServer.readFrame(inp)!!
                assertEquals(OneBotReverseWsServer.OPCODE_TEXT, frame.opcode)
                assertEquals("reply-ob", frame.payload.toString(Charsets.UTF_8))
            }
        } finally {
            server.stop()
            scope.cancel()
        }
    }

    private fun readHttpResponseHeaders(inp: InputStream): String {
        val buf = ByteArrayOutputStream()
        var state = 0
        while (true) {
            val b = inp.read()
            if (b < 0) break
            buf.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> break
                else -> 0
            }
        }
        return buf.toString("US-ASCII")
    }

    private fun writeMaskedClientFrame(out: OutputStream, opcode: Int, payload: ByteArray) {
        out.write(0x80 or opcode)
        out.write(0x80 or payload.size)
        val mask = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        out.write(mask)
        val masked = ByteArray(payload.size) { i ->
            (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        }
        out.write(masked)
        out.flush()
    }
}
