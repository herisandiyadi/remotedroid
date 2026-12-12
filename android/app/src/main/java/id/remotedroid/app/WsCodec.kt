package id.remotedroid.app

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64

/**
 * Codec WebSocket murni (RFC 6455) tanpa dependensi Android,
 * supaya bisa diuji di JVM biasa. Hanya sisi server:
 * frame keluar tidak ter-mask, frame masuk dari klien wajib ter-mask.
 */
object WsCodec {
    const val OP_CONTINUATION = 0x0
    const val OP_TEXT = 0x1
    const val OP_BINARY = 0x2
    const val OP_CLOSE = 0x8
    const val OP_PING = 0x9
    const val OP_PONG = 0xA

    private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    /** Batas satu frame masuk; file dikirim per chunk, bukan satu frame raksasa. */
    const val MAX_FRAME_PAYLOAD = 16 * 1024 * 1024

    fun acceptKey(clientKey: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
            .digest((clientKey.trim() + GUID).toByteArray(Charsets.US_ASCII))
        return Base64.getEncoder().encodeToString(digest)
    }

    /**
     * Ambil Sec-WebSocket-Key dari teks request handshake.
     * Mengembalikan null bila bukan request upgrade WebSocket yang sah.
     */
    fun parseHandshakeKey(request: String): String? {
        val lines = request.split("\r\n")
        if (lines.isEmpty() || !lines[0].startsWith("GET ")) return null
        var upgradeOk = false
        var connectionOk = false
        var key: String? = null
        for (line in lines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val name = line.substring(0, idx).trim().lowercase()
            val value = line.substring(idx + 1).trim()
            when (name) {
                "upgrade" -> if (value.equals("websocket", ignoreCase = true)) upgradeOk = true
                "connection" -> if (value.lowercase().split(',').any { it.trim() == "upgrade" }) connectionOk = true
                "sec-websocket-key" -> key = value
            }
        }
        if (!upgradeOk || !connectionOk) return null
        val k = key ?: return null
        if (k.isEmpty()) return null
        return k
    }

    fun buildHandshakeResponse(clientKey: String): String =
        "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: ${acceptKey(clientKey)}\r\n" +
            "\r\n"

    /** Encode satu frame server (tanpa mask). */
    fun encodeFrame(opcode: Int, payload: ByteArray, fin: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream(payload.size + 10)
        out.write((if (fin) 0x80 else 0x00) or (opcode and 0x0F))
        val len = payload.size
        when {
            len < 126 -> out.write(len)
            len <= 0xFFFF -> {
                out.write(126)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(127)
                val l = len.toLong()
                for (shift in 56 downTo 0 step 8) out.write(((l ushr shift) and 0xFF).toInt())
            }
        }
        out.write(payload)
        return out.toByteArray()
    }

    fun encodeText(text: String): ByteArray = encodeFrame(OP_TEXT, text.toByteArray(Charsets.UTF_8))
    fun encodeBinary(payload: ByteArray): ByteArray = encodeFrame(OP_BINARY, payload)
    fun encodePong(payload: ByteArray): ByteArray = encodeFrame(OP_PONG, payload)
    fun encodeClose(): ByteArray = encodeFrame(OP_CLOSE, ByteArray(0))

    class Frame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    class ProtocolException(message: String) : Exception(message)

    /**
     * Parser inkremental frame klien. Beri potongan byte berapa pun
     * (termasuk terpotong di tengah header/payload); frame utuh
     * dikembalikan begitu lengkap. Fragmentasi pesan (FIN=0 +
     * continuation) diteruskan apa adanya ke pemanggil.
     */
    class FrameParser {
        private var buffer = ByteArray(0)

        fun feed(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size - offset): List<Frame> {
            if (length > 0) {
                val merged = ByteArray(buffer.size + length)
                System.arraycopy(buffer, 0, merged, 0, buffer.size)
                System.arraycopy(chunk, offset, merged, buffer.size, length)
                buffer = merged
            }
            val frames = ArrayList<Frame>()
            while (true) {
                val frame = tryParseOne() ?: break
                frames.add(frame)
            }
            return frames
        }

        private fun tryParseOne(): Frame? {
            val buf = buffer
            if (buf.size < 2) return null
            val b0 = buf[0].toInt() and 0xFF
            val b1 = buf[1].toInt() and 0xFF
            val fin = (b0 and 0x80) != 0
            val rsv = b0 and 0x70
            if (rsv != 0) throw ProtocolException("RSV bit terisi tanpa ekstensi")
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            if (!masked) throw ProtocolException("Frame klien tidak ter-mask")
            var pos = 2
            var payloadLen = (b1 and 0x7F).toLong()
            when (payloadLen) {
                126L -> {
                    if (buf.size < pos + 2) return null
                    payloadLen = (((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)).toLong()
                    pos += 2
                }
                127L -> {
                    if (buf.size < pos + 8) return null
                    var v = 0L
                    for (i in 0 until 8) v = (v shl 8) or (buf[pos + i].toInt() and 0xFF).toLong()
                    if (v < 0) throw ProtocolException("Panjang frame negatif")
                    payloadLen = v
                    pos += 8
                }
            }
            if (payloadLen > MAX_FRAME_PAYLOAD) {
                throw ProtocolException("Frame terlalu besar: $payloadLen byte")
            }
            if (opcode >= 0x8) {
                if (!fin) throw ProtocolException("Frame kontrol terfragmentasi")
                if (payloadLen > 125) throw ProtocolException("Frame kontrol terlalu besar")
            }
            if (buf.size < pos + 4) return null
            val mask = ByteArray(4)
            System.arraycopy(buf, pos, mask, 0, 4)
            pos += 4
            if (buf.size < pos + payloadLen) return null
            val payload = ByteArray(payloadLen.toInt())
            for (i in payload.indices) {
                payload[i] = (buf[pos + i].toInt() xor mask[i % 4].toInt()).toByte()
            }
            val consumed = pos + payloadLen.toInt()
            buffer = if (consumed >= buf.size) ByteArray(0) else buf.copyOfRange(consumed, buf.size)
            return Frame(fin, opcode, payload)
        }
    }
}
