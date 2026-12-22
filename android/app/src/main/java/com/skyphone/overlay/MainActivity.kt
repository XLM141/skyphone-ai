package com.skyphone.overlay

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.*
import android.view.ViewGroup.LayoutParams.*
import android.widget.*
import com.skyphone.overlay.agent.AgentService
import com.skyphone.overlay.agent.AiConfig
import com.skyphone.overlay.agent.RootShell
import com.skyphone.overlay.input.SkyAccessibilityService
import com.skyphone.overlay.net.AuthManager
import com.skyphone.overlay.net.FastestAccess
import com.skyphone.overlay.net.SignIn
import com.skyphone.overlay.service.OverlayService
import com.skyphone.overlay.ui.*
import com.skyphone.overlay.webrtc.SkydiveRtcClient
import kotlinx.coroutines.*

enum class Page { HOME, GUIDE, SETTINGS, ACCOUNT, NETWORK, TOOLS, LOG, AI }

class MainActivity : Activity() {
    companion object {
        private const val MIC = 204
        private const val CAPTURE = 201
        private const val NOTIFY = 203
    }

    val prefs by lazy { getSharedPreferences("skyphone_prefs", MODE_PRIVATE) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val uiScope get() = scope
    private val fastest = FastestPrompt(this, scope)
    private var receipt: String? = null
    private lateinit var frame: FrameLayout
    private var page = Page.HOME
    private var replay = false
    private var accountFromHome = false
    val signIn by lazy { SignIn.get(this) }
    var account = Account.MISSING
        private set
    private var cancelled = false
    private var capturing = false
    private var waiting: Step? = null
    private var accessDeadline = 0L
    private var opened = SystemClock.elapsedRealtime()
    private var permissionTime = 0L
    private var promptAt = 0L
    private var launchPending = false
    private var grant: Intent? = null
    private var resumingVoice = false
    private var rendered: Step? = null
    private var resumed = false
    private val status get() = OverlayService.status
    fun hasMic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private fun step() = nextStep(status, account, hasMic(),
        SkyAccessibilityService.instance != null, OverlayService.instance?.muted == true, cancelled)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AuthManager.migrateNetwork(this)
        window.setDecorFitsSystemWindows(false)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        frame = FrameLayout(this).apply {
            setBackgroundColor(paper)
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        setContentView(frame)
        page = if (prefs.getBoolean("voice_guided", false)) Page.HOME else Page.GUIDE
        savedInstanceState?.let {
            page = Page.valueOf(it.getString("page")!!)
            cancelled = it.getBoolean("cancelled")
            replay = it.getBoolean("replay")
            accountFromHome = it.getBoolean("accountFromHome")
        }
        onBackInvokedDispatcher.registerOnBackInvokedCallback(0) { back() }
        refreshAccount()
        show(page)
        if (savedInstanceState == null) handle(intent)
        // Render readiness immediately. Polling still covers external permission and mute changes.
        scope.launch {
            OverlayService.changes.collect {
                if (resumed && page == Page.HOME && rendered != step()) show(Page.HOME)
            }
        }
        scope.launch {
            AgentService.state.collect {
                if (resumed && page == Page.HOME && prefs.getBoolean("agent_mode", true) && currentFocus !is EditText) {
                    show(Page.HOME)
                }
            }
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("page", page.name)
        out.putBoolean("replay", replay)
        out.putBoolean("accountFromHome", accountFromHome)
        out.putBoolean("cancelled", cancelled)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        fastest.cancel()
        opened = SystemClock.elapsedRealtime()
        handle(intent)
    }

    private fun handle(intent: Intent) {
        launchPending = false
        if (intent.action == Intent.ACTION_VIEW && intent.data != null) {
            val raw = intent.dataString.orEmpty()
            intent.data = null
            resumingVoice = false
            waiting = null
            capturing = false
            grant = null
            signIn.receive(raw)
            refreshAccount()
            show(Page.ACCOUNT)
            return
        }
        if (status.active || intent.action == Intent.ACTION_VIEW) {
            resumingVoice = false
            waiting = null
            capturing = false
            grant = null
            show(Page.HOME)
        } else if (intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER) &&
            intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0 &&
            !capturing && waiting == null && prefs.getBoolean("voice_guided", false)) {
            permissionTime = 0
            show(Page.HOME)
            launchPending = step() == Step.READY
        }
    }

    fun refreshAccount() {
        val creds = AuthManager.load(this)
        account = when {
            creds != null && !creds.isExpired() && !OverlayService.accountRejected -> Account.READY
            signIn.signedIn -> Account.IDENTITY
            creds == null && !signIn.expired -> Account.MISSING
            else -> Account.EXPIRED
        }
    }

    private val refresh = object : Runnable {
        override fun run() {
            if (!resumed) return
            if (page == Page.HOME) {
                if (accessDeadline > 0) {
                    if (SystemClock.elapsedRealtime() >= accessDeadline) accessDeadline = 0
                    else if (SkyAccessibilityService.instance != null) {
                        accessDeadline = 0
                        proceed(step())
                        return
                    }
                }
                val current = step()
                if (current != rendered) show(Page.HOME)
            }
            frame.removeCallbacks(this)
            if (page == Page.HOME) frame.postDelayed(this, 500)
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        signIn.onResult = { success ->
            OverlayService.accountReplaced()
            refreshAccount()
            if (success) {
                toast("已登录 ChatGPT")
                show(Page.HOME)
            } else show(Page.ACCOUNT)
        }
        signIn.expirePending()
        refreshAccount()
        if (page == Page.HOME && signIn.waiting) show(Page.ACCOUNT)
        else if (page == Page.SETTINGS || page == Page.ACCOUNT ||
            (page == Page.HOME && status.active)) show(page)
        frame.removeCallbacks(refresh)
        refresh.run()
    }

    override fun onPostResume() {
        super.onPostResume()
        if (page != Page.HOME || status.active) {
            launchPending = false
            resumingVoice = false
            grant = null
            return
        }
        if (waiting == Step.ACCESS || waiting == Step.MIC) {
            resumingVoice = if (waiting == Step.MIC) hasMic() else SkyAccessibilityService.instance != null
            if (waiting == Step.ACCESS && !resumingVoice) accessDeadline = SystemClock.elapsedRealtime() + 2000
            endPrompt()
        }
        grant?.let { data ->
            grant = null
            val handoffReceipt = receipt
            receipt = null
            if (!hasMic() || SkyAccessibilityService.instance == null) return
            runCatching {
                startForegroundService(Intent(this, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_START_SESSION
                    putExtra(OverlayService.EXTRA_RESULT_CODE, RESULT_OK)
                    putExtra(OverlayService.EXTRA_RESULT_DATA, data)
                    putExtra("opened", opened)
                    putExtra("permissions", permissionTime)
                    putExtra(FastestAccess.RECEIPT, handoffReceipt)
                })
            }.onFailure { toast("无法开始会话，请检查麦克风和共享权限") }
            return
        }
        if (resumingVoice || launchPending) {
            if (launchPending) fastest.beforeAutomaticStart()
            resumingVoice = false
            launchPending = false
            proceed(step())
        }
    }

    override fun onPause() {
        signIn.onResult = null
        if (fastest.checking) {
            fastest.cancel()
            if (page == Page.HOME) show(Page.HOME)
        }
        accessDeadline = 0
        resumed = false
        frame.removeCallbacks(refresh)
        super.onPause()
    }

    override fun onDestroy() {
        fastest.cancel()
        scope.cancel()
        super.onDestroy()
    }

    fun back() {
        when (page) {
            Page.GUIDE -> finishGuide()
            Page.HOME -> {
                cancelled = false
                waiting = null
                moveTaskToBack(true)
            }
            Page.SETTINGS -> show(Page.HOME)
            Page.LOG -> show(Page.TOOLS)
            Page.ACCOUNT -> {
                if (signIn.waiting || signIn.exchanging) signIn.cancel()
                show(if (accountFromHome) Page.HOME else Page.SETTINGS)
            }
            else -> show(Page.SETTINGS)
        }
    }

    fun startGuide() {
        replay = true
        show(Page.GUIDE)
    }

    private fun finishGuide() {
        prefs.edit().putBoolean("voice_guided", true).apply()
        show(if (replay) Page.SETTINGS else Page.HOME)
    }

    fun show(target: Page) {
        if (target != Page.HOME) fastest.cancel()
        if (target == Page.ACCOUNT) accountFromHome = page == Page.HOME || page == Page.ACCOUNT && accountFromHome
        if (target != page) window.insetsController?.hide(WindowInsets.Type.ime())
        page = target
        frame.removeCallbacks(refresh)
        if (resumed && page == Page.HOME) frame.postDelayed(refresh, 500)
        if (page in setOf(Page.NETWORK, Page.LOG, Page.ACCOUNT, Page.AI)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val content = when (target) {
            Page.HOME -> home()
            Page.GUIDE -> guide({
                replay = false
                finishGuide()
                beginVoice()
            }, ::finishGuide)
            else -> settingsPage(target)
        }
        val margin = if (resources.configuration.screenWidthDp < 360) 16 else 24
        content.setPadding(dp(margin), dp(10), dp(margin), dp(28))
        val scroller = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(content)
        }
        frame.removeAllViews()
        frame.addView(scroller, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER).apply {
            val limit = if (wide && page == Page.HOME) 780 else 520
            if (resources.configuration.screenWidthDp > limit) width = dp(limit)
        })
        scroller.alpha = .55f
        scroller.animate().alpha(1f).setDuration(160).start()
    }

    private val wide get() = resources.configuration.screenWidthDp >= 560 &&
        resources.configuration.screenHeightDp < 520

    private fun home() = stack().apply {
        val current = step()
        rendered = current
        val fast = fastest.selected
        val agentMode = prefs.getBoolean("agent_mode", true)
        put(stack(false).apply {
            put(label("Skyphone AI", 22, bold = true).apply { gravity = Gravity.START }, w = 0, weight = 1f)
            put(icon(Glyph.SETTINGS, "设置", soft) { show(Page.SETTINGS) }, w = dp(48), h = dp(48))
        })
        // Mode switcher: DeepSeek / General AI vs original ChatGPT Skydive
        put(stack(false).apply {
            background = shape(soft, 28)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            for ((labelText, isAgent) in listOf("DeepSeek / 通用 AI" to true, "ChatGPT 原版" to false)) {
                val selected = agentMode == isAgent
                val item = label(labelText, 14, if (selected) ink else muted, selected).apply {
                    isSelected = selected
                    action(if (selected) paper else android.graphics.Color.TRANSPARENT) {
                        if (!selected) {
                            prefs.edit().putBoolean("agent_mode", isAgent).apply()
                            show(Page.HOME)
                        }
                    }
                    if (selected) elevation = dp(1).toFloat()
                }
                put(item, w = 0, weight = 1f)
            }
        }, top = 10, w = minOf(dp(300), dp(resources.configuration.screenWidthDp - 48)))
        if (agentMode) {
            agentHome()
            return@apply
        }
        val heading = label(current.title, if (wide) 24 else 30, bold = true).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            isAccessibilityHeading = true
        }
        val sessionControls = status.active
        val identity = stack().apply {
            val size = if (wide) 74 else 112
            put(Brand(context), w = dp(size), h = dp(size))
            put(heading, if (wide) 14 else 28)
            val detail = when {
                current == Step.CONNECTING -> "连接完成后再说话"
                status.active && !OverlayService.notificationsVisible(context) -> "通知已关闭，请回到这里停止共享"
                status.active -> "正在共享屏幕 · 可从通知停止"
                current == Step.MIC -> "仅在会话期间使用，可随时静音"
                current == Step.READY -> "确认共享屏幕后即可连续说话"
                current == Step.RETRY -> OverlayService.failure
                else -> ""
            }
            if (detail.isNotEmpty()) put(label(detail, 16, muted), 12)
        }
        val controls = stack().apply {
            val vertical = !wide && resources.configuration.fontScale > 1.55f
            put(stack(vertical).apply {
                background = shape(soft, 28)
                setPadding(dp(4), dp(4), dp(4), dp(4))
                for (option in listOf("Default", "Fastest")) {
                    val selected = (option == "Fastest") == fast
                    val item = label(option, 16, if (selected) ink else muted, selected).apply {
                        isSelected = selected
                        action(if (selected) paper else android.graphics.Color.TRANSPARENT) {
                            if (!selected) fastest.select(!fast)
                        }
                        if (selected) elevation = dp(1).toFloat()
                    }
                    if (vertical) put(item) else put(item, w = 0, weight = 1f)
                }
            }, w = if (wide) MATCH_PARENT else minOf(dp(260), dp(resources.configuration.screenWidthDp - 48)))
            val hint = listOfNotNull(if (fast) FastestAccess.NOTICE else null,
                if (status.active) "切换速度下次会话生效" else null).joinToString(" · ")
            put(label(hint, 15, muted).apply { minimumHeight = dp(28) }, 6)
            if (sessionControls && current != Step.CONNECTING) {
                // Keep Stop attached so a tap immediately after Mute cannot be lost during layout.
                fun muteLabel(step: Step) = if (step == Step.MUTED) "恢复麦克风" else "静音"
                lateinit var muteButton: TextView
                muteButton = button(muteLabel(current)) {
                    if (status.active) {
                        OverlayService.instance?.toggleMute()
                        val next = step()
                        heading.text = next.title
                        muteButton.text = muteLabel(next)
                        rendered = next
                    }
                }
                put(muteButton, 8)
            }
            val checking = fastest.checking && !status.active
            val action = when {
                checking -> "正在检查 Fastest 资格…"
                capturing -> "等待授权…"
                else -> current.action
            }
            put(button(action, true) {
                if (sessionControls) {
                    if (status.active) OverlayService.instance?.stopSession("user_stop")
                } else if (current == step() && !capturing) beginVoice()
            }.apply { isEnabled = !capturing && !checking }, 16)
        }
        if (wide) {
            put(stack(false).apply {
                put(identity, w = 0, weight = 1f)
                put(View(context), w = dp(20), h = 1)
                put(controls, w = 0, weight = 1f)
            }, 12, weight = 1f)
        } else {
            put(View(context), h = dp(24), weight = 1f)
            put(identity)
            put(View(context), h = dp(36), weight = 1.15f)
            put(controls)
        }
    }

    private fun LinearLayout.agentHome() {
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        val cfg = AiConfig.load(this@MainActivity)
        val st = AgentService.state.value
        val hasAccess = SkyAccessibilityService.instance != null
        val micOk = hasMic()

        // API status card
        put(stack().apply {
            background = shape(soft, 16)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            val title = if (cfg.configured) "当前模型：${cfg.model}" else "尚未配置 API Key"
            val sub = if (cfg.configured) "${cfg.baseUrl}${if (cfg.vision) " · 可看图" else " · 纯文本"}" else "点击这里填写 DeepSeek 或其他 AI 接口"
            put(label(title, 15, ink, bold = true).apply { gravity = Gravity.START })
            put(label(sub, 13, muted).apply { gravity = Gravity.START }, 4)
            action(soft, 16) { show(Page.AI) }
        }, top = 14)

        // Permissions / Root quick actions
        if (!hasAccess || !micOk) {
            put(stack().apply {
                background = shape(soft, 16)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                if (!hasAccess) {
                    put(label("需要开启「Skyphone 操作助手」无障碍服务", 14, alert, bold = true).apply { gravity = Gravity.START })
                    put(stack(false).apply {
                        put(button("去系统开启", false) { open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }, w = 0, weight = 1f)
                        put(View(context), w = dp(8), h = 1)
                        put(button("Root 一键开启", true) {
                            scope.launch {
                                val ok = RootShell.enableAccessibility(this@MainActivity)
                                toast(if (ok) "已通过 Root 开启无障碍" else "Root 授权失败")
                                show(Page.HOME)
                            }
                        }, w = 0, weight = 1f)
                    }, top = 8)
                }
                if (!micOk) {
                    put(button("授权麦克风（语音指令）", false) {
                        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC)
                    }, top = 8)
                }
            }, top = 10)
        }

        // Pending safety confirmation
        st.pendingConfirm?.let { q ->
            put(stack().apply {
                background = shape(soft, 16, border = true)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                put(label("安全确认", 15, alert, bold = true).apply { gravity = Gravity.START })
                put(label(q, 14, ink).apply { gravity = Gravity.START }, 6)
                put(stack(false).apply {
                    put(button("拒绝并停止", false) { AgentService.instance?.resolveConfirm(false) }, w = 0, weight = 1f)
                    put(View(context), w = dp(8), h = 1)
                    put(button("允许这一次", true) { AgentService.instance?.resolveConfirm(true) }, w = 0, weight = 1f)
                }, top = 10)
            }, top = 10)
        }

        // Status & primary controls
        put(label(st.status, 15, ink, bold = true).apply { gravity = Gravity.START }, top = 14)

        put(stack(false).apply {
            val bubbleLabel = if (st.serviceActive) "关闭悬浮球" else "开启悬浮球（随叫随到）"
            put(button(bubbleLabel, !st.serviceActive) {
                if (st.serviceActive) AgentService.start(this@MainActivity, AgentService.ACTION_STOP_SERVICE)
                else AgentService.start(this@MainActivity, AgentService.ACTION_START)
            }, w = 0, weight = 1f)
            put(View(context), w = dp(8), h = 1)
            if (st.running || st.listening) {
                put(button("停止", true) { AgentService.start(this@MainActivity, AgentService.ACTION_STOP_TASK) }, w = 0, weight = 1f)
            } else {
                put(button("语音说话", true) {
                    if (!hasMic()) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC)
                    else AgentService.start(this@MainActivity, AgentService.ACTION_VOICE)
                }, w = 0, weight = 1f)
            }
        }, top = 10)

        // Direct text command input
        put(stack(false).apply {
            val input = EditText(context).apply {
                hint = "输入指令，如：打开微信 / 帮我看下通知"
                setTextColor(ink)
                setHintTextColor(muted)
                textSize = 15f
                background = shape(soft, 16)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setSingleLine()
                imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND
                setOnEditorActionListener { _, actionId, _ ->
                    if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
                        val t = text.toString().trim()
                        if (t.isNotEmpty()) {
                            setText("")
                            AgentService.start(this@MainActivity, AgentService.ACTION_RUN_TEXT, t)
                        }
                        true
                    } else false
                }
            }
            put(input, w = 0, weight = 1f)
            put(View(context), w = dp(8), h = 1)
            put(button("执行", true) {
                val t = input.text.toString().trim()
                if (t.isNotEmpty()) {
                    input.setText("")
                    AgentService.start(this@MainActivity, AgentService.ACTION_RUN_TEXT, t)
                }
            }, w = dp(76))
        }, top = 10)

        // Recent step & latency log
        if (st.logs.isNotEmpty()) {
            put(label(st.logs.takeLast(8).joinToString("\n"), 12, muted).apply {
                gravity = Gravity.START
            }, top = 12)
        }
    }

    fun beginVoice() {
        accessDeadline = 0
        opened = SystemClock.elapsedRealtime()
        permissionTime = 0
        proceed(step())
    }

    private fun prompt(step: Step) {
        waiting = step
        promptAt = SystemClock.elapsedRealtime()
    }

    private fun endPrompt() {
        permissionTime += SystemClock.elapsedRealtime() - promptAt
        waiting = null
    }

    private fun proceed(current: Step) {
        when (current) {
            Step.ACCOUNT, Step.EXPIRED -> {
                if (!signIn.waiting && !signIn.exchanging) signIn.start(this)
                show(Page.ACCOUNT)
            }
            Step.IDENTITY -> show(Page.ACCOUNT)
            Step.MIC -> {
                if (prefs.getBoolean("mic_asked", false) &&
                    !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                    toast("请在权限中允许使用麦克风")
                    prompt(Step.MIC)
                    open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                } else {
                    prefs.edit().putBoolean("mic_asked", true).apply()
                    prompt(current)
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC)
                }
            }
            Step.ACCESS -> AlertDialog.Builder(this)
                .setTitle(current.title)
                .setMessage("在已安装的服务中开启 Skyphone，允许它按你的指令点按、滑动和输入文字。")
                .setPositiveButton("前往设置") { _, _ ->
                    prompt(current)
                    open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }.setNegativeButton("稍后", null).show()
            Step.CONNECTING, Step.LIVE, Step.RUNNING, Step.MUTED -> OverlayService.instance?.stopSession("user_stop")
            Step.READY, Step.CANCELLED, Step.RETRY -> {
                if (!prefs.getBoolean("asked_notify", false) &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    prefs.edit().putBoolean("asked_notify", true).apply()
                    prompt(Step.READY)
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFY)
                } else capture()
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if ((requestCode != MIC && requestCode != NOTIFY) || waiting == null) return
        endPrompt()
        if (requestCode == MIC && !hasMic()) toast("未开启麦克风，可在首页重新授权")
        else resumingVoice = true
    }

    fun open(intent: Intent) {
        runCatching { startActivity(intent) }.onFailure { toast("无法打开，请从系统设置进入") }
    }

    fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    private fun capture() {
        if (capturing || status.active) return
        if (fastest.selected) fastest.request { requestProjection(it) } else requestProjection(null)
    }

    @Suppress("DEPRECATION")
    private fun requestProjection(authorization: String?) {
        if (!resumed || page != Page.HOME || capturing || status.active) return
        receipt = authorization
        capturing = true
        scope.launch(Dispatchers.Default) {
            runCatching { SkydiveRtcClient.initialize(applicationContext) }
        }
        prompt(Step.CANCELLED)
        show(Page.HOME)
        val manager = getSystemService(MediaProjectionManager::class.java)
        runCatching {
            val request = if (Build.VERSION.SDK_INT >= 34 && !prefs.getBoolean("single_app", false)) {
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else manager.createScreenCaptureIntent()
            startActivityForResult(request, CAPTURE)
        }.onFailure {
            capturing = false
            endPrompt()
            cancelled = true
            show(Page.HOME)
        }
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == CAPTURE && capturing) {
            endPrompt()
            capturing = false
            cancelled = resultCode != RESULT_OK || data == null
            if (!cancelled) grant = data
            show(Page.HOME)
        }
    }
}
