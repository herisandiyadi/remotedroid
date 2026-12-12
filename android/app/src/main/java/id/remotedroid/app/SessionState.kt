package id.remotedroid.app

import java.util.concurrent.CopyOnWriteArraySet

/**
 * Keadaan sesi yang dibaca UI. Satu-satunya sumber kebenaran untuk
 * angka yang ditampilkan; UI tidak mengarang status sendiri.
 */
object SessionState {
    @Volatile var sessionRunning: Boolean = false
    @Volatile var serverRunning: Boolean = false
    @Volatile var pairingCode: String = "------"
    @Volatile var clientIp: String? = null
    @Volatile var paired: Boolean = false
    @Volatile var frameCount: Long = 0
    /** Teks progress transfer file, null bila tidak ada transfer. */
    @Volatile var fileProgress: String? = null
    /** IP yang sedang menunggu persetujuan, null bila tidak ada. */
    @Volatile var pendingApprovalIp: String? = null
    @Volatile var pendingApprovalId: Long = 0
    @Volatile var lastMessage: String? = null

    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun addListener(listener: () -> Unit) { listeners.add(listener) }
    fun removeListener(listener: () -> Unit) { listeners.remove(listener) }

    fun notifyChanged() {
        for (listener in listeners) {
            try { listener() } catch (_: Exception) { }
        }
    }

    fun resetForNewSession(code: String) {
        sessionRunning = true
        serverRunning = false
        pairingCode = code
        clientIp = null
        paired = false
        frameCount = 0
        fileProgress = null
        pendingApprovalIp = null
        lastMessage = null
        notifyChanged()
    }

    fun resetAfterStop(newCode: String) {
        sessionRunning = false
        serverRunning = false
        pairingCode = newCode
        clientIp = null
        paired = false
        fileProgress = null
        pendingApprovalIp = null
        notifyChanged()
    }
}
