package dev.phoneuse

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class ToolError(msg: String) : Exception(msg)

/**
 * Everything the agent can do to the phone. All public x/y values are in
 * "screenshot space": the real screen scaled so its longest side is maxDim.
 */
class Device(private val svc: PhoneUseService, private val prefs: Prefs) {
    private val shotLock = Any()
    private val actionLock = Any()
    private val shotExecutor = Executors.newSingleThreadExecutor()
    private var lastShotAt = 0L
    private var lastFrame: Bitmap? = null
    private var lastFrameAt = 0L

    // ---------------------------------------------------------------- geometry

    fun screenSize(): Point {
        val d = svc.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val p = Point()
        @Suppress("DEPRECATION") d.getRealSize(p)
        return p
    }

    fun scale(): Double {
        val s = screenSize()
        return min(1.0, prefs.maxDim.toDouble() / max(s.x, s.y))
    }

    fun shotSize(): Point {
        val s = screenSize(); val k = scale()
        return Point((s.x * k).roundToInt(), (s.y * k).roundToInt())
    }

    private fun real(x: Double, y: Double): Pair<Float, Float> {
        val s = screenSize(); val k = scale()
        return (x / k).coerceIn(0.0, s.x - 1.0).toFloat() to (y / k).coerceIn(0.0, s.y - 1.0).toFloat()
    }

    // ---------------------------------------------------------------- screen

    fun foregroundApp(): String = svc.rootInActiveWindow?.packageName?.toString() ?: "unknown"

    /** Full-resolution frame; reuses the last one if it is at most [maxAgeMs] old. */
    private fun capture(maxAgeMs: Long): Bitmap = synchronized(shotLock) {
        lastFrame?.let { if (SystemClock.uptimeMillis() - lastFrameAt <= maxAgeMs) return it }
        var retries = 0
        while (true) {
            val wait = lastShotAt + MIN_SHOT_INTERVAL - SystemClock.uptimeMillis()
            if (wait > 0) Thread.sleep(wait)
            lastShotAt = SystemClock.uptimeMillis()
            val (bmp, err) = takeOnce()
            if (bmp != null) {
                lastFrame = bmp
                lastFrameAt = SystemClock.uptimeMillis()
                return bmp
            }
            if (err == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && retries++ < 4) continue
            throw ToolError(shotError(err))
        }
        @Suppress("UNREACHABLE_CODE") throw IllegalStateException()
    }

    private fun takeOnce(): Pair<Bitmap?, Int> {
        val latch = CountDownLatch(1)
        var bmp: Bitmap? = null
        var err = -1
        svc.takeScreenshot(Display.DEFAULT_DISPLAY, shotExecutor, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                val hb = result.hardwareBuffer
                try {
                    val hw = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                    bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                    hw?.recycle()
                } catch (t: Throwable) {
                    err = -2
                } finally {
                    hb.close()
                    latch.countDown()
                }
            }
            override fun onFailure(errorCode: Int) {
                err = errorCode
                latch.countDown()
            }
        })
        if (!latch.await(5, TimeUnit.SECONDS)) throw ToolError("Screenshot timed out")
        return bmp to err
    }

    private fun shotError(code: Int) = when (code) {
        AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "Screenshot permission missing (re-enable the accessibility service)"
        AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "Screenshots requested too fast"
        6 -> "The current screen is a secure window (e.g. banking or password screen) and cannot be captured"
        else -> "Screenshot failed (code $code)"
    }

    fun jpeg(maxAgeMs: Long = 0): ByteArray {
        val bmp = capture(maxAgeMs)
        val k = scale()
        val out = if (k < 1.0) Bitmap.createScaledBitmap(
            bmp, max(1, (bmp.width * k).roundToInt()), max(1, (bmp.height * k).roundToInt()), true
        ) else bmp
        val bos = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.JPEG, prefs.jpegQuality, bos)
        if (out !== bmp) out.recycle()
        return bos.toByteArray()
    }

    // ---------------------------------------------------------------- gestures

    private fun gesture(vararg strokes: GestureDescription.StrokeDescription) = synchronized(actionLock) {
        val b = GestureDescription.Builder()
        strokes.forEach { b.addStroke(it) }
        val g = b.build()
        val latch = CountDownLatch(1)
        var ok = false
        svc.main.post {
            val sent = svc.dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(d: GestureDescription?) { ok = true; latch.countDown() }
                override fun onCancelled(d: GestureDescription?) { latch.countDown() }
            }, null)
            if (!sent) latch.countDown()
        }
        val total = strokes.maxOf { it.startTime + it.duration }
        if (!latch.await(total + 5000, TimeUnit.MILLISECONDS)) throw ToolError("Gesture timed out")
        if (!ok) throw ToolError("Gesture was cancelled (interrupted by another touch?)")
    }

    private fun point(x: Double, y: Double): Path {
        val (rx, ry) = real(x, y)
        return Path().apply { moveTo(rx, ry) }
    }

    private fun line(x1: Double, y1: Double, x2: Double, y2: Double): Path {
        val (a, b) = real(x1, y1); val (c, d) = real(x2, y2)
        return Path().apply { moveTo(a, b); lineTo(c, d) }
    }

    fun tap(x: Double, y: Double) = gesture(GestureDescription.StrokeDescription(point(x, y), 0, 60))

    fun doubleTap(x: Double, y: Double) = gesture(
        GestureDescription.StrokeDescription(point(x, y), 0, 50),
        GestureDescription.StrokeDescription(point(x, y), 150, 50),
    )

    fun longPress(x: Double, y: Double, ms: Long) =
        gesture(GestureDescription.StrokeDescription(point(x, y), 0, ms.coerceIn(100, 10_000)))

    fun swipe(x1: Double, y1: Double, x2: Double, y2: Double, ms: Long) =
        gesture(GestureDescription.StrokeDescription(line(x1, y1, x2, y2), 0, ms.coerceIn(10, 30_000)))

    /** direction = where the content you want to see is ("down" reveals what is below). */
    fun scroll(direction: String, amount: Double, x: Double?, y: Double?) {
        val s = shotSize()
        val cx = x ?: (s.x / 2.0); val cy = y ?: (s.y / 2.0)
        val a = amount.coerceIn(0.05, 0.95)
        val dy = s.y * a / 2; val dx = s.x * a / 2
        fun cy(v: Double) = v.coerceIn(2.0, s.y - 3.0)
        fun cx(v: Double) = v.coerceIn(2.0, s.x - 3.0)
        when (direction.lowercase()) {
            "down" -> swipe(cx, cy(cy + dy), cx, cy(cy - dy), 400)
            "up" -> swipe(cx, cy(cy - dy), cx, cy(cy + dy), 400)
            "right" -> swipe(cx(cx + dx), cy, cx(cx - dx), cy, 400)
            "left" -> swipe(cx(cx - dx), cy, cx(cx + dx), cy, 400)
            else -> throw ToolError("direction must be up, down, left or right")
        }
    }

    // ---------------------------------------------------------------- keys & text

    fun pressKey(key: String) {
        val action = when (key.lowercase()) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents", "app_switch" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            "power_dialog" -> AccessibilityService.GLOBAL_ACTION_POWER_DIALOG
            "lock_screen" -> AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
            "enter" -> return enter(focusedInput() ?: throw ToolError("No focused text field for enter"))
            "backspace", "delete" -> return backspace()
            else -> throw ToolError("Unknown key '$key'")
        }
        if (!svc.performGlobalAction(action)) throw ToolError("Key '$key' failed")
    }

    private fun focusedInput(): AccessibilityNodeInfo? {
        svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { if (it.isEditable) return it }
        val root = svc.rootInActiveWindow ?: return null
        return find(root) { it.isEditable && it.isFocused }
    }

    fun typeText(text: String, clear: Boolean, submit: Boolean) {
        val node = focusedInput() ?: throw ToolError("No focused text field. Tap a text field first.")
        val current = if (clear || node.isShowingHintText) "" else node.text?.toString() ?: ""
        setText(node, current + text)
        if (submit) enter(node)
    }

    private fun setText(node: AccessibilityNodeInfo, value: String) {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) throw ToolError("Field rejected the text")
        val sel = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, value.length)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, value.length)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
    }

    private fun backspace() {
        val node = focusedInput() ?: throw ToolError("No focused text field")
        val t = if (node.isShowingHintText) "" else node.text?.toString() ?: ""
        if (t.isNotEmpty()) setText(node, t.dropLast(1))
    }

    private fun enter(node: AccessibilityNodeInfo) {
        if (!node.performAction(AccessibilityAction.ACTION_IME_ENTER.id)) throw ToolError("Enter/submit not supported by this field")
    }

    // ---------------------------------------------------------------- UI tree

    private fun roots(): List<Pair<AccessibilityWindowInfo?, AccessibilityNodeInfo>> {
        val list = svc.windows.sortedByDescending { it.layer }.mapNotNull { w -> w.root?.let { w to it } }
        if (list.isNotEmpty()) return list
        return listOfNotNull(svc.rootInActiveWindow?.let { null to it })
    }

    private fun find(n: AccessibilityNodeInfo, pred: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (pred(n)) return n
        for (i in 0 until n.childCount) n.getChild(i)?.let { c -> find(c, pred)?.let { return it } }
        return null
    }

    private fun label(n: AccessibilityNodeInfo): String {
        val k = scale()
        val r = Rect().also { n.getBoundsInScreen(it) }
        val cls = n.className?.toString()?.substringAfterLast('.') ?: "View"
        val sb = StringBuilder(cls)
        n.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { sb.append(" \"").append(clip(it)).append('"') }
        n.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { sb.append(" desc=\"").append(clip(it)).append('"') }
        n.viewIdResourceName?.let { sb.append(" id=").append(it.substringAfter(":id/")) }
        sb.append(" @(${(r.exactCenterX() * k).roundToInt()},${(r.exactCenterY() * k).roundToInt()})")
        sb.append(" ${(r.width() * k).roundToInt()}x${(r.height() * k).roundToInt()}")
        val flags = mutableListOf<String>()
        if (n.isClickable) flags += "clickable"
        if (n.isLongClickable) flags += "long-clickable"
        if (n.isEditable) flags += "editable"
        if (n.isScrollable) flags += "scrollable"
        if (n.isCheckable) flags += if (n.isChecked) "checked" else "unchecked"
        if (n.isSelected) flags += "selected"
        if (n.isFocused) flags += "focused"
        if (!n.isEnabled) flags += "disabled"
        if (flags.isNotEmpty()) sb.append(" [").append(flags.joinToString(",")).append(']')
        return sb.toString()
    }

    private fun clip(s: String) = s.replace('\n', ' ').let { if (it.length > 100) it.take(100) + "…" else it }

    private fun interesting(n: AccessibilityNodeInfo) =
        !n.text.isNullOrBlank() || !n.contentDescription.isNullOrBlank() ||
            n.isClickable || n.isLongClickable || n.isEditable || n.isScrollable || n.isCheckable

    fun uiTree(): String {
        val sb = StringBuilder()
        var count = 0
        fun dump(n: AccessibilityNodeInfo, depth: Int) {
            if (!n.isVisibleToUser || count > 400) return
            var d = depth
            if (interesting(n)) {
                sb.append("  ".repeat(depth)).append(label(n)).append('\n')
                count++; d++
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { dump(it, d) }
        }
        for ((w, root) in roots()) {
            val type = when (w?.type) {
                AccessibilityWindowInfo.TYPE_APPLICATION -> "app"
                AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "keyboard"
                AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
                null -> "active"
                else -> "other"
            }
            sb.append("# window: $type ${root.packageName ?: ""} ${w?.title ?: ""}".trimEnd()).append('\n')
            dump(root, 0)
        }
        if (count > 400) sb.append("… truncated\n")
        val s = shotSize()
        return "Screen ${s.x}x${s.y} (screenshot pixel space). Format: Class \"text\" desc id @(centerX,centerY) WxH [flags]\n$sb"
    }

    /** Tap the [index]-th visible element whose text/description/id matches. Returns what was tapped. */
    fun tapText(query: String, exact: Boolean, index: Int): String {
        val q = query.trim().lowercase()
        val exactHits = mutableListOf<AccessibilityNodeInfo>()
        val partialHits = mutableListOf<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo) {
            if (!n.isVisibleToUser) return
            val fields = listOfNotNull(n.text?.toString(), n.contentDescription?.toString(),
                n.viewIdResourceName?.substringAfter(":id/")).map { it.trim().lowercase() }
            if (fields.any { it == q }) exactHits += n
            else if (!exact && fields.any { it.contains(q) }) partialHits += n
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it) }
        }
        roots().forEach { walk(it.second) }
        val hits = exactHits + partialHits
        if (hits.isEmpty()) throw ToolError("No visible element matching '$query'. Try get_ui or a screenshot.")
        val n = hits.getOrNull(index) ?: throw ToolError("Only ${hits.size} matches for '$query'")
        val r = Rect().also { n.getBoundsInScreen(it) }
        val k = scale()
        tap(r.exactCenterX() * k, r.exactCenterY() * k)
        return "Tapped ${label(n)}" + if (hits.size > 1) " (match ${index + 1} of ${hits.size})" else ""
    }

    // ---------------------------------------------------------------- apps

    fun apps(): List<Pair<String, String>> {
        val pm = svc.packageManager
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        return pm.queryIntentActivities(i, 0)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }
    }

    fun openApp(query: String): String {
        val all = apps()
        val q = query.trim()
        val m = all.firstOrNull { it.second == q }
            ?: all.firstOrNull { it.first.equals(q, true) }
            ?: all.firstOrNull { it.first.contains(q, true) }
            ?: all.firstOrNull { it.second.contains(q, true) }
            ?: throw ToolError("No app matching '$query'. Use list_apps.")
        val intent = svc.packageManager.getLaunchIntentForPackage(m.second)
            ?: throw ToolError("${m.first} has no launch activity")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        svc.startActivity(intent)
        return "Opened ${m.first} (${m.second})"
    }

    fun openUrl(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { svc.startActivity(intent) } catch (e: Exception) { throw ToolError("Nothing can open $url") }
    }

    fun info(): String {
        val r = screenSize(); val s = shotSize()
        return """
            Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})
            Screen: ${r.x}x${r.y} px; screenshot/coordinate space: ${s.x}x${s.y} (scale ${"%.3f".format(scale())})
            Foreground app: ${foregroundApp()}
        """.trimIndent()
    }

    companion object {
        private const val MIN_SHOT_INTERVAL = 350L
    }
}
