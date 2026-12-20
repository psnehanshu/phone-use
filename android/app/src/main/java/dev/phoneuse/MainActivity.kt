package dev.phoneuse

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var root: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = dp(20); setPadding(p, p, p, p)
        }
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(root) })
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        root.removeAllViews()
        val svc = PhoneUseService.instance
        val port = prefs.port
        val ips = ipAddresses()
        val host = ips.firstOrNull() ?: "PHONE_IP"
        val token = prefs.token

        title("Phone Use")
        note("Lets AI agents (Claude, Codex, opencode, Hermes, pi…) see and control this phone.")

        section("1. Accessibility service")
        if (svc == null) {
            status("OFF", false)
            note("Enable \"Phone Use\" under Accessibility → Installed apps. If it is greyed out (Android 13+), open App info → ⋮ → Allow restricted settings first.")
            button("Open accessibility settings") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            button("Open app info") {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
        } else status("ON", true)

        section("2. Server")
        root.addView(Switch(this).apply {
            text = "Server enabled"
            isChecked = prefs.enabled
            setOnCheckedChangeListener { _, on -> prefs.enabled = on; PhoneUseService.instance?.restartServer(); render() }
        })
        when {
            svc == null -> note("Starts when the accessibility service is on.")
            svc.serverRunning -> status("Listening on port $port", true)
            svc.serverError != null -> status("Error: ${svc.serverError}", false)
            else -> status("Stopped", false)
        }
        ips.forEach { mono("http://$it:$port/mcp") }
        if (ips.isEmpty()) note("No network. Connect to Wi-Fi, use Tailscale, or USB: adb forward tcp:$port tcp:$port")

        val portField = EditText(this).apply {
            setText(port.toString()); inputType = InputType.TYPE_CLASS_NUMBER; hint = "Port"
        }
        root.addView(portField)
        button("Save port & restart") {
            portField.text.toString().toIntOrNull()?.takeIf { it in 1024..65535 }?.let {
                prefs.port = it; PhoneUseService.instance?.restartServer(); render()
            } ?: toast("Port must be 1024-65535")
        }

        section("3. Token")
        mono(token)
        button("Copy token") { copy(token) }
        button("New token (disconnects agents)") { prefs.newToken(); render() }

        section("4. Public URL (optional)")
        note("Using a Cloudflare tunnel or similar? Paste its https URL so the configs below use it.")
        val pubField = EditText(this).apply {
            setText(prefs.publicUrl); hint = "https://phone.example.com"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        root.addView(pubField)
        button("Save public URL") { prefs.publicUrl = pubField.text.toString(); render() }

        section("5. Connect an agent")
        val url = prefs.publicUrl.ifEmpty { "http://$host:$port" }
        val claude = "claude mcp add --transport http phone $url/mcp --header \"Authorization: Bearer $token\""
        val cli = "phone-use setup $url $token"
        val connector = "$url/mcp?token=$token"
        note("Claude Code:"); mono(claude); button("Copy Claude Code command") { copy(claude) }
        note("CLI (pi, Codex, scripts):"); mono(cli); button("Copy CLI setup") { copy(cli) }
        note("claude.ai / Claude app custom connector (token in URL, needs a public https URL):")
        button("Copy connector URL") { copy(connector) }
        note("Live view in a browser: $url/#token=…"); button("Copy live view link") { copy("$url/#token=$token") }

        note("\nAnyone who can reach this server and has the token can control this phone. Turn the server off when not in use.")
    }

    // ---------------------------------------------------------------- ui helpers

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun title(s: String) = root.addView(TextView(this).apply { text = s; textSize = 26f; setTypeface(typeface, Typeface.BOLD) })

    private fun section(s: String) = root.addView(TextView(this).apply {
        text = s; textSize = 18f; setTypeface(typeface, Typeface.BOLD); setPadding(0, dp(20), 0, dp(6))
    })

    private fun note(s: String) = root.addView(TextView(this).apply { text = s; alpha = 0.8f; setPadding(0, dp(4), 0, dp(4)) })

    private fun mono(s: String) = root.addView(TextView(this).apply {
        text = s; typeface = Typeface.MONOSPACE; setTextIsSelectable(true); setPadding(0, dp(2), 0, dp(2))
    })

    private fun status(s: String, good: Boolean) = root.addView(TextView(this).apply {
        text = (if (good) "● " else "○ ") + s
        setTextColor(if (good) 0xFF2E9E5B.toInt() else 0xFFD04545.toInt())
    })

    private fun button(s: String, onClick: (View) -> Unit) = root.addView(Button(this).apply {
        text = s; isAllCaps = false; setOnClickListener(onClick)
    })

    private fun copy(s: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("phone-use", s))
        toast("Copied")
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun ipAddresses(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { ni -> ni.inetAddresses.toList().filterIsInstance<Inet4Address>().map { it.hostAddress ?: "" } }
            .filter { it.isNotEmpty() }
            .sortedBy { if (it.startsWith("192.168.") || it.startsWith("10.")) 0 else 1 }
    } catch (e: Exception) { emptyList() }
}
