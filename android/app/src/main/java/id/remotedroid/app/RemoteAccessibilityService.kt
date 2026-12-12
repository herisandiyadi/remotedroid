package id.remotedroid.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Menjalankan kontrol dari laptop: tap, swipe, tombol navigasi, teks.
 * Hanya dipanggil server setelah pairing disetujui user di HP.
 */
class RemoteAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        SessionState.notifyChanged()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        SessionState.notifyChanged()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) { /* tidak dipakai */ }
    override fun onInterrupt() { /* tidak dipakai */ }

    fun tap(xPx: Float, yPx: Float): Boolean {
        val path = Path().apply { moveTo(xPx, yPx) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun pressKey(key: String): Boolean = when (key) {
        "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        else -> false
    }

    /**
     * Sisipkan teks ke kolom editable yang sedang fokus (ditambahkan
     * di akhir teks yang ada). Mengembalikan pesan error, atau null
     * bila berhasil.
     */
    fun insertText(text: String): String? {
        val root = rootInActiveWindow
            ?: return "Tidak ada jendela aktif di HP untuk menerima teks."
        var node: AccessibilityNodeInfo? = null
        try {
            node = findFocusedEditable(root)
                ?: return "Tidak ada kolom teks yang sedang fokus di HP. Ketuk dulu kolom teksnya dari laptop, lalu kirim teks lagi."
            val existing = node.text?.toString() ?: ""
            val combined = existing + text
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, combined)
            }
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (!ok) return "Kolom teks di HP menolak teks yang dikirim."
            val selArgs = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, combined.length)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, combined.length)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
            return null
        } finally {
            if (node != null && node !== root) node.recycle()
            root.recycle()
        }
    }

    private fun findFocusedEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null) {
            if (focused.isEditable) return focused
            focused.recycle()
        }
        return searchEditable(root, 0)
    }

    private fun searchEditable(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 40) return null
        if (node.isEditable && node.isFocused) return AccessibilityNodeInfo.obtain(node)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = searchEditable(child, depth + 1)
            child.recycle()
            if (found != null) return found
        }
        return null
    }

    companion object {
        @Volatile var instance: RemoteAccessibilityService? = null
            private set

        fun isActive(): Boolean = instance != null
    }
}
