package app.axiko

import app.axiko.core.WebSocket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** The hub's WebSocket for the Linux desktop: the handshake and the frames a browser sends. */
class WebSocketTest {
    /** A frame as a browser sends it: always masked. */
    private fun masked(opcode: Int, payload: ByteArray, final: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((if (final) 0x80 else 0) or opcode)
        val mask = byteArrayOf(0x12, 0x34, 0x56, 0x78)
        when {
            payload.size < 126 -> out.write(0x80 or payload.size)
            else -> {
                out.write(0x80 or 126)
                out.write(payload.size shr 8)
                out.write(payload.size and 0xff)
            }
        }
        out.write(mask)
        payload.forEachIndexed { index, byte -> out.write(byte.toInt() xor mask[index and 3].toInt()) }
        return out.toByteArray()
    }

    @Test
    fun theAcceptKeyIsTheOneOfTheStandard() {
        // RFC 6455, section 1.3.
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", WebSocket.accept("dGhlIHNhbXBsZSBub25jZQ=="))
    }

    @Test
    fun maskedFramesAreReadWholeAndPingsAnswered() {
        val big = ByteArray(300) { it.toByte() }
        val input = ByteArrayOutputStream().apply {
            write(masked(WebSocket.PING, "hi".toByteArray()))
            write(masked(WebSocket.BINARY, big))
            write(masked(WebSocket.BINARY, byteArrayOf(1, 2), final = false))
            write(masked(0, byteArrayOf(3), final = true))
            write(masked(WebSocket.CLOSE, byteArrayOf(0x03, 0xe8.toByte())))
        }.toByteArray()
        val output = ByteArrayOutputStream()
        val socket = WebSocket(ByteArrayInputStream(input), output)

        val first = socket.read()!!
        assertEquals(WebSocket.BINARY, first.opcode)
        assertArrayEquals(big, first.payload)
        val joined = socket.read()!!
        assertArrayEquals(byteArrayOf(1, 2, 3), joined.payload)
        assertNull(socket.read())

        // The ping was answered with a pong carrying its words, and the close was echoed.
        val sent = output.toByteArray()
        assertEquals(0x80 or WebSocket.PONG, sent[0].toInt() and 0xff)
        assertEquals("hi", String(sent, 2, 2))
        assertEquals(0x80 or WebSocket.CLOSE, sent[4].toInt() and 0xff)
    }

    @Test
    fun longMessagesGetTheLongerLength() {
        val output = ByteArrayOutputStream()
        WebSocket(ByteArrayInputStream(ByteArray(0)), output).send(WebSocket.BINARY, ByteArray(70_000))
        val sent = output.toByteArray()
        assertEquals(127, sent[1].toInt())
        assertEquals(70_000 + 10, sent.size)
    }
}
