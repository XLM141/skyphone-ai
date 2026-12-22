package com.skyphone.overlay.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.InputMethod
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import com.skyphone.overlay.OverlayLog
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.abs

class SkyAccessibilityService : AccessibilityService(), InputBackend {

    private data class TextTarget(
        val packageName: String?,
        val viewId: String?,
        val bounds: ScreenBounds,
        val atMs: Long,
    )

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var lastTextTarget: TextTarget? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        OverlayLog.i("AccessibilityService connected (canPerformGestures=true)")
        onConnectionChanged?.invoke(true)
        com.skyphone.overlay.agent.AgentService.instance?.ensureOverlay()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        lastEventAt = SystemClock.elapsedRealtime()
        lastFocusedPackage = event?.packageName?.toString() ?: lastFocusedPackage
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            lastTextTarget = null
        }
    }

    override fun onInterrupt() {
        OverlayLog.w("AccessibilityService onInterrupt")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        lastTextTarget = null
        OverlayLog.w("AccessibilityService unbound")
        onConnectionChanged?.invoke(false)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        lastTextTarget = null
        onConnectionChanged?.invoke(false)
        super.onDestroy()
    }

    override suspend fun tap(x: Float, y: Float, durationMs: Long): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatchStrokes(listOf(stroke), "tap(${x.toInt()},${y.toInt()},${durationMs}ms)")
    }

    override suspend fun swipe(points: List<Pair<Float, Float>>, durationMs: Long): Boolean {
        if (points.isEmpty()) return false
        val path = Path().apply {
            moveTo(points.first().first, points.first().second)
            for (i in 1 until points.size) lineTo(points[i].first, points[i].second)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatchStrokes(listOf(stroke), "swipe(pts=${points.size},${durationMs}ms)")
    }

    override suspend fun pinch(cx: Float, cy: Float, startHalfSpan: Float, endHalfSpan: Float, durationMs: Long): Boolean {
        val steps = 10
        val p1 = Path()
        val p2 = Path()
        for (i in 0..steps) {
            val t = i.toFloat() / steps
            val span = startHalfSpan + (endHalfSpan - startHalfSpan) * t
            val x1 = cx - span
            val x2 = cx + span
            if (i == 0) {
                p1.moveTo(x1, cy)
                p2.moveTo(x2, cy)
            } else {
                p1.lineTo(x1, cy)
                p2.lineTo(x2, cy)
            }
        }
        val s1 = GestureDescription.StrokeDescription(p1, 0L, durationMs)
        val s2 = GestureDescription.StrokeDescription(p2, 0L, durationMs)
        return dispatchStrokes(listOf(s1, s2), "pinch(span=${startHalfSpan.toInt()}->${endHalfSpan.toInt()})")
    }

    suspend fun continuousStrokeTest(x: Float, y: Float): Boolean {
        val p1 = Path().apply {
            moveTo(x, y)
            lineTo(x + 40f, y - 160f)
        }
        val first = GestureDescription.StrokeDescription(p1, 0L, 160L, true)
        val ok1 = dispatchStrokes(listOf(first), "continueStroke.part1")
        if (!ok1) return false
        val p2 = Path().apply {
            moveTo(x + 40f, y - 160f)
            lineTo(x + 120f, y - 320f)
        }
        val second = first.continueStroke(p2, 0L, 160L, false)
        return dispatchStrokes(listOf(second), "continueStroke.part2")
    }

    private suspend fun dispatchStrokes(strokes: List<GestureDescription.StrokeDescription>, label: String): Boolean {
        val builder = GestureDescription.Builder()
        for (s in strokes) builder.addStroke(s)
        val gesture = builder.build()
        val t0 = SystemClock.elapsedRealtime()
        val ok = suspendCancellableCoroutine { cont ->
            val accepted = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                mainHandler,
            )
            if (!accepted && cont.isActive) {
                cont.resume(false)
            }
        }
        val elapsed = SystemClock.elapsedRealtime() - t0
        OverlayLog.i("dispatchGesture $label -> completed=$ok in ${elapsed}ms")
        return ok
    }

    override fun globalBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    override fun globalHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    override fun globalRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)
    override fun globalNotifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)

    override fun typeText(text: String): String {
        if (text.isEmpty()) return InputStatus.EMPTY
        runCatching {
            val ic = inputMethod?.currentInputConnection
            if (ic != null) {
                ic.commitText(text, 1, null)
                lastTextTarget = null
                return InputStatus.IME_COMMIT_TEXT
            }
        }.onFailure {
            OverlayLog.w("commitText failed")
        }

        val focused = findEditableFocus(rootInActiveWindow)
        if (focused != null) {
            val ok = setNodeText(focused, text)
            if (ok) rememberTextTarget(focused)
            recycle(focused)
            if (ok) return InputStatus.ACTION_SET_TEXT
        }

        val target = focusedOrEditable(rootInActiveWindow)
        if (target != null) {
            val pasted = runCatching {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("skyphone", text))
                target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }.onFailure {
                OverlayLog.w("clipboard paste failed")
            }.getOrDefault(false)
            if (pasted) rememberTextTarget(target)
            recycle(target)
            if (pasted) return InputStatus.CLIPBOARD_PASTE
        }
        return InputStatus.NO_INPUT_TARGET
    }

    override fun pressEnter(): String {
        val im = runCatching { inputMethod }.getOrNull()
        val ic = runCatching { im?.currentInputConnection }.getOrNull()
        val options = runCatching { im?.currentInputEditorInfo?.imeOptions ?: 0 }.getOrDefault(0)
        return dispatchEnter(
            hasImeConnection = ic != null,
            imeAction = options and EditorInfo.IME_MASK_ACTION,
            imeNoEnterAction = (options and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0,
            performImeAction = { action ->
                runCatching { ic?.performEditorAction(action); true }.getOrDefault(false)
            },
            sendImeEnter = { sendImeKey(ic, KeyEvent.KEYCODE_ENTER) },
            findNodeTarget = { withKeyTarget(::nodeEnterTarget) },
        ).also { status ->
            if (status != InputStatus.NO_INPUT_TARGET && status != InputStatus.UNHANDLED) {
                lastTextTarget = null
            }
        }
    }

    override fun pressKeyCode(keyCode: Int): Boolean =
        sendImeKey(inputMethod?.currentInputConnection, keyCode)

    override fun backspace(): String {
        val ic = inputMethod?.currentInputConnection
        if (ic != null) {
            if (runCatching { ic.deleteSurroundingText(1, 0); true }.getOrDefault(false)) {
                return InputStatus.IME_DELETE
            }
            if (sendImeKey(ic, KeyEvent.KEYCODE_DEL)) return InputStatus.IME_KEYEVENT
        }
        return withKeyTarget { node ->
            if (node.isPassword) return@withKeyTarget InputStatus.UNHANDLED
            val current = node.text?.toString().orEmpty()
            if (current.isEmpty()) return@withKeyTarget InputStatus.NODE_EMPTY
            if (setNodeText(node, dropLastCodePoint(current))) InputStatus.NODE_SET_TEXT else InputStatus.UNHANDLED
        } ?: if (ic != null) InputStatus.UNHANDLED else InputStatus.NO_INPUT_TARGET
    }

    private fun sendImeKey(ic: InputMethod.AccessibilityInputConnection?, keyCode: Int): Boolean {
        if (ic == null) return false
        return runCatching {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            true
        }.getOrDefault(false)
    }

    private fun setNodeText(node: AccessibilityNodeInfo, text: CharSequence): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }
            .getOrDefault(false)
    }

    private fun nodeEnterTarget(node: AccessibilityNodeInfo): NodeEnterTarget {
        val actions = node.actionList
        val hasImeEnter = actions.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id }
        val hasSetText = actions.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
        return NodeEnterTarget(
            supportsImeEnter = hasImeEnter,
            isMultiLine = node.isMultiLine,
            isPassword = node.isPassword,
            performImeEnter = {
                runCatching { node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) }
                    .getOrDefault(false)
            },
            insertNewline = {
                hasSetText && setNodeText(node, node.text?.toString().orEmpty() + "\n")
            },
        )
    }

    private inline fun <T> withKeyTarget(block: (AccessibilityNodeInfo) -> T): T? {
        val root = rootInActiveWindow ?: return null
        val target = resolveKeyTarget(root) ?: return null
        return try {
            if (target.isEditable && target.isEnabled && target.isVisibleToUser) block(target) else null
        } finally {
            recycle(target)
        }
    }

    private fun resolveKeyTarget(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null) {
            if (focused.isEditable) return focused
            recycle(focused)
        }
        val recent = lastTextTarget ?: return null
        if (SystemClock.elapsedRealtime() - recent.atMs > RECENT_TEXT_TARGET_MS) return null
        if (recent.packageName != null && root.packageName?.toString() != recent.packageName) return null
        return findMatchingEditable(root, recent)
    }

    private fun rememberTextTarget(node: AccessibilityNodeInfo) {
        val rect = Rect()
        runCatching { node.getBoundsInScreen(rect) }
        lastTextTarget = TextTarget(
            packageName = node.packageName?.toString(),
            viewId = node.viewIdResourceName,
            bounds = ScreenBounds(rect.left, rect.top, rect.right, rect.bottom),
            atMs = SystemClock.elapsedRealtime(),
        )
    }

    private fun findMatchingEditable(node: AccessibilityNodeInfo, target: TextTarget): AccessibilityNodeInfo? {
        if (node.isEditable && node.isVisibleToUser) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val matches = if (target.viewId != null) {
                node.viewIdResourceName == target.viewId
            } else {
                abs(rect.left - target.bounds.left) <= 24 && abs(rect.top - target.bounds.top) <= 24 &&
                    abs(rect.right - target.bounds.right) <= 24 && abs(rect.bottom - target.bounds.bottom) <= 24
            }
            if (matches) {
                @Suppress("DEPRECATION")
                return AccessibilityNodeInfo.obtain(node)
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findMatchingEditable(child, target)
            recycle(child)
            if (found != null) return found
        }
        return null
    }

    private fun findEditableFocus(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (root == null) return null
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) return focused
        if (focused != null) recycle(focused)
        return findFirstEditable(root)
    }

    private fun focusedOrEditable(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (root == null) return null
        return root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFirstEditable(root)
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isVisibleToUser) {
            @Suppress("DEPRECATION")
            return AccessibilityNodeInfo.obtain(node)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFirstEditable(child)
            recycle(child)
            if (found != null) return found
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun recycle(node: AccessibilityNodeInfo) {
        node.recycle()
    }

    companion object {
        private const val RECENT_TEXT_TARGET_MS = 3_000L

        @Volatile
        var instance: SkyAccessibilityService? = null
            private set

        @Volatile
        var lastFocusedPackage: String? = null
            private set

        /** elapsedRealtime of the latest accessibility event; used to detect when the UI has settled. */
        @Volatile
        var lastEventAt: Long = 0L
            private set

        @Volatile
        var onConnectionChanged: ((Boolean) -> Unit)? = null

        internal fun containsComponent(enabledList: String?, expectedComponent: String, masterEnabled: Boolean): Boolean {
            if (!masterEnabled || enabledList.isNullOrEmpty()) return false
            return enabledList.split(':').any { it.equals(expectedComponent, ignoreCase = true) }
        }

        fun isEnabledInSettings(context: Context): Boolean {
            val resolver = context.contentResolver
            val master = Settings.Secure.getInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
            val enabled = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            val expected = ComponentName(context, SkyAccessibilityService::class.java).flattenToString()
            return containsComponent(enabled, expected, master)
        }
    }
}
