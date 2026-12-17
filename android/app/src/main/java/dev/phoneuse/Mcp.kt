package dev.phoneuse

import android.util.Base64
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** MCP (Streamable HTTP, JSON responses) served straight from the phone. */
class McpServer(private val device: Device, private val prefs: Prefs) {

    private class Tool(
        val name: String,
        val description: String,
        val schema: JSONObject,
        val run: (JSONObject) -> JSONArray,
    )

    private val tools = mutableListOf<Tool>()

    // ------------------------------------------------------------ schema helpers
    private fun p(type: String, desc: String) = JSONObject().put("type", type).put("description", desc)
    private fun num(d: String) = p("number", d)
    private fun int(d: String) = p("integer", d)
    private fun str(d: String) = p("string", d)
    private fun bool(d: String) = p("boolean", d)
    private fun choice(d: String, vararg v: String) = str(d).put("enum", JSONArray(v.toList()))
    private fun schema(props: List<Pair<String, JSONObject>>, required: List<String>) = JSONObject()
        .put("type", "object")
        .put("properties", JSONObject().apply { props.forEach { put(it.first, it.second) } })
        .put("required", JSONArray(required))

    private fun text(s: String) = JSONObject().put("type", "text").put("text", s)
    private fun image(bytes: ByteArray) = JSONObject().put("type", "image")
        .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP)).put("mimeType", "image/jpeg")

    private fun shotContent(): JSONArray {
        val jpg = device.jpeg()
        val s = device.shotSize()
        return JSONArray().put(text("Screen ${s.x}x${s.y}, foreground: ${device.foregroundApp()}")).put(image(jpg))
    }

    /** Read-only tool. */
    private fun query(name: String, desc: String, props: List<Pair<String, JSONObject>> = emptyList(),
                      required: List<String> = emptyList(), run: (JSONObject) -> JSONArray) {
        tools += Tool(name, desc, schema(props, required), run)
    }

    /** Tool that changes the screen; by default returns a fresh screenshot afterwards. */
    private fun action(name: String, desc: String, props: List<Pair<String, JSONObject>> = emptyList(),
                       required: List<String> = emptyList(), run: (JSONObject) -> String) {
        val all = props + ("screenshot" to bool("Return a screenshot after the action (default true)"))
        tools += Tool(name, desc, schema(all, required)) { a ->
            val msg = run(a)
            if (a.optBoolean("screenshot", true)) {
                Thread.sleep(prefs.settleMs.toLong())
                JSONArray().put(text(msg)).apply { shotContent().let { for (i in 0 until it.length()) put(it.get(i)) } }
            } else JSONArray().put(text(msg))
        }
    }

    private val xy = listOf("x" to num("X in screenshot pixels"), "y" to num("Y in screenshot pixels"))

    init {
        query("screenshot", "Capture the phone screen as a JPEG. All x/y coordinates used by other tools are pixels in this image.") {
            shotContent()
        }
        query("get_ui", "List visible UI elements from the accessibility tree: class, text, content description, resource id, center @(x,y) in screenshot pixels and flags (clickable, editable, scrollable...). Cheaper and more precise than a screenshot for locating targets.") {
            JSONArray().put(text(device.uiTree()))
        }
        action("tap", "Tap at a point.", xy, listOf("x", "y")) {
            device.tap(it.getDouble("x"), it.getDouble("y")); "Tapped (${it.get("x")}, ${it.get("y")})"
        }
        action("double_tap", "Double-tap at a point.", xy, listOf("x", "y")) {
            device.doubleTap(it.getDouble("x"), it.getDouble("y")); "Double-tapped"
        }
        action("long_press", "Press and hold at a point.", xy + ("duration_ms" to int("Hold time, default 800")), listOf("x", "y")) {
            device.longPress(it.getDouble("x"), it.getDouble("y"), it.optLong("duration_ms", 800)); "Long-pressed"
        }
        action("swipe", "Drag a finger from (x1,y1) to (x2,y2). Use a long duration (e.g. 1500) to drag items.",
            listOf("x1" to num("Start X"), "y1" to num("Start Y"), "x2" to num("End X"), "y2" to num("End Y"),
                "duration_ms" to int("Gesture length, default 300")), listOf("x1", "y1", "x2", "y2")) {
            device.swipe(it.getDouble("x1"), it.getDouble("y1"), it.getDouble("x2"), it.getDouble("y2"), it.optLong("duration_ms", 300))
            "Swiped"
        }
        action("scroll", "Scroll the screen. direction is where you want to go: 'down' reveals content below (finger moves up).",
            listOf("direction" to choice("Scroll direction", "up", "down", "left", "right"),
                "amount" to num("Fraction of the screen to scroll, 0.05-0.95, default 0.5"),
                "x" to num("Optional X to scroll at (e.g. inside a specific list)"),
                "y" to num("Optional Y to scroll at")), listOf("direction")) {
            device.scroll(it.getString("direction"), it.optDouble("amount", 0.5),
                if (it.has("x")) it.getDouble("x") else null, if (it.has("y")) it.getDouble("y") else null)
            "Scrolled ${it.getString("direction")}"
        }
        action("type_text", "Type into the focused text field (tap the field first). Appends to existing text unless clear=true.",
            listOf("text" to str("Text to enter"), "clear" to bool("Replace the field's existing text"),
                "submit" to bool("Press the keyboard's enter/search/send action afterwards")), listOf("text")) {
            device.typeText(it.getString("text"), it.optBoolean("clear", false), it.optBoolean("submit", false)); "Typed"
        }
        action("press_key", "Press a system key or global action.",
            listOf("key" to choice("Key", "back", "home", "recents", "notifications", "quick_settings",
                "enter", "backspace", "lock_screen", "power_dialog")), listOf("key")) {
            device.pressKey(it.getString("key")); "Pressed ${it.getString("key")}"
        }
        action("tap_text", "Find a visible element by its text, content description or resource id and tap its center. Exact matches are preferred over partial ones.",
            listOf("text" to str("Text to look for (case-insensitive)"), "exact" to bool("Only exact matches"),
                "index" to int("Which match to tap if several (0-based), default 0")), listOf("text")) {
            device.tapText(it.getString("text"), it.optBoolean("exact", false), it.optInt("index", 0))
        }
        action("open_app", "Launch an app by name (e.g. 'Chrome') or package name.",
            listOf("app" to str("App name or package")), listOf("app")) {
            device.openApp(it.getString("app"))
        }
        query("list_apps", "List launchable apps as 'Label  package'.") {
            JSONArray().put(text(device.apps().joinToString("\n") { "${it.first}  ${it.second}" }))
        }
        action("open_url", "Open a URL or deep link (https:, tel:, geo:, mailto:, market:, app-specific schemes).",
            listOf("url" to str("URL to open")), listOf("url")) {
            device.openUrl(it.getString("url")); "Opened ${it.getString("url")}"
        }
        action("wait", "Wait for the screen to settle or content to load.", listOf("ms" to int("Milliseconds, default 1000, max 30000"))) {
            Thread.sleep(it.optLong("ms", 1000).coerceIn(0, 30_000)); "Waited"
        }
        query("device_info", "Device model, Android version, screen size, coordinate space and foreground app.") {
            JSONArray().put(text(device.info()))
        }
    }

    // ------------------------------------------------------------ JSON-RPC

    /** Returns the response body, or null when nothing should be sent (HTTP 202). */
    fun handle(body: String): String? {
        val t = body.trim()
        return try {
            if (t.startsWith("[")) {
                val arr = JSONArray(t); val out = JSONArray()
                for (i in 0 until arr.length()) handleOne(arr.getJSONObject(i))?.let { out.put(it) }
                if (out.length() == 0) null else out.toString()
            } else handleOne(JSONObject(t))?.toString()
        } catch (e: JSONException) {
            err(JSONObject.NULL, -32700, "Parse error").toString()
        }
    }

    private fun handleOne(m: JSONObject): JSONObject? {
        if (!m.has("method") || !m.has("id")) return null // notification or client response
        val id = m.get("id")
        val params = m.optJSONObject("params") ?: JSONObject()
        return try {
            when (val method = m.getString("method")) {
                "initialize" -> ok(id, initialize(params))
                "ping" -> ok(id, JSONObject())
                "tools/list" -> ok(id, JSONObject().put("tools", JSONArray().apply {
                    tools.forEach { put(JSONObject().put("name", it.name).put("description", it.description).put("inputSchema", it.schema)) }
                }))
                "tools/call" -> {
                    val name = params.optString("name")
                    val tool = tools.firstOrNull { it.name == name } ?: return err(id, -32602, "Unknown tool: $name")
                    ok(id, call(tool, params.optJSONObject("arguments") ?: JSONObject()))
                }
                "resources/list" -> ok(id, JSONObject().put("resources", JSONArray()))
                "prompts/list" -> ok(id, JSONObject().put("prompts", JSONArray()))
                else -> err(id, -32601, "Method not found: $method")
            }
        } catch (e: Exception) {
            err(id, -32603, e.message ?: e.toString())
        }
    }

    private fun call(tool: Tool, args: JSONObject): JSONObject = try {
        JSONObject().put("content", tool.run(args)).put("isError", false)
    } catch (e: ToolError) {
        JSONObject().put("content", JSONArray().put(text(e.message ?: "error"))).put("isError", true)
    } catch (e: Exception) {
        JSONObject().put("content", JSONArray().put(text("${tool.name} failed: $e"))).put("isError", true)
    }

    private fun initialize(params: JSONObject): JSONObject {
        val requested = params.optString("protocolVersion")
        val version = if (requested in SUPPORTED) requested else "2025-06-18"
        return JSONObject()
            .put("protocolVersion", version)
            .put("capabilities", JSONObject().put("tools", JSONObject()))
            .put("serverInfo", JSONObject().put("name", "phone-use").put("version", BuildConfigVersion))
            .put("instructions", INSTRUCTIONS)
    }

    private fun ok(id: Any, result: JSONObject) = JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)
    private fun err(id: Any, code: Int, msg: String) = JSONObject().put("jsonrpc", "2.0").put("id", id)
        .put("error", JSONObject().put("code", code).put("message", msg))

    companion object {
        private const val BuildConfigVersion = "0.1.0"
        private val SUPPORTED = setOf("2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25")
        private const val INSTRUCTIONS = """You control a real Android phone.
- Start with screenshot (or get_ui) to see the current state.
- All coordinates are pixels in the screenshot image; get_ui reports element centers in the same space.
- Prefer tap_text or get_ui coordinates over guessing from pixels.
- Action tools return a fresh screenshot by default; pass screenshot=false to save tokens when chaining.
- To type: tap the field, then type_text (submit=true presses enter/search).
- Ask the user before purchases, sending messages, or deleting data."""
    }
}
