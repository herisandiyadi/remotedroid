package id.remotedroid.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.DisplayMetrics
import android.view.WindowManager
import android.webkit.MimeTypeMap
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Foreground service sesi: MediaProjection + streaming JPEG +
 * server WebSocket + transfer file. Urutan Android 14+:
 * startForeground (tipe mediaProjection) -> getMediaProjection ->
 * registerCallback -> createVirtualDisplay.
 */
class SessionService : Service(), ServerHost {

    private var server: RemoteServer? = null
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var imageThread: HandlerThread? = null
    private var lastFrameAtMs: Long = 0
    private val stopping = AtomicBoolean(false)
    private val sendingFile = AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSession()
                return START_NOT_STICKY
            }
            ACTION_APPROVE -> {
                resolveApproval(true)
                return START_STICKY
            }
            ACTION_REJECT -> {
                resolveApproval(false)
                return START_STICKY
            }
        }
        if (SessionState.sessionRunning && projection != null) return START_STICKY

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (data == null) {
            SessionState.lastMessage = "Izin perekaman layar tidak diterima. Tekan Mulai sesi lagi."
            SessionState.notifyChanged()
            stopSelf()
            return START_NOT_STICKY
        }

        stopping.set(false)
        val code = newPairingCode()
        SessionState.resetForNewSession(code)

        createChannels()
        // 1) Foreground dulu, sebelum getMediaProjection (wajib Android 14+).
        val notification = buildSessionNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_SESSION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_SESSION, notification)
        }

        try {
            // 2) Ambil MediaProjection dari hasil dialog sistem.
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = manager.getMediaProjection(resultCode, data)
                ?: throw IllegalStateException("MediaProjection kosong")
            projection = proj
            // 3) Callback wajib terdaftar sebelum createVirtualDisplay.
            proj.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (!stopping.get()) stopSession()
                }
            }, Handler(Looper.getMainLooper()))

            startStreaming(proj)

            val srv = RemoteServer(this)
            srv.start()
            server = srv
            SessionState.serverRunning = true
            SessionState.notifyChanged()
        } catch (e: Exception) {
            SessionState.lastMessage = "Gagal memulai sesi: ${e.message ?: e.javaClass.simpleName}"
            stopSession()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        cleanup()
        if (SessionState.sessionRunning) {
            SessionState.resetAfterStop(newPairingCode())
        }
        super.onDestroy()
    }

    // ---------- Streaming layar ----------

    private fun startStreaming(proj: MediaProjection) {
        val (realW, realH) = realScreenSize()
        val scale = min(1f, MAX_FRAME_WIDTH.toFloat() / max(1, realW))
        val width = max(2, (realW * scale).roundToInt())
        val height = max(2, (realH * scale).roundToInt())
        val density = resources.displayMetrics.densityDpi

        val thread = HandlerThread("remotedroid-frames").apply { start() }
        imageThread = thread
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ r -> onImageAvailable(r) }, Handler(thread.looper))

        virtualDisplay = proj.createVirtualDisplay(
            "RemoteDroid",
            width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, null
        )
    }

    private fun onImageAvailable(reader: ImageReader) {
        val image: Image? = try { reader.acquireLatestImage() } catch (_: Exception) { null }
        if (image == null) return
        try {
            val now = System.currentTimeMillis()
            if (now - lastFrameAtMs < FRAME_INTERVAL_MS) return
            val srv = server ?: return
            if (!srv.isPaired || srv.pauseFrames) return
            val jpeg = imageToJpeg(image) ?: return
            if (srv.sendFrame(jpeg)) {
                lastFrameAtMs = now
                SessionState.frameCount++
                SessionState.notifyChanged()
            }
        } catch (_: Exception) {
            // Satu frame gagal tidak boleh mematikan sesi.
        } finally {
            try { image.close() } catch (_: Exception) { }
        }
    }

    private fun imageToJpeg(image: Image): ByteArray? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        val paddedWidth = image.width + if (pixelStride > 0) rowPadding / pixelStride else 0
        val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        try {
            padded.copyPixelsFromBuffer(buffer)
            val cropped = if (paddedWidth == image.width) padded
                else Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
            try {
                val out = ByteArrayOutputStream()
                cropped.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                return out.toByteArray()
            } finally {
                if (cropped !== padded) cropped.recycle()
            }
        } finally {
            padded.recycle()
        }
    }

    fun realScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= 30) {
            val bounds = wm.currentWindowMetrics.bounds
            if (bounds.width() > 0 && bounds.height() > 0) return bounds.width() to bounds.height()
        }
        @Suppress("DEPRECATION")
        val metrics = DisplayMetrics().also { wm.defaultDisplay.getRealMetrics(it) }
        return metrics.widthPixels to metrics.heightPixels
    }

    // ---------- Berhenti ----------

    private fun stopSession() {
        if (!stopping.compareAndSet(false, true)) {
            // Tetap pastikan service berhenti.
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        resolveApproval(false)
        cleanup()
        SessionState.resetAfterStop(newPairingCode())
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanup() {
        try { server?.stop() } catch (_: Exception) { }
        server = null
        try { virtualDisplay?.release() } catch (_: Exception) { }
        virtualDisplay = null
        try { imageReader?.close() } catch (_: Exception) { }
        imageReader = null
        try { projection?.stop() } catch (_: Exception) { }
        projection = null
        try { imageThread?.quitSafely() } catch (_: Exception) { }
        imageThread = null
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIF_APPROVAL)
    }

    // ---------- ServerHost ----------

    override fun pairingCode(): String = SessionState.pairingCode

    override fun requestApproval(clientIp: String): Boolean {
        val latch = CountDownLatch(1)
        val decision = AtomicBoolean(false)
        pendingLatch.set(latch)
        pendingDecision.set(decision)
        SessionState.pendingApprovalIp = clientIp
        SessionState.pendingApprovalId++
        SessionState.notifyChanged()
        showApprovalNotification(clientIp)
        val answered = try {
            latch.await(30, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            false
        }
        pendingLatch.compareAndSet(latch, null)
        pendingDecision.compareAndSet(decision, null)
        SessionState.pendingApprovalIp = null
        SessionState.notifyChanged()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIF_APPROVAL)
        return answered && decision.get()
    }

    override fun screenWidth(): Int = realScreenSize().first
    override fun screenHeight(): Int = realScreenSize().second

    override fun onClientConnected(ip: String) {
        SessionState.clientIp = ip
        SessionState.notifyChanged()
    }

    override fun onClientPaired(ip: String) {
        SessionState.clientIp = ip
        SessionState.paired = true
        SessionState.lastMessage = null
        SessionState.notifyChanged()
        updateSessionNotification()
    }

    override fun onClientDisconnected() {
        SessionState.clientIp = null
        SessionState.paired = false
        SessionState.fileProgress = null
        SessionState.notifyChanged()
        updateSessionNotification()
    }

    private fun accessibilityOrError(): Pair<RemoteAccessibilityService?, String?> {
        val svc = RemoteAccessibilityService.instance
        return if (svc == null) {
            null to "Layanan Aksesibilitas RemoteDroid belum aktif di HP. Aktifkan dulu di Pengaturan > Aksesibilitas."
        } else svc to null
    }

    override fun handleTap(x: Double, y: Double): String? {
        if (x !in 0.0..1.0 || y !in 0.0..1.0) return "Koordinat tap di luar layar."
        val (svc, error) = accessibilityOrError()
        if (svc == null) return error
        val (w, h) = realScreenSize()
        return if (svc.tap((x * w).toFloat(), (y * h).toFloat())) null
        else "HP menolak gestur tap."
    }

    override fun handleSwipe(x1: Double, y1: Double, x2: Double, y2: Double, durationMs: Long): String? {
        if (x1 !in 0.0..1.0 || y1 !in 0.0..1.0 || x2 !in 0.0..1.0 || y2 !in 0.0..1.0) {
            return "Koordinat geser di luar layar."
        }
        val (svc, error) = accessibilityOrError()
        if (svc == null) return error
        val (w, h) = realScreenSize()
        val duration = durationMs.coerceIn(50, 2000)
        return if (svc.swipe((x1 * w).toFloat(), (y1 * h).toFloat(), (x2 * w).toFloat(), (y2 * h).toFloat(), duration)) null
        else "HP menolak gestur geser."
    }

    override fun handleKey(key: String): String? {
        val (svc, error) = accessibilityOrError()
        if (svc == null) return error
        return if (svc.pressKey(key)) null else "Tombol tidak dikenal atau ditolak HP: $key"
    }

    override fun handleText(text: String): String? {
        if (text.isEmpty()) return "Teks kosong."
        val (svc, error) = accessibilityOrError()
        if (svc == null) return error
        return svc.insertText(text)
    }

    override fun beginIncomingFile(name: String, size: Long): IncomingFileSink {
        val safeName = sanitizeFileName(name)
        return if (Build.VERSION.SDK_INT >= 29) {
            MediaStoreSink(safeName)
        } else {
            AppDownloadsSink(safeName)
        }
    }

    override fun onIncomingProgress(name: String, received: Long, size: Long) {
        val pct = if (size > 0) (received * 100 / size) else 100
        SessionState.fileProgress = "Menerima $name — $pct% (${formatBytes(received)} / ${formatBytes(size)})"
        SessionState.notifyChanged()
    }

    override fun onIncomingDone() {
        SessionState.fileProgress = null
        SessionState.notifyChanged()
    }

    // ---------- Terima file ----------

    private inner class MediaStoreSink(private val displayName: String) : IncomingFileSink {
        private val uri: Uri
        private val stream: OutputStream
        private var finalName: String = displayName

        init {
            val resolver = contentResolver
            val mime = MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(displayName.substringAfterLast('.', "").lowercase())
                ?: "application/octet-stream"
            // Hindari menimpa: cari nama bebas dengan sufiks (1), (2), ...
            var candidate = displayName
            var attempt = 0
            while (mediaStoreNameExists(candidate)) {
                attempt++
                candidate = withSuffix(displayName, attempt)
            }
            finalName = candidate
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, candidate)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/RemoteDroid")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore menolak membuat file")
            stream = resolver.openOutputStream(uri)
                ?: throw IllegalStateException("Tidak bisa membuka file tujuan")
        }

        private fun mediaStoreNameExists(name: String): Boolean {
            contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Downloads._ID),
                "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                arrayOf(name, "%Download/RemoteDroid%"),
                null
            )?.use { cursor -> return cursor.moveToFirst() }
            return false
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            stream.write(bytes, offset, length)
        }

        override fun finish(): String {
            stream.flush()
            stream.close()
            val values = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            contentResolver.update(uri, values, null, null)
            return "Download/RemoteDroid/$finalName"
        }

        override fun abort() {
            try { stream.close() } catch (_: Exception) { }
            try { contentResolver.delete(uri, null, null) } catch (_: Exception) { }
        }
    }

    private inner class AppDownloadsSink(displayName: String) : IncomingFileSink {
        private val file: File
        private val stream: FileOutputStream

        init {
            val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: throw IllegalStateException("Folder unduhan aplikasi tidak tersedia")
            val targetDir = File(dir, "RemoteDroid").apply { mkdirs() }
            var candidate = File(targetDir, displayName)
            var attempt = 0
            while (candidate.exists()) {
                attempt++
                candidate = File(targetDir, withSuffix(displayName, attempt))
            }
            file = candidate
            stream = FileOutputStream(file)
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            stream.write(bytes, offset, length)
        }

        override fun finish(): String {
            stream.flush()
            stream.close()
            return file.absolutePath
        }

        override fun abort() {
            try { stream.close() } catch (_: Exception) { }
            try { file.delete() } catch (_: Exception) { }
        }
    }

    // ---------- Kirim file ke laptop ----------

    fun sendFileToLaptop(uri: Uri) {
        val srv = server
        if (srv == null || !srv.isPaired) {
            SessionState.lastMessage = "Belum ada laptop terhubung. Hubungkan dulu dari web."
            SessionState.notifyChanged()
            return
        }
        if (!sendingFile.compareAndSet(false, true)) {
            SessionState.lastMessage = "Masih ada file yang sedang dikirim ke laptop."
            SessionState.notifyChanged()
            return
        }
        Thread({
            try {
                var name = "file"
                var size = -1L
                contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nameIdx >= 0) cursor.getString(nameIdx)?.let { name = it }
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                    }
                }
                if (size < 0) {
                    contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                        if (afd.length >= 0) size = afd.length
                    }
                }
                if (size < 0) throw IllegalStateException("Ukuran file tidak diketahui")
                if (size > RemoteServer.MAX_FILE_BYTES) throw IllegalStateException("File melebihi 10 GB")

                // Jeda frame selama file dikirim: web membedakan binary
                // file dan frame hanya dari state.
                srv.pauseFrames = true
                try {
                    val header = JSONObject()
                        .put("type", "file_from_phone")
                        .put("name", name)
                        .put("size", size)
                        .toString()
                    if (!srv.sendTextToPaired(header)) throw IllegalStateException("Koneksi ke laptop putus")
                    val input = contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("File tidak bisa dibaca")
                    input.use { stream ->
                        val buffer = ByteArray(256 * 1024)
                        var sent = 0L
                        var lastAt = 0L
                        while (true) {
                            val read = stream.read(buffer)
                            if (read < 0) break
                            val chunk = if (read == buffer.size) buffer else buffer.copyOf(read)
                            if (!srv.sendBinaryToPaired(chunk)) {
                                throw IllegalStateException("Koneksi ke laptop putus di tengah kirim file")
                            }
                            sent += read
                            val now = System.currentTimeMillis()
                            if (now - lastAt >= 250 || sent >= size) {
                                lastAt = now
                                val pct = if (size > 0) sent * 100 / size else 100
                                SessionState.fileProgress =
                                    "Mengirim $name ke laptop — $pct% (${formatBytes(sent)} / ${formatBytes(size)})"
                                SessionState.notifyChanged()
                            }
                        }
                    }
                    SessionState.lastMessage = "File $name terkirim ke laptop."
                } finally {
                    srv.pauseFrames = false
                    SessionState.fileProgress = null
                    SessionState.notifyChanged()
                }
            } catch (e: Exception) {
                SessionState.lastMessage = "Gagal mengirim file: ${e.message ?: "tidak diketahui"}"
                SessionState.notifyChanged()
            } finally {
                sendingFile.set(false)
            }
        }, "remotedroid-send-file").apply { isDaemon = true; start() }
    }

    // ---------- Notifikasi ----------

    private fun createChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_SESSION, "Sesi RemoteDroid", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Sesi kendali layar yang sedang berjalan"
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_APPROVAL, "Persetujuan koneksi", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Permintaan persetujuan laptop yang ingin terhubung"
            }
        )
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, SessionService::class.java).setAction(action)
        return PendingIntent.getService(
            this, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildSessionNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 10,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val text = if (SessionState.paired) {
            "Laptop ${SessionState.clientIp ?: ""} terhubung dan mengendalikan HP ini."
        } else {
            "Menunggu laptop terhubung. Kode: ${SessionState.pairingCode}"
        }
        return Notification.Builder(this, CHANNEL_SESSION)
            .setSmallIcon(R.drawable.ic_stat_remotedroid)
            .setContentTitle("RemoteDroid — sesi berjalan")
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Hentikan", servicePendingIntent(ACTION_STOP, 11)).build())
            .build()
    }

    private fun updateSessionNotification() {
        if (!SessionState.sessionRunning) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_SESSION, buildSessionNotification())
    }

    private fun showApprovalNotification(clientIp: String) {
        val openIntent = PendingIntent.getActivity(
            this, 20,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL_APPROVAL)
            .setSmallIcon(R.drawable.ic_stat_remotedroid)
            .setContentTitle("Laptop minta terhubung ke HP ini")
            .setContentText("$clientIp memasukkan kode yang benar. Izinkan kendali layar dari laptop itu?")
            .setStyle(Notification.BigTextStyle().bigText(
                "$clientIp memasukkan kode 6 digit yang benar. Jika disetujui, laptop itu bisa melihat layar dan mengendalikan HP ini sampai sesi dihentikan."
            ))
            .setContentIntent(openIntent)
            .setPriority(Notification.PRIORITY_HIGH)
            .setCategory(Notification.CATEGORY_CALL)
            .setAutoCancel(true)
            .addAction(Notification.Action.Builder(null, "Setujui", servicePendingIntent(ACTION_APPROVE, 21)).build())
            .addAction(Notification.Action.Builder(null, "Tolak", servicePendingIntent(ACTION_REJECT, 22)).build())
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_APPROVAL, notification)
    }

    companion object {
        const val ACTION_STOP = "id.remotedroid.app.STOP"
        const val ACTION_APPROVE = "id.remotedroid.app.APPROVE"
        const val ACTION_REJECT = "id.remotedroid.app.REJECT"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        private const val CHANNEL_SESSION = "sesi"
        private const val CHANNEL_APPROVAL = "persetujuan"
        private const val NOTIF_SESSION = 1001
        private const val NOTIF_APPROVAL = 1002
        private const val MAX_FRAME_WIDTH = 720
        private const val JPEG_QUALITY = 55
        private const val FRAME_INTERVAL_MS = 83L // ~12 fps

        private val random = SecureRandom()
        private val pendingLatch = AtomicReference<CountDownLatch?>(null)
        private val pendingDecision = AtomicReference<AtomicBoolean?>(null)

        @Volatile var instance: SessionService? = null
            private set

        fun newPairingCode(): String = String.format("%06d", random.nextInt(1_000_000))

        fun resolveApproval(approved: Boolean) {
            pendingDecision.get()?.set(approved)
            pendingLatch.get()?.countDown()
        }

        fun sanitizeFileName(raw: String): String {
            val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
            val cleaned = base.replace(Regex("[\\u0000-\\u001F<>:\"/\\\\|?*]"), "_")
                .trim('.', ' ')
            return if (cleaned.isEmpty()) "file" else cleaned.take(180)
        }

        fun withSuffix(name: String, attempt: Int): String {
            val dot = name.lastIndexOf('.')
            return if (dot > 0) {
                name.substring(0, dot) + " ($attempt)" + name.substring(dot)
            } else {
                "$name ($attempt)"
            }
        }

        fun formatBytes(bytes: Long): String = when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> String.format("%.1f KB", bytes / 1024.0)
            bytes < 1024L * 1024 * 1024 -> String.format("%.1f MB", bytes / (1024.0 * 1024))
            else -> String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024))
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }
}
