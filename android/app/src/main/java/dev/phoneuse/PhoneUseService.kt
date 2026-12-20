package dev.phoneuse

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/**
 * The accessibility service is the whole engine: it can take screenshots,
 * inject gestures, read the UI tree and fire global actions. It also hosts
 * the HTTP/MCP server for as long as it is enabled.
 */
class PhoneUseService : AccessibilityService() {
    companion object {
        @Volatile var instance: PhoneUseService? = null
            private set
        private const val TAG = "PhoneUse"
    }

    val main = Handler(Looper.getMainLooper())
    lateinit var prefs: Prefs
        private set
    lateinit var device: Device
        private set

    private var server: HttpServer? = null
    private var relayServer: HttpServer? = null
    private var relay: RelayListener? = null
    @Volatile var serverError: String? = null
        private set

    val serverRunning: Boolean get() = server?.running == true
    /** null when the relay is off. */
    val relayStatus: String? get() = relay?.status

    override fun onServiceConnected() {
        prefs = Prefs(this)
        device = Device(this, prefs)
        instance = this
        restartServer()
    }

    fun restartServer() {
        stopServer()
        serverError = null
        if (!prefs.enabled) return
        val router = Router(this)
        try {
            server = HttpServer(TcpListener(prefs.port), router).also { it.start() }
            Log.i(TAG, "listening on ${prefs.port}")
        } catch (e: Exception) {
            serverError = e.message ?: e.toString()
            Log.e(TAG, "server failed", e)
        }
        if (prefs.relayUrl.isNotEmpty()) {
            val l = RelayListener(prefs.relayUrl, prefs.relaySecret)
            relay = l
            relayServer = HttpServer(l, router).also { it.start() }
        }
    }

    private fun stopServer() {
        server?.stop(); server = null
        relayServer?.stop(); relayServer = null
        relay = null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        stopServer()
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        stopServer()
        instance = null
        super.onDestroy()
    }
}
