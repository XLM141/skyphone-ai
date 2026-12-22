package com.skyphone.overlay.agent

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.skyphone.overlay.ui.Glyph
import com.skyphone.overlay.ui.action
import com.skyphone.overlay.ui.button
import com.skyphone.overlay.ui.dp
import com.skyphone.overlay.ui.edge
import com.skyphone.overlay.ui.icon
import com.skyphone.overlay.ui.ink
import com.skyphone.overlay.ui.label
import com.skyphone.overlay.ui.muted
import com.skyphone.overlay.ui.paper
import com.skyphone.overlay.ui.put
import com.skyphone.overlay.ui.shape
import com.skyphone.overlay.ui.soft
import com.skyphone.overlay.ui.stack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Floating bubble + expandable command bar attached via TYPE_ACCESSIBILITY_OVERLAY
 * (no extra overlay permission required once the accessibility service is enabled).
 */
@SuppressLint("ClickableViewAccessibility")
class AgentOverlay(
    private val context: Context,
    private val accessibilityService: AccessibilityService,
    private val onVoice: () -> Unit,
    private val onSendText: (String) -> Unit,
    private val onStop: () -> Unit,
    private val onConfirm: (Boolean) -> Unit,
) {
    private val wm = accessibilityService.getSystemService(WindowManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectorJob: Job? = null
    private var rootView: LinearLayout? = null
    private var expanded = false

    private var bubbleView: View? = null
    private var panelView: LinearLayout? = null
    private var statusView: TextView? = null
    private var inputView: EditText? = null
    private var confirmBox: LinearLayout? = null
    private var confirmText: TextView? = null
    private var stopBtn: View? = null

    private val params = WindowManager.LayoutParams(
        WRAP_CONTENT,
        WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.END
        x = context.dp(12)
        y = context.dp(160)
    }

    fun show() {
        if (rootView != null) return
        val container = buildUi()
        rootView = container
        runCatching { wm.addView(container, params) }
        collectorJob = scope.launch {
            AgentService.state.collect { s -> render(s) }
        }
    }

    fun hide() {
        collectorJob?.cancel()
        collectorJob = null
        rootView?.let { v -> runCatching { wm.removeView(v) } }
        rootView = null
        scope.cancel()
    }

    fun setExpanded(expand: Boolean) {
        if (expanded == expand) return
        expanded = expand
        bubbleView?.visibility = if (expanded) View.GONE else View.VISIBLE
        panelView?.visibility = if (expanded) View.VISIBLE else View.GONE
        if (expanded) {
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            params.width = minOf(context.dp(330), context.resources.displayMetrics.widthPixels - context.dp(24))
        } else {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            params.width = WRAP_CONTENT
        }
        rootView?.let { runCatching { wm.updateViewLayout(it, params) } }
    }

    private fun render(s: AgentUiState) {
        statusView?.text = s.status
        stopBtn?.visibility = if (s.running || s.listening) View.VISIBLE else View.GONE
        val q = s.pendingConfirm
        if (q != null) {
            confirmText?.text = q
            confirmBox?.visibility = View.VISIBLE
        } else {
            confirmBox?.visibility = View.GONE
        }
    }

    private fun buildUi(): LinearLayout = context.stack().apply {
        // 1. Collapsed floating pill ("AI")
        val pill = context.label("AI", 14, context.paper, bold = true).apply {
            background = context.shape(context.ink, 24)
            setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
            elevation = context.dp(4).toFloat()
            var startX = 0; var startY = 0
            var touchX = 0f; var touchY = 0f
            var moved = false
            setOnTouchListener { _, ev ->
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = params.x; startY = params.y
                        touchX = ev.rawX; touchY = ev.rawY
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (touchX - ev.rawX).toInt()
                        val dy = (ev.rawY - touchY).toInt()
                        if (abs(dx) > 8 || abs(dy) > 8) moved = true
                        params.x = (startX + dx).coerceAtLeast(0)
                        params.y = (startY + dy).coerceAtLeast(context.dp(32))
                        rootView?.let { runCatching { wm.updateViewLayout(it, params) } }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) setExpanded(true)
                        true
                    }
                    else -> false
                }
            }
        }
        bubbleView = pill
        put(pill, w = WRAP_CONTENT, h = WRAP_CONTENT)

        // 2. Expanded compact bar
        val panel = context.stack().apply {
            visibility = View.GONE
            background = context.shape(context.paper, 20, border = true)
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(12))
            elevation = context.dp(6).toFloat()

            // Header row: status + stop + close
            put(context.stack(false).apply {
                val st = context.label("待命", 14, context.ink, bold = true).apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    maxLines = 2
                }
                statusView = st
                put(st, w = 0, weight = 1f)

                val stop = context.icon(Glyph.STOP, "停止") { onStop() }.apply {
                    visibility = View.GONE
                }
                stopBtn = stop
                put(stop, w = context.dp(36), h = context.dp(36))
                put(context.icon(Glyph.CLOSE, "收起") { setExpanded(false) }, w = context.dp(36), h = context.dp(36))
            })

            // Safety confirmation box (shown only when SafetyGuard triggers)
            val cBox = context.stack().apply {
                visibility = View.GONE
                background = context.shape(context.soft, 14, border = true)
                setPadding(context.dp(10), context.dp(10), context.dp(10), context.dp(10))
                val qText = context.label("", 14, context.ink, bold = true).apply { gravity = Gravity.START }
                confirmText = qText
                put(qText)
                put(context.stack(false).apply {
                    put(context.button("拒绝并停止", false) { onConfirm(false) }, w = 0, weight = 1f)
                    put(View(context), w = context.dp(8), h = 1)
                    put(context.button("允许这一次", true) { onConfirm(true) }, w = 0, weight = 1f)
                }, top = 8)
            }
            confirmBox = cBox
            put(cBox, top = 8)

            // Input row: mic + text box + send
            put(context.stack(false).apply {
                put(context.icon(Glyph.MIC, "语音", context.ink) { onVoice() }, w = context.dp(42), h = context.dp(42))
                val et = EditText(context).apply {
                    hint = "输入指令，如：给张三发微信"
                    setTextColor(context.ink)
                    setHintTextColor(context.muted)
                    textSize = 14f
                    background = context.shape(context.soft, 14)
                    setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
                    imeOptions = EditorInfo.IME_ACTION_SEND
                    setSingleLine()
                    setOnEditorActionListener { _, actionId, _ ->
                        if (actionId == EditorInfo.IME_ACTION_SEND) {
                            val t = text.toString().trim()
                            if (t.isNotEmpty()) { setText(""); onSendText(t) }
                            true
                        } else false
                    }
                }
                inputView = et
                put(et, w = 0, weight = 1f)
                put(context.icon(Glyph.SEND, "发送", Color.TRANSPARENT) {
                    val t = et.text.toString().trim()
                    if (t.isNotEmpty()) { et.setText(""); onSendText(t) }
                }, w = context.dp(42), h = context.dp(42))
            }, top = 8)
        }
        panelView = panel
        put(panel, w = MATCH_PARENT, h = WRAP_CONTENT)
    }
}
