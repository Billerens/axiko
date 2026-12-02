package app.axiko.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * The server side of a WebSocket (RFC 6455) over a connection the hub's server has read the
 * request of: the handshake, frames from the browser (always masked), frames to it (never masked).
 */
class WebSocket(private val input: InputStream, private val output: OutputStream) {
    class Frame(val opcode: Int, val payload: ByteArray)

    companion object {
        private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        const val TEXT = 1
        const val BINARY = 2
        const val CLOSE = 8
        const val PING = 9
        const val PONG = 10

        /** The largest message accepted from a browser. */
        private const val LIMIT = 16 * 1024 * 1024

        fun accept(key: String): String =
            java.util.Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key.trim() + GUID).toByteArray()))

        /** Answers the browser's upgrade; [protocol] is one it offered, or null. */
        fun open(input: InputStream, output: OutputStream, key: String, protocol: String?): WebSocket {
            output.write(
                ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: ${accept(key)}\r\n" +
                    (if (protocol != null) "Sec-WebSocket-Protocol: $protocol\r\n" else "") + "\r\n").toByteArray(),
            )
            output.flush()
            return WebSocket(input, output)
        }
    }

    private fun readFully(buffer: ByteArray, length: Int = buffer.size) {
        var got = 0
        while (got < length) {
            val read = input.read(buffer, got, length - got)
            if (read < 0) throw IOException("closed")
            got += read
        }
    }

    private fun byte(): Int = input.read().also { if (it < 0) throw IOException("closed") }

    /** The next whole message, or a control frame; pings are answered here. Null when the browser closed. */
    fun read(): Frame? {
        var message: ByteArrayOutputStream? = null
        var messageType = 0
        while (true) {
            val first = runCatching { byte() }.getOrNull() ?: return null
            val second = byte()
            val final = first and 0x80 != 0
            val opcode = first and 0x0f
            var length = (second and 0x7f).toLong()
            if (length == 126L) length = ((byte() shl 8) or byte()).toLong()
            else if (length == 127L) {
                length = 0
                repeat(8) { length = (length shl 8) or byte().toLong() }
            }
            if (length > LIMIT) throw IOException("too large")
            val mask = ByteArray(4)
            val masked = second and 0x80 != 0
            if (masked) readFully(mask)
            val payload = ByteArray(length.toInt())
            readFully(payload)
            if (masked) for (index in payload.indices) payload[index] = (payload[index].toInt() xor mask[index and 3].toInt()).toByte()
            when (opcode) {
                PING -> send(PONG, payload)
                PONG -> Unit
                CLOSE -> {
                    runCatching { send(CLOSE, payload.copyOf(minOf(payload.size, 2))) }
                    return null
                }
                0 -> {
                    val into = message ?: throw IOException("stray continuation")
                    into.write(payload)
                    if (into.size() > LIMIT) throw IOException("too large")
                    if (final) return Frame(messageType, into.toByteArray())
                }
                else -> {
                    if (final) return Frame(opcode, payload)
                    message = ByteArrayOutputStream().apply { write(payload) }
                    messageType = opcode
                }
            }
        }
    }

    fun send(opcode: Int, data: ByteArray, offset: Int = 0, length: Int = data.size) = synchronized(output) {
        val head = ByteArrayOutputStream(10)
        head.write(0x80 or opcode)
        when {
            length < 126 -> head.write(length)
            length < 65536 -> {
                head.write(126)
                head.write(length shr 8)
                head.write(length and 0xff)
            }
            else -> {
                head.write(127)
                for (shift in 56 downTo 0 step 8) head.write(((length.toLong() shr shift) and 0xff).toInt())
            }
        }
        output.write(head.toByteArray())
        output.write(data, offset, length)
        output.flush()
    }

    fun close(code: Int = 1000) {
        runCatching { send(CLOSE, byteArrayOf((code shr 8).toByte(), (code and 0xff).toByte())) }
    }
}
