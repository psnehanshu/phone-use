package dev.phoneuse

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom

class Prefs(ctx: Context) {
    private val p = ctx.applicationContext.getSharedPreferences("phone_use", Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = p.getBoolean("enabled", true)
        set(v) = p.edit().putBoolean("enabled", v).apply()

    var port: Int
        get() = p.getInt("port", 8765)
        set(v) = p.edit().putInt("port", v).apply()

    /** Longest side of screenshots sent to the agent. Coordinates use this space. */
    var maxDim: Int
        get() = p.getInt("max_dim", 1280)
        set(v) = p.edit().putInt("max_dim", v).apply()

    var jpegQuality: Int
        get() = p.getInt("jpeg_quality", 70)
        set(v) = p.edit().putInt("jpeg_quality", v).apply()

    /** Wait after an action before taking the follow-up screenshot. */
    var settleMs: Int
        get() = p.getInt("settle_ms", 700)
        set(v) = p.edit().putInt("settle_ms", v).apply()

    /** Base URL of your relay Worker, e.g. https://phone-use-relay.you.workers.dev ("" = off). */
    var relayUrl: String
        get() = p.getString("relay_url", "") ?: ""
        set(v) = p.edit().putString("relay_url", v.trim().trimEnd('/')).apply()

    /** Proves to the relay that this phone owns its channel. Never leaves the phone except to the relay. */
    val relaySecret: String
        get() = p.getString("relay_secret", null) ?: randomHex(32).also { p.edit().putString("relay_secret", it).commit() }

    /** Public channel id = first 16 bytes of sha256(secret); the relay checks the same. */
    val relayId: String
        get() = MessageDigest.getInstance("SHA-256").digest(relaySecret.toByteArray())
            .take(16).joinToString("") { "%02x".format(it) }

    /** Public base URL agents use when the relay is on, else null. */
    val relayPublicUrl: String?
        get() = relayUrl.takeIf { it.isNotEmpty() }?.let { "$it/p/$relayId" }

    val token: String
        get() = p.getString("token", null) ?: newToken()

    fun newToken(): String {
        val t = randomHex(16)
        p.edit().putString("token", t).commit()
        return t
    }

    private fun randomHex(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
}
