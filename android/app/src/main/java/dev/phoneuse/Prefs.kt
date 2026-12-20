package dev.phoneuse

import android.content.Context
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

    /** Optional public base URL, e.g. a Cloudflare tunnel: https://phone.example.com */
    var publicUrl: String
        get() = p.getString("public_url", "") ?: ""
        set(v) = p.edit().putString("public_url", v.trim().trimEnd('/').removeSuffix("/mcp")).apply()

    val token: String
        get() = p.getString("token", null) ?: newToken()

    fun newToken(): String {
        val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val t = bytes.joinToString("") { "%02x".format(it) }
        p.edit().putString("token", t).commit()
        return t
    }
}
