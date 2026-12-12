package id.remotedroid.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * UI programatik datar dan utilitarian: data nyata, border tegas,
 * radius kecil, monospace untuk alamat/kode/angka, satu aksen hijau.
 */
class MainActivity : Activity() {

    private lateinit var addressView: TextView
    private lateinit var codeView: TextView
    private lateinit var accessibilityStatus: TextView
    private lateinit var sessionStatus: TextView
    private lateinit var connectStatus: TextView
    private lateinit var sessionButton: Button
    private lateinit var sendFileButton: Button
    private lateinit var serverRow: TextView
    private lateinit var clientRow: TextView
    private lateinit var frameRow: TextView
    private lateinit var fileRow: TextView
    private lateinit var messageView: TextView

    private var approvalDialog: AlertDialog? = null
    private var shownApprovalId: Long = 0
    private var pendingStartAfterPermission = false

    private val stateListener: () -> Unit = { runOnUiThread { refresh() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        SessionState.addListener(stateListener)
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        SessionState.removeListener(stateListener)
        approvalDialog?.dismiss()
        super.onDestroy()
    }

    // ---------- Bangun UI ----------

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics
    ).toInt()

    private fun box(fill: Int, stroke: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(4).toFloat()
        setColor(fill)
        setStroke(dp(1), stroke)
    }

    private fun text(content: String, sizeSp: Float, color: Int = INK, bold: Boolean = false, mono: Boolean = false): TextView =
        TextView(this).apply {
            text = content
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(color)
            typeface = when {
                mono && bold -> Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                mono -> Typeface.MONOSPACE
                bold -> Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                else -> Typeface.SANS_SERIF
            }
            setLineSpacing(0f, 1.15f)
        }

    private fun button(label: String, primary: Boolean = false, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(if (primary) Color.WHITE else INK)
            background = box(if (primary) ACCENT else Color.WHITE, if (primary) ACCENT else INK)
            stateListAnimator = null
            minHeight = dp(44)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { onClick() }
        }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = box(Color.WHITE, BORDER)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) }
    }

    private fun stepRow(number: String, title: String, status: TextView, action: Button?): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(0, dp(6), 0, dp(6))
        }
        val badge = text(number, 14f, Color.WHITE, bold = true, mono = true).apply {
            gravity = Gravity.CENTER
            background = box(INK, INK)
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply { rightMargin = dp(10) }
        }
        val middle = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        middle.addView(text(title, 15f, bold = true))
        middle.addView(status)
        row.addView(badge)
        row.addView(middle)
        if (action != null) {
            action.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(8) }
            row.addView(action)
        }
        return row
    }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(BORDER)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(PAPER)
            setPadding(dp(16), dp(20), dp(16), dp(24))
        }

        root.addView(text("RemoteDroid", 24f, bold = true))
        root.addView(text(
            "Kendali HP ini dari laptop lewat Wi-Fi yang sama. Tanpa cloud.",
            14f, MUTED
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
        })

        // Alamat + kode
        val codeCard = card()
        codeCard.addView(text("ALAMAT HP DI JARINGAN INI", 11f, MUTED, bold = true))
        addressView = text("ws://—:8765", 17f, bold = true, mono = true)
        codeCard.addView(addressView)
        codeCard.addView(text("KODE 6 DIGIT (BERUBAH TIAP SESI)", 11f, MUTED, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        })
        codeView = text("------", 42f, bold = true, mono = true).apply {
            letterSpacing = 0.18f
        }
        codeCard.addView(codeView)
        codeCard.addView(text(
            "Masukkan IP dan kode ini di web RemoteDroid pada laptop. Jangan berikan kode ke orang lain.",
            13f, MUTED
        ))
        root.addView(codeCard)

        // Checklist langkah
        val steps = card()
        steps.addView(text("LANGKAH", 11f, MUTED, bold = true))
        accessibilityStatus = text("", 13f, MUTED)
        steps.addView(stepRow(
            "1", "Aktifkan Aksesibilitas RemoteDroid", accessibilityStatus,
            button("Buka Pengaturan") {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        ))
        steps.addView(divider())
        sessionStatus = text("", 13f, MUTED)
        sessionButton = button("Mulai sesi", primary = true) { onSessionButton() }
        steps.addView(stepRow("2", "Izinkan perekaman layar, mulai sesi", sessionStatus, sessionButton))
        steps.addView(divider())
        connectStatus = text("", 13f, MUTED)
        steps.addView(stepRow("3", "Hubungkan dari laptop", connectStatus, null))
        root.addView(steps)

        // Status nyata
        val status = card()
        status.addView(text("STATUS", 11f, MUTED, bold = true))
        serverRow = text("", 14f, mono = true)
        clientRow = text("", 14f, mono = true)
        frameRow = text("", 14f, mono = true)
        fileRow = text("", 14f, mono = true)
        for (row in listOf(serverRow, clientRow, frameRow, fileRow)) {
            row.setPadding(0, dp(3), 0, dp(3))
            status.addView(row)
        }
        root.addView(status)

        sendFileButton = button("Kirim file ke laptop") { pickFile() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        root.addView(sendFileButton)

        messageView = text("", 14f, DANGER).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        root.addView(messageView)

        val warning = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = box(WARN_BG, WARN_BORDER)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        warning.addView(text("Perlu diketahui", 14f, bold = true))
        warning.addView(text(
            "Laptop yang disetujui bisa melihat layar dan mengendalikan HP ini sampai sesi dihentikan. " +
                "Koneksi di jaringan lokal tidak terenkripsi (ws://), jadi pakai hanya di Wi-Fi tepercaya. " +
                "Persetujuan perekaman layar diminta Android pada setiap sesi.",
            13f, MUTED
        ))
        root.addView(warning)

        return ScrollView(this).apply {
            setBackgroundColor(PAPER)
            addView(root)
        }
    }

    // ---------- Refresh dari keadaan nyata ----------

    private fun refresh() {
        val ip = wifiIpAddress()
        addressView.text = if (ip != null) "ws://$ip:8765" else "Tidak ada IP Wi-Fi. Sambungkan HP ke Wi-Fi dulu."
        codeView.text = SessionState.pairingCode

        val accessibilityOn = RemoteAccessibilityService.isActive()
        accessibilityStatus.text = if (accessibilityOn) {
            "Status: Aktif. Laptop bisa mengetuk, menggeser, dan mengetik setelah terhubung."
        } else {
            "Status: Belum aktif. Tanpa ini layar tetap tampil, tetapi tap/swipe/teks tidak jalan."
        }
        accessibilityStatus.setTextColor(if (accessibilityOn) ACCENT else DANGER)

        sessionStatus.text = if (SessionState.sessionRunning) {
            "Status: Sesi berjalan, server menunggu di port 8765."
        } else {
            "Status: Belum mulai. Android akan meminta izin perekaman layar."
        }
        sessionButton.text = if (SessionState.sessionRunning) "Hentikan sesi" else "Mulai sesi"

        connectStatus.text = when {
            SessionState.paired -> "Status: Terhubung dari ${SessionState.clientIp ?: "laptop"}."
            SessionState.pendingApprovalIp != null ->
                "Status: ${SessionState.pendingApprovalIp} minta persetujuan. Setujui atau tolak di HP ini."
            SessionState.sessionRunning -> "Status: Menunggu laptop memasukkan IP dan kode di atas."
            else -> "Status: Selesaikan langkah 2 dulu, lalu buka web di laptop."
        }
        connectStatus.setTextColor(if (SessionState.paired) ACCENT else MUTED)

        serverRow.text = "Server      : " + if (SessionState.serverRunning) "jalan di port 8765" else "tidak jalan"
        clientRow.text = "Klien       : " + when {
            SessionState.paired -> "terhubung (${SessionState.clientIp ?: "?"})"
            SessionState.clientIp != null -> "menyambung (${SessionState.clientIp}), belum disetujui"
            else -> "belum ada"
        }
        frameRow.text = "Frame ke-${SessionState.frameCount} terkirim"
        fileRow.text = "File        : " + (SessionState.fileProgress ?: "tidak ada transfer")

        sendFileButton.isEnabled = SessionState.paired
        sendFileButton.alpha = if (SessionState.paired) 1f else 0.45f

        val message = SessionState.lastMessage
        if (message.isNullOrEmpty()) {
            messageView.visibility = View.GONE
        } else {
            messageView.text = message
            messageView.visibility = View.VISIBLE
        }

        maybeShowApprovalDialog()
    }

    private fun maybeShowApprovalDialog() {
        val ip = SessionState.pendingApprovalIp
        if (ip == null) {
            approvalDialog?.dismiss()
            approvalDialog = null
            return
        }
        if (approvalDialog?.isShowing == true && shownApprovalId == SessionState.pendingApprovalId) return
        approvalDialog?.dismiss()
        shownApprovalId = SessionState.pendingApprovalId
        approvalDialog = AlertDialog.Builder(this)
            .setTitle("Izinkan koneksi dari laptop?")
            .setMessage(
                "$ip memasukkan kode 6 digit yang benar.\n\n" +
                    "Jika disetujui, laptop itu bisa melihat layar dan mengendalikan HP ini " +
                    "sampai sesi dihentikan."
            )
            .setPositiveButton("Setujui") { _, _ -> SessionService.resolveApproval(true) }
            .setNegativeButton("Tolak") { _, _ -> SessionService.resolveApproval(false) }
            .setCancelable(false)
            .show()
    }

    // ---------- Aksi ----------

    private fun onSessionButton() {
        if (SessionState.sessionRunning) {
            startService(Intent(this, SessionService::class.java).setAction(SessionService.ACTION_STOP))
            return
        }
        SessionState.lastMessage = null
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingStartAfterPermission = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
            return
        }
        launchScreenCapture()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIFICATIONS && pendingStartAfterPermission) {
            pendingStartAfterPermission = false
            // Tetap lanjut walau notifikasi ditolak; sesi tetap jalan,
            // hanya notifikasi persetujuan yang mungkin tidak tampil.
            launchScreenCapture()
        }
    }

    private fun launchScreenCapture() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    private fun pickFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_FILE)
    }

    @Deprecated("startActivityForResult dipakai agar tanpa library eksternal")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_CAPTURE -> {
                if (resultCode == RESULT_OK && data != null) {
                    val intent = Intent(this, SessionService::class.java).apply {
                        putExtra(SessionService.EXTRA_RESULT_CODE, resultCode)
                        putExtra(SessionService.EXTRA_RESULT_DATA, data)
                    }
                    if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
                } else {
                    SessionState.lastMessage = "Izin perekaman layar ditolak, sesi tidak dimulai."
                    SessionState.notifyChanged()
                }
            }
            REQ_FILE -> {
                val uri: Uri? = data?.data
                if (resultCode == RESULT_OK && uri != null) {
                    val service = SessionService.instance
                    if (service == null) {
                        SessionState.lastMessage = "Sesi tidak berjalan, file tidak dikirim."
                        SessionState.notifyChanged()
                    } else {
                        service.sendFileToLaptop(uri)
                    }
                }
            }
        }
    }

    private fun wifiIpAddress(): String? {
        try {
            @Suppress("DEPRECATION")
            val wifi = applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val ipInt = wifi?.connectionInfo?.ipAddress ?: 0
            if (ipInt != 0) {
                return String.format(
                    "%d.%d.%d.%d",
                    ipInt and 0xFF, ipInt shr 8 and 0xFF, ipInt shr 16 and 0xFF, ipInt shr 24 and 0xFF
                )
            }
        } catch (_: Exception) { }
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (address is Inet4Address && address.isSiteLocalAddress) {
                        return address.hostAddress
                    }
                }
            }
        } catch (_: Exception) { }
        return null
    }

    companion object {
        private const val REQ_CAPTURE = 100
        private const val REQ_FILE = 101
        private const val REQ_NOTIFICATIONS = 102

        private val PAPER = Color.rgb(0xF7, 0xF7, 0xF4)
        private val INK = Color.rgb(0x16, 0x16, 0x14)
        private val MUTED = Color.rgb(0x55, 0x55, 0x50)
        private val BORDER = Color.rgb(0xC9, 0xC9, 0xC2)
        private val ACCENT = Color.rgb(0x17, 0x72, 0x45)
        private val DANGER = Color.rgb(0xB3, 0x26, 0x1E)
        private val WARN_BG = Color.rgb(0xFD, 0xF6, 0xE3)
        private val WARN_BORDER = Color.rgb(0xD9, 0xC4, 0x8A)
    }
}
