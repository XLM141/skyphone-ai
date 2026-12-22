package com.skyphone.overlay.agent

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import com.skyphone.overlay.OverlayLog
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.math.max

data class UiNode(
    val id: Int,
    val cls: String,
    val label: String,
    val l: Int, val t: Int, val r: Int, val b: Int,
    val clickable: Boolean = false,
    val longClickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val checked: Boolean = false,
    val focused: Boolean = false,
    val resId: String = "",
) {
    val cx: Int get() = (l + r) / 2
    val cy: Int get() = (t + b) / 2
    val area: Long get() = (r - l).toLong() * (b - t).toLong()
    fun contains(x: Int, y: Int) = x in l until r && y in t until b
}

data class ScreenSnapshot(
    val pkg: String,
    val w: Int,
    val h: Int,
    val nodes: List<UiNode>,
    val text: String,
    val imageDataUrl: String? = null,
) {
    fun node(id: Int): UiNode? = nodes.firstOrNull { it.id == id }

    /** Smallest node under a point, used to label coordinate taps for the safety check. */
    fun nodeAt(x: Int, y: Int): UiNode? = nodes.filter { it.contains(x, y) }.minByOrNull { it.area }

    fun toPxX(norm: Double): Int = (norm.coerceIn(0.0, 1000.0) * w / 1000.0).toInt().coerceIn(1, w - 2)
    fun toPxY(norm: Double): Int = (norm.coerceIn(0.0, 1000.0) * h / 1000.0).toInt().coerceIn(1, h - 2)

    /** All visible text, lowercased; used to spot confirmation dialogs like "确定删除？". */
    val allText: String by lazy { nodes.joinToString(" ") { it.label }.lowercase() }
}

object ScreenFormatter {
    /** Compact one-line-per-node format. Coordinates are per-mille (0-1000) so they work for any resolution. */
    fun format(pkg: String, w: Int, h: Int, nodes: List<UiNode>, maxChars: Int = 7000): String {
        val sb = StringBuilder()
        sb.append("应用:").append(pkg).append(" 屏幕:").append(w).append('x').append(h).append('\n')
        for (n in nodes) {
            val line = buildString {
                append('[').append(n.id).append("] ").append(n.cls)
                if (n.label.isNotBlank()) append(" \"").append(n.label.replace('\n', ' ').take(40)).append('"')
                append(" (").append(n.cx * 1000 / max(w, 1)).append(',').append(n.cy * 1000 / max(h, 1)).append(')')
                val flags = buildString {
                    if (n.clickable) append('c')
                    if (n.longClickable) append('l')
                    if (n.editable) append('e')
                    if (n.scrollable) append('s')
                }
                if (flags.isNotEmpty()) append(' ').append(flags)
                if (n.checked) append(" on")
                if (n.focused) append(" f")
            }
            if (sb.length + line.length + 1 > maxChars) {
                sb.append("…(其余控件已省略)\n")
                break
            }
            sb.append(line).append('\n')
        }
        if (nodes.isEmpty()) sb.append("(没有读到控件，可能是游戏/视频/安全页面)\n")
        return sb.toString()
    }
}

object ScreenReader {
    private const val NODE_LIMIT = 220

    /** Reads the active window through the already-connected accessibility service (in-process, typically 10–60 ms). */
    fun capture(service: AccessibilityService, w: Int, h: Int): ScreenSnapshot {
        val root = service.rootInActiveWindow
        val pkg = root?.packageName?.toString().orEmpty()
        val nodes = ArrayList<UiNode>(96)
        if (root != null) visit(root, w, h, 0, null, nodes)
        return ScreenSnapshot(pkg, w, h, nodes, ScreenFormatter.format(pkg, w, h, nodes))
    }

    private fun visit(n: AccessibilityNodeInfo, w: Int, h: Int, depth: Int, parentLabel: String?, out: MutableList<UiNode>) {
        if (out.size >= NODE_LIMIT || depth > 45) return
        if (!n.isVisibleToUser) return
        val rect = Rect()
        n.getBoundsInScreen(rect)
        if (rect.width() <= 1 || rect.height() <= 1 || rect.right <= 0 || rect.bottom <= 0 || rect.left >= w || rect.top >= h) return
        val own = (n.text?.toString()?.trim().orEmpty()).ifBlank { n.contentDescription?.toString()?.trim().orEmpty() }
            .ifBlank { if (n.isEditable) n.hintText?.toString()?.trim().orEmpty() else "" }
        val actionable = n.isClickable || n.isLongClickable || n.isEditable || n.isScrollable || n.isCheckable
        var labelForChildren = parentLabel
        if (actionable) {
            val label = own.ifBlank { descendantText(n, 3) }
            out.add(node(n, out.size + 1, rect, label))
            labelForChildren = label
        } else if (own.isNotBlank() && (parentLabel == null || !parentLabel.contains(own))) {
            out.add(node(n, out.size + 1, rect, own))
        }
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            visit(c, w, h, depth + 1, labelForChildren, out)
        }
    }

    private fun node(n: AccessibilityNodeInfo, id: Int, r: Rect, label: String) = UiNode(
        id = id,
        cls = n.className?.toString()?.substringAfterLast('.')?.take(18).orEmpty().ifBlank { "View" },
        label = label.take(60),
        l = r.left, t = r.top, r = r.right, b = r.bottom,
        clickable = n.isClickable,
        longClickable = n.isLongClickable,
        editable = n.isEditable,
        scrollable = n.isScrollable,
        checked = n.isChecked || n.isSelected,
        focused = n.isFocused,
        resId = n.viewIdResourceName.orEmpty(),
    )

    private fun descendantText(n: AccessibilityNodeInfo, depth: Int): String {
        if (depth == 0) return ""
        val parts = ArrayList<String>(2)
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            val t = (c.text?.toString()?.trim().orEmpty()).ifBlank { c.contentDescription?.toString()?.trim().orEmpty() }
            if (t.isNotBlank()) parts.add(t) else descendantText(c, depth - 1).takeIf { it.isNotBlank() }?.let(parts::add)
            if (parts.size >= 2) break
        }
        return parts.joinToString(" ").take(40)
    }

    /**
     * Screenshot through AccessibilityService.takeScreenshot (no root, no file written). Downscaled JPEG
     * as a data URL for vision models. Returns null on secure (FLAG_SECURE) screens or rate limiting.
     */
    suspend fun screenshot(service: AccessibilityService, maxSide: Int = 1024): String? = withTimeoutOrNull(1500) {
        suspendCancellableCoroutine { cont ->
            service.takeScreenshot(Display.DEFAULT_DISPLAY, service.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val url = runCatching {
                            val hb = result.hardwareBuffer
                            val hw = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                            hb.close()
                            val src = hw!!.copy(Bitmap.Config.ARGB_8888, false)
                            hw.recycle()
                            val scale = maxSide.toFloat() / max(src.width, src.height)
                            val bmp = if (scale < 1f) Bitmap.createScaledBitmap(src,
                                (src.width * scale).toInt(), (src.height * scale).toInt(), true) else src
                            val out = ByteArrayOutputStream()
                            bmp.compress(Bitmap.CompressFormat.JPEG, 70, out)
                            if (bmp !== src) bmp.recycle()
                            src.recycle()
                            "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                        }.onFailure { OverlayLog.w("screenshot encode failed") }.getOrNull()
                        if (cont.isActive) cont.resume(url)
                    }

                    override fun onFailure(errorCode: Int) {
                        OverlayLog.w("takeScreenshot failed code=$errorCode")
                        if (cont.isActive) cont.resume(null)
                    }
                })
        }
    }
}
