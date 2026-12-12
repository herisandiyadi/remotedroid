package id.remotedroid.app

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference

/** Tujuan file masuk dari laptop; diimplementasikan SessionService. */
interface IncomingFileSink {
    fun write(bytes: ByteArray, offset: Int, length: Int)
    /** Selesaikan file, kembalikan path/nama tampil untuk web. */
    fun finish(): String
    /** Buang file parsial. */
    fun abort()
}

/** Jembatan server ke SessionService (kode pairing, persetujuan, kontrol, file). */
interface ServerHost {
    fun pairingCode(): String
    /** Blokir maks 30 detik menunggu keputusan user di HP. */
    fun requestApproval(clientIp: String): Boolean
    fun screenWidth(): Int
    fun screenHeight(): Int
    fun onClientConnected(ip: String)
    fun onClientPaired(ip: String)
    fun onClientDisconnected()
    /** Kembalikan pesan error untuk web, atau null bila berhasil. */
    fun handleTap(x: Double, y: Double): String?
    fun handleSwipe(x1: Double, y1: Double, x2: Double, y2: Double, durationMs: Long): String?
    fun handleKey(key: String): String?
    fun handleText(text: String): String?
    fun beginIncomingFile(name: String, size: Long): IncomingFileSink
    fun onIncomingProgress(name: String, received: Long, size: Long)
    fun onIncomingDone()
}

/**
 * Server WebSocket manual satu klien di port 8765.
 * Frame layar dijeda selama [pauseFrames] aktif (kirim file ke laptop),
 * karena web membedakan binary file dan frame hanya dari state.
 */
class RemoteServer(private val host: ServerHost) {

    @Volatile var pauseFrames: Boolean = false

    private val clientRef = AtomicReference<Client?>(null)
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var running = false
    private var acceptThread: Thread? = null

    val isRunning: Boolean get() = running
    val isPaired: Boolean get() = clientRef.get()?.paired == true

    fun start() {
        if (running) return
        val socket = ServerSocket(PORT, 4)
        socket.reuseAddress = true
        serverSocket = socket
        running = true
        acceptThread = Thread({ acceptLoop(socket) }, "remotedroid-accept").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: IOException) { }
        serverSocket = null
        clientRef.getAndSet(null)?.closeQuietly()
        acceptThread = null
    }

    /** Kirim frame JPEG hanya ke klien yang sudah paired dan frame tidak dijeda. */
    fun sendFrame(jpeg: ByteArray): Boolean {
        if (pauseFrames) return false
        val client = clientRef.get() ?: return false
        if (!client.paired) return false
        return client.sendBinary(jpeg)
    }

    fun sendTextToPaired(json: String): Boolean {
        val client = clientRef.get() ?: return false
        if (!client.paired) return false
        return client.sendText(json)
    }

    fun sendBinaryToPaired(bytes: ByteArray): Boolean {
        val client = clientRef.get() ?: return false
        if (!client.paired) return false
        return client.sendBinary(bytes)
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            val accepted = try {
                socket.accept()
            } catch (_: IOException) {
                break
            }
            val client = Client(accepted)
            if (!clientRef.compareAndSet(null, client)) {
                // Satu klien aktif saja: tolak koneksi kedua dengan error.
                Thread({ rejectSecondClient(client) }, "remotedroid-reject").apply {
                    isDaemon = true
                    start()
                }
                continue
            }
            Thread({ serveClient(client) }, "remotedroid-client").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun rejectSecondClient(client: Client) {
        try {
            if (client.handshake()) {
                client.sendError("HP sudah terhubung ke laptop lain. Putuskan dulu koneksi yang berjalan.")
                client.sendClose()
            }
        } catch (_: Exception) {
        } finally {
            client.closeQuietly()
        }
    }

    private fun serveClient(client: Client) {
        try {
            if (!client.handshake()) return
            host.onClientConnected(client.ip)
            client.readLoop()
        } catch (_: Exception) {
            // Koneksi putus / protokol rusak: bersihkan di finally.
        } finally {
            client.abortIncoming()
            client.closeQuietly()
            if (clientRef.compareAndSet(client, null)) {
                host.onClientDisconnected()
            }
        }
    }

    inner class Client(private val socket: Socket) {
        val ip: String = socket.inetAddress?.hostAddress ?: "?"
        @Volatile var paired: Boolean = false
        private val writeLock = Any()
        private var out: OutputStream? = null
        private var failedAttempts = 0

        // State pesan terfragmentasi
        private var fragmentOpcode = -1
        private val textBuffer = ByteArrayOutputStream()

        // State terima file
        private var incomingSink: IncomingFileSink? = null
        private var incomingName: String = ""
        private var incomingSize: Long = 0
        private var incomingReceived: Long = 0
        private var lastProgressAt: Long = 0

        init {
            try {
                socket.tcpNoDelay = true
                socket.soTimeout = 15_000
            } catch (_: Exception) { }
        }

        fun handshake(): Boolean {
            val input = socket.getInputStream()
            val header = readHttpHeader(input) ?: return false
            val key = WsCodec.parseHandshakeKey(header) ?: return false
            val output = socket.getOutputStream()
            synchronized(writeLock) {
                output.write(WsCodec.buildHandshakeResponse(key).toByteArray(Charsets.US_ASCII))
                output.flush()
            }
            out = output
            socket.soTimeout = 0
            return true
        }

        private fun readHttpHeader(input: InputStream): String? {
            val buffer = ByteArrayOutputStream()
            val end = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
            var matched = 0
            while (buffer.size() <= MAX_HEADER_BYTES) {
                val b = input.read()
                if (b < 0) return null
                buffer.write(b)
                matched = if (b.toByte() == end[matched]) matched + 1 else if (b.toByte() == end[0]) 1 else 0
                if (matched == 4) return buffer.toString(Charsets.US_ASCII.name())
            }
            return null
        }

        fun readLoop() {
            val input = socket.getInputStream()
            val parser = WsCodec.FrameParser()
            val chunk = ByteArray(64 * 1024)
            while (running && !socket.isClosed) {
                val read = input.read(chunk)
                if (read < 0) return
                val frames = try {
                    parser.feed(chunk, 0, read)
                } catch (e: WsCodec.ProtocolException) {
                    sendError("Protokol tidak valid: ${e.message}")
                    sendClose()
                    return
                }
                for (frame in frames) {
                    if (!handleFrame(frame)) return
                }
            }
        }

        /** false = tutup koneksi. */
        private fun handleFrame(frame: WsCodec.Frame): Boolean {
            when (frame.opcode) {
                WsCodec.OP_PING -> {
                    sendRaw(WsCodec.encodePong(frame.payload))
                    return true
                }
                WsCodec.OP_PONG -> return true
                WsCodec.OP_CLOSE -> {
                    sendClose()
                    return false
                }
                WsCodec.OP_TEXT, WsCodec.OP_BINARY -> {
                    if (fragmentOpcode != -1) {
                        sendError("Pesan terfragmentasi sebelumnya belum selesai.")
                        return false
                    }
                    return handleMessageChunk(frame.opcode, frame.payload, frame.fin, first = true)
                }
                WsCodec.OP_CONTINUATION -> {
                    if (fragmentOpcode == -1) {
                        sendError("Frame continuation tanpa pesan awal.")
                        return false
                    }
                    return handleMessageChunk(fragmentOpcode, frame.payload, frame.fin, first = false)
                }
                else -> {
                    sendError("Opcode WebSocket tidak dikenal: ${frame.opcode}")
                    return false
                }
            }
        }

        private fun handleMessageChunk(opcode: Int, payload: ByteArray, fin: Boolean, first: Boolean): Boolean {
            if (opcode == WsCodec.OP_BINARY) {
                fragmentOpcode = if (fin) -1 else WsCodec.OP_BINARY
                // Binary hanya sah sebagai isi file yang sedang diterima.
                // Tulis per chunk; jangan asumsikan satu pesan utuh.
                val sink = incomingSink
                if (sink == null) {
                    sendError("Data binary diterima padahal tidak ada file yang sedang dikirim.")
                    return true
                }
                return writeIncomingChunk(sink, payload)
            }
            // Teks: akumulasi sampai FIN, dengan batas ukuran.
            if (first) textBuffer.reset()
            if (textBuffer.size() + payload.size > MAX_TEXT_BYTES) {
                fragmentOpcode = -1
                sendError("Pesan teks terlalu besar.")
                return false
            }
            textBuffer.write(payload)
            if (!fin) {
                fragmentOpcode = WsCodec.OP_TEXT
                return true
            }
            fragmentOpcode = -1
            val text = textBuffer.toString(Charsets.UTF_8.name())
            textBuffer.reset()
            return handleTextMessage(text)
        }

        private fun writeIncomingChunk(sink: IncomingFileSink, payload: ByteArray): Boolean {
            val remaining = incomingSize - incomingReceived
            if (remaining <= 0) return true
            val toWrite = minOf(payload.size.toLong(), remaining).toInt()
            try {
                sink.write(payload, 0, toWrite)
            } catch (e: Exception) {
                abortIncoming()
                sendError("Gagal menyimpan file di HP: ${e.message ?: "penyimpanan penuh?"}")
                host.onIncomingDone()
                return true
            }
            incomingReceived += toWrite
            val now = System.currentTimeMillis()
            if (now - lastProgressAt >= 250 || incomingReceived >= incomingSize) {
                lastProgressAt = now
                host.onIncomingProgress(incomingName, incomingReceived, incomingSize)
            }
            if (incomingReceived >= incomingSize) {
                val doneSink = incomingSink
                incomingSink = null
                try {
                    val path = doneSink?.finish() ?: incomingName
                    sendText(JSONObject().put("type", "file_saved").put("path", path).toString())
                } catch (e: Exception) {
                    try { doneSink?.abort() } catch (_: Exception) { }
                    sendError("Gagal menyelesaikan file di HP: ${e.message ?: "tidak diketahui"}")
                }
                host.onIncomingDone()
            }
            return true
        }

        fun abortIncoming() {
            val sink = incomingSink ?: return
            incomingSink = null
            try { sink.abort() } catch (_: Exception) { }
            host.onIncomingDone()
        }

        /** false = tutup koneksi. */
        private fun handleTextMessage(text: String): Boolean {
            val msg = try {
                JSONObject(text)
            } catch (_: Exception) {
                sendError("Pesan bukan JSON yang valid.")
                return true
            }
            val type = msg.optString("type")
            if (type == "pair") return handlePair(msg)
            if (!paired) {
                sendError("Belum terhubung. Masukkan kode 6 digit dari HP dulu.")
                return true
            }
            when (type) {
                "ping" -> sendText(JSONObject().put("type", "pong").toString())
                "tap" -> replyErrorIfAny(host.handleTap(msg.optDouble("x", -1.0), msg.optDouble("y", -1.0)))
                "swipe" -> replyErrorIfAny(
                    host.handleSwipe(
                        msg.optDouble("x1", -1.0), msg.optDouble("y1", -1.0),
                        msg.optDouble("x2", -1.0), msg.optDouble("y2", -1.0),
                        msg.optLong("duration", 220)
                    )
                )
                "key" -> replyErrorIfAny(host.handleKey(msg.optString("key")))
                "text" -> replyErrorIfAny(host.handleText(msg.optString("text")))
                "file_start" -> handleFileStart(msg)
                else -> sendError("Perintah tidak dikenal: $type")
            }
            return true
        }

        private fun replyErrorIfAny(error: String?) {
            if (error != null) sendError(error)
        }

        private fun handlePair(msg: JSONObject): Boolean {
            if (paired) {
                sendPaired()
                return true
            }
            val code = msg.optString("code")
            if (code != host.pairingCode()) {
                failedAttempts++
                if (failedAttempts >= MAX_PAIR_ATTEMPTS) {
                    sendError("Kode salah $MAX_PAIR_ATTEMPTS kali. Koneksi diputuskan.")
                    sendClose()
                    return false
                }
                sendError("Kode salah. Periksa kode 6 digit di HP.")
                return true
            }
            if (!host.requestApproval(ip)) {
                sendError("Koneksi tidak disetujui di HP.")
                sendClose()
                return false
            }
            paired = true
            failedAttempts = 0
            sendPaired()
            host.onClientPaired(ip)
            return true
        }

        private fun sendPaired() {
            sendText(
                JSONObject()
                    .put("type", "paired")
                    .put("width", host.screenWidth())
                    .put("height", host.screenHeight())
                    .toString()
            )
        }

        private fun handleFileStart(msg: JSONObject) {
            if (incomingSink != null) {
                sendError("Masih ada file yang sedang diterima HP.")
                return
            }
            val name = msg.optString("name", "file")
            val size = msg.optLong("size", -1)
            if (size < 0 || size > MAX_FILE_BYTES) {
                sendError("Ukuran file tidak valid atau melebihi 10 GB.")
                return
            }
            val sink = try {
                host.beginIncomingFile(name, size)
            } catch (e: Exception) {
                sendError("HP tidak bisa menyiapkan penyimpanan file: ${e.message ?: "tidak diketahui"}")
                return
            }
            incomingSink = sink
            incomingName = name
            incomingSize = size
            incomingReceived = 0
            lastProgressAt = 0
            host.onIncomingProgress(name, 0, size)
            sendText(JSONObject().put("type", "file_ready").toString())
            if (size == 0L) {
                // File kosong: langsung selesaikan tanpa menunggu binary.
                incomingSink = null
                try {
                    val path = sink.finish()
                    sendText(JSONObject().put("type", "file_saved").put("path", path).toString())
                } catch (e: Exception) {
                    try { sink.abort() } catch (_: Exception) { }
                    sendError("Gagal menyelesaikan file di HP: ${e.message ?: "tidak diketahui"}")
                }
                host.onIncomingDone()
            }
        }

        fun sendError(message: String): Boolean =
            sendText(JSONObject().put("type", "error").put("message", message).toString())

        fun sendText(text: String): Boolean = sendRaw(WsCodec.encodeText(text))
        fun sendBinary(bytes: ByteArray): Boolean = sendRaw(WsCodec.encodeBinary(bytes))
        fun sendClose(): Boolean = sendRaw(WsCodec.encodeClose())

        private fun sendRaw(frame: ByteArray): Boolean {
            val output = out ?: return false
            return try {
                synchronized(writeLock) {
                    output.write(frame)
                    output.flush()
                }
                true
            } catch (_: IOException) {
                closeQuietly()
                false
            }
        }

        fun closeQuietly() {
            try { socket.close() } catch (_: IOException) { }
        }
    }

    companion object {
        const val PORT = 8765
        const val MAX_FILE_BYTES = 10L * 1024 * 1024 * 1024
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_TEXT_BYTES = 1024 * 1024
        private const val MAX_PAIR_ATTEMPTS = 5
    }
}
