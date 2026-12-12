package id.remotedroid.app

import java.util.Base64
import kotlin.random.Random

private var passed = 0
private var failed = 0

private fun check(name: String, condition: Boolean) {
    if (condition) {
        passed++
        println("LULUS  $name")
    } else {
        failed++
        println("GAGAL  $name")
    }
}

/** Buat frame klien ter-mask seperti browser. */
private fun clientFrame(opcode: Int, payload: ByteArray, fin: Boolean = true, mask: ByteArray = byteArrayOf(0x37, 0xFA.toByte(), 0x21, 0x3D)): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    out.write((if (fin) 0x80 else 0x00) or opcode)
    val len = payload.size
    when {
        len < 126 -> out.write(0x80 or len)
        len <= 0xFFFF -> {
            out.write(0x80 or 126)
            out.write((len ushr 8) and 0xFF)
            out.write(len and 0xFF)
        }
        else -> {
            out.write(0x80 or 127)
            val l = len.toLong()
            for (shift in 56 downTo 0 step 8) out.write(((l ushr shift) and 0xFF).toInt())
        }
    }
    out.write(mask)
    for (i in payload.indices) out.write(payload[i].toInt() xor mask[i % 4].toInt())
    return out.toByteArray()
}

fun main() {
    // 1) Contoh RFC 6455 bagian 1.3
    check(
        "Sec-WebSocket-Accept contoh RFC 6455",
        WsCodec.acceptKey("dGhlIHNhbXBsZSBub25jZQ==") == "s3pPLMBiTxaQ9kYGzzhZRbK+xOo="
    )

    // 2) Parse handshake
    val request = "GET / HTTP/1.1\r\nHost: 192.168.1.5:8765\r\nUpgrade: websocket\r\n" +
        "Connection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
        "Sec-WebSocket-Version: 13\r\n\r\n"
    check("parseHandshakeKey sah", WsCodec.parseHandshakeKey(request) == "dGhlIHNhbXBsZSBub25jZQ==")
    check("parseHandshakeKey tolak non-upgrade", WsCodec.parseHandshakeKey("GET / HTTP/1.1\r\nHost: x\r\n\r\n") == null)
    check(
        "buildHandshakeResponse berisi accept benar",
        WsCodec.buildHandshakeResponse("dGhlIHNhbXBsZSBub25jZQ==")
            .contains("Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=")
    )

    // 3) Encode frame server: pendek
    val hello = WsCodec.encodeText("Hello")
    check(
        "encode teks pendek (RFC 6455: 81 05 Hello)",
        hello.contentEquals(byteArrayOf(0x81.toByte(), 0x05) + "Hello".toByteArray())
    )

    // 4) Encode 126 (payload 256 byte) dan 127 (payload 70000 byte)
    val p256 = ByteArray(256) { (it % 251).toByte() }
    val f256 = WsCodec.encodeBinary(p256)
    check(
        "encode panjang 126",
        f256[0] == 0x82.toByte() && f256[1] == 126.toByte() &&
            f256[2] == 0x01.toByte() && f256[3] == 0x00.toByte() &&
            f256.size == 4 + 256 && f256.copyOfRange(4, f256.size).contentEquals(p256)
    )
    val p70000 = ByteArray(70000) { (it % 253).toByte() }
    val f70000 = WsCodec.encodeBinary(p70000)
    val len127 = (0 until 8).fold(0L) { acc, i -> (acc shl 8) or (f70000[2 + i].toInt() and 0xFF).toLong() }
    check(
        "encode panjang 127",
        f70000[0] == 0x82.toByte() && f70000[1] == 127.toByte() && len127 == 70000L &&
            f70000.size == 10 + 70000 && f70000.copyOfRange(10, f70000.size).contentEquals(p70000)
    )

    // 5) Decode frame klien ter-mask (contoh RFC 6455: "Hello" mask 37 fa 21 3d)
    val rfcMasked = byteArrayOf(
        0x81.toByte(), 0x85.toByte(), 0x37, 0xFA.toByte(), 0x21, 0x3D,
        0x7F, 0x9F.toByte(), 0x4D, 0x51, 0x58
    )
    val decoded = WsCodec.FrameParser().feed(rfcMasked)
    check(
        "decode frame ter-mask RFC 6455",
        decoded.size == 1 && decoded[0].fin && decoded[0].opcode == WsCodec.OP_TEXT &&
            String(decoded[0].payload, Charsets.UTF_8) == "Hello"
    )

    // 6) Frame terfragmentasi: teks "Hel" (FIN=0) + continuation "lo" (FIN=1),
    //    dengan frame ping menyela di tengah.
    val fragParser = WsCodec.FrameParser()
    val fragFrames = ArrayList<WsCodec.Frame>()
    fragFrames += fragParser.feed(clientFrame(WsCodec.OP_TEXT, "Hel".toByteArray(), fin = false))
    fragFrames += fragParser.feed(clientFrame(WsCodec.OP_PING, "x".toByteArray()))
    fragFrames += fragParser.feed(clientFrame(WsCodec.OP_CONTINUATION, "lo".toByteArray(), fin = true))
    val reassembled = fragFrames.filter { it.opcode != WsCodec.OP_PING }
        .joinToString("") { String(it.payload, Charsets.UTF_8) }
    check(
        "fragmentasi + ping menyela",
        fragFrames.size == 3 && !fragFrames[0].fin && fragFrames[1].opcode == WsCodec.OP_PING &&
            fragFrames[2].opcode == WsCodec.OP_CONTINUATION && fragFrames[2].fin && reassembled == "Hello"
    )

    // 7) Binary besar (1 MB, ukuran chunk file web) diberikan terpotong-potong
    //    ke parser dalam irisan acak kecil.
    val big = Random(42).nextBytes(1024 * 1024)
    val bigFrame = clientFrame(WsCodec.OP_BINARY, big)
    val bigParser = WsCodec.FrameParser()
    val bigOut = ArrayList<WsCodec.Frame>()
    var pos = 0
    val slicer = Random(7)
    while (pos < bigFrame.size) {
        val n = minOf(slicer.nextInt(1, 7000), bigFrame.size - pos)
        bigOut += bigParser.feed(bigFrame, pos, n)
        pos += n
    }
    check(
        "binary 1 MB terpotong-potong",
        bigOut.size == 1 && bigOut[0].opcode == WsCodec.OP_BINARY && bigOut[0].payload.contentEquals(big)
    )

    // 8) Dua frame dalam satu potongan byte (pipelining)
    val two = clientFrame(WsCodec.OP_TEXT, "{\"type\":\"ping\"}".toByteArray()) +
        clientFrame(WsCodec.OP_TEXT, "{\"type\":\"tap\",\"x\":0.5,\"y\":0.5}".toByteArray())
    val twoOut = WsCodec.FrameParser().feed(two)
    check("dua frame satu potongan", twoOut.size == 2)

    // 9) Frame klien tanpa mask harus ditolak
    var rejected = false
    try {
        WsCodec.FrameParser().feed(byteArrayOf(0x81.toByte(), 0x02, 'h'.code.toByte(), 'i'.code.toByte()))
    } catch (_: WsCodec.ProtocolException) {
        rejected = true
    }
    check("frame tanpa mask ditolak", rejected)

    // 10) Round-trip encode server -> parse ulang header secara manual untuk payload 125/126 batas
    val p125 = ByteArray(125) { 1 }
    val f125 = WsCodec.encodeBinary(p125)
    check("batas 125 tetap pendek", f125[1] == 125.toByte() && f125.size == 127)
    val p126 = ByteArray(126) { 1 }
    val f126 = WsCodec.encodeBinary(p126)
    check("batas 126 memakai extended", f126[1] == 126.toByte() && f126.size == 130)

    // Sanity: Base64 accept selalu 28 karakter untuk SHA-1
    check("panjang accept key", Base64.getDecoder().decode(WsCodec.acceptKey("x")).size == 20)

    println("Hasil: $passed lulus, $failed gagal")
    if (failed > 0) kotlin.system.exitProcess(1)
}
