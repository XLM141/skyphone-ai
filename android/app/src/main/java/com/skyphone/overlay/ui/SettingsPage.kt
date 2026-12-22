package com.skyphone.overlay.ui

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import com.skyphone.overlay.MainActivity
import com.skyphone.overlay.OverlayLog
import com.skyphone.overlay.Page
import com.skyphone.overlay.agent.AiConfig
import com.skyphone.overlay.agent.RootShell
import com.skyphone.overlay.input.SkyAccessibilityService
import com.skyphone.overlay.net.AuthManager
import com.skyphone.overlay.net.SkydiveApi
import com.skyphone.overlay.service.OverlayService
import kotlinx.coroutines.launch

private fun LinearLayout.section(title: String) {
    put(context.label(title, 15, context.muted).apply { gravity = Gravity.START }, 26)
}

private fun LinearLayout.row(title: String, value: String = "", open: () -> Unit) {
    with(context) {
        put(stack(false).apply {
            action(radius = 12, click = open)
            minimumHeight = dp(60)
            setPadding(0, dp(8), 0, dp(8))
            put(label(title, 17).apply { gravity = Gravity.START }, w = 0, weight = 1f)
            if (value.isNotBlank()) put(label(value, 15, muted).apply {
                maxWidth = dp(resources.configuration.screenWidthDp.coerceAtMost(500) / 3)
            }, w = WRAP_CONTENT)
            put(icon(Glyph.NEXT).apply { alpha = .5f }, w = dp(26), h = dp(24))
        })
        put(View(this).apply { setBackgroundColor(edge) }, h = 1)
    }
}

private fun LinearLayout.field(title: String, placeholder: String, initial: String = ""): EditText {
    section(title)
    return with(context) {
        EditText(this).apply {
            hint = placeholder
            contentDescription = title
            setText(initial)
            setTextColor(ink)
            setHintTextColor(muted)
            textSize = 16f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            isSaveEnabled = false
            setSingleLine()
            minimumHeight = dp(56)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = shape(soft, 16)
        }.also { put(it, 10) }
    }
}

fun MainActivity.settingsPage(page: Page) = stack().apply {
    gravity = Gravity.TOP
    val title = when (page) {
        Page.AI -> "AI 引擎与接口"
        Page.ACCOUNT -> "账号"
        Page.NETWORK -> "网络"
        Page.TOOLS -> "诊断与测试"
        Page.LOG -> "最近日志"
        else -> "设置"
    }
    put(stack(false).apply {
        put(icon(Glyph.BACK, "返回") { back() }, w = dp(48), h = dp(48))
        put(label(title, 20, bold = true).apply { isAccessibilityHeading = true }, w = 0, weight = 1f)
        put(View(context), w = dp(48), h = dp(48))
    })
    val accountLabel = when (account) {
        Account.MISSING -> "未连接"
        Account.EXPIRED -> "已过期"
        Account.IDENTITY -> "已登录"
        Account.READY -> "已连接"
    }
    val aiCfg = AiConfig.load(this@settingsPage)
    val aiLabel = if (aiCfg.configured) aiCfg.model else "未配置"
    when (page) {
        Page.SETTINGS -> {
            section("使用偏好")
            row("AI 引擎与接口", aiLabel) { show(Page.AI) }
            row("账号（ChatGPT 原版）", accountLabel) { show(Page.ACCOUNT) }
            row("语音控制", if (OverlayService.status.active) "返回会话" else "开启") {
                show(Page.HOME)
                if (!OverlayService.status.active) beginVoice()
            }
            if (Build.VERSION.SDK_INT >= 34) {
                val single = prefs.getBoolean("single_app", false)
                row("共享范围", if (single) "每次询问" else "整个屏幕") {
                    prefs.edit().putBoolean("single_app", !single).apply()
                    show(page)
                }
            }
            row("重看新手引导") { startGuide() }
            section("系统权限")
            row("麦克风", if (hasMic()) "已允许" else "未允许") {
                open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
            row("无障碍服务", if (SkyAccessibilityService.instance != null) "已连接" else "未连接") {
                open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            row("通知", if (OverlayService.notificationsVisible(context)) "已开启" else "已关闭") {
                open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            }
            section("高级")
            row("网络") { show(Page.NETWORK) }
            row("诊断与测试") { show(Page.TOOLS) }
        }
        Page.ACCOUNT -> {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            put(Brand(context), 44, dp(72), dp(72))
            val title = when (account) {
                Account.READY, Account.IDENTITY -> "已登录 ChatGPT"
                Account.EXPIRED -> "登录已失效"
                Account.MISSING -> "使用 ChatGPT 登录"
            }
            put(label(title, 25, bold = true), 22)
            val description = when {
                account == Account.READY -> "本机的实时会话授权有效。"
                account == Account.IDENTITY -> "身份验证已完成。此登录方式暂不支持实时会话。"
                !signIn.configured -> "当前版本尚未开放安卓登录。"
                signIn.message.isNotEmpty() -> signIn.message
                signIn.waiting -> "请在浏览器中完成登录。"
                else -> "在浏览器中授权后会自动返回。当前仅支持身份验证。"
            }
            put(label(description, 16, muted), 18)
            if (signIn.configured && account in setOf(Account.EXPIRED, Account.MISSING)) {
                if (!signIn.exchanging) {
                    put(button(if (signIn.waiting || signIn.message.isNotEmpty()) "重新登录" else "使用 ChatGPT 登录", true) {
                        signIn.start(this@settingsPage)
                        show(Page.ACCOUNT)
                    }, 30)
                }
                if (signIn.waiting || signIn.exchanging) {
                    put(button("取消登录") {
                        signIn.cancel()
                        back()
                        toast("已取消登录")
                    }, 12)
                }
            }
            if (account != Account.MISSING) {
                put(button("退出登录") {
                    AlertDialog.Builder(context).setTitle("退出登录？")
                        .setMessage("将结束当前会话并移除本机登录信息。当前版本无法恢复实时会话授权。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("退出登录") { _, _ ->
                            OverlayService.instance?.stopSession("logout")
                            val cleared = signIn.logout() and AuthManager.clearSession(filesDir)
                            OverlayService.accountReplaced()
                            refreshAccount()
                            show(Page.ACCOUNT)
                            toast(if (cleared) "已退出登录" else "退出失败，请重试")
                        }.show()
                }, 30)
            }
        }
        Page.NETWORK -> {
            val proxy = field("HTTP 代理（可选）", "留空使用系统网络", prefs.getString("http_proxy", "").orEmpty())
            put(label("仅用于 HTTPS 连接，不代理音视频流量。", 16, muted), 18)
            fun save(value: String) {
                prefs.edit().putString("http_proxy", value).apply()
                toast(if (value.isEmpty()) "已恢复系统网络" else "已保存，下次连接生效")
                back()
            }
            put(button("保存", true) {
                val value = proxy.text.toString().trim()
                if (SkydiveApi.validProxy(value)) save(value)
                else {
                    proxy.error = "请输入有效的 HTTP 代理地址，如 127.0.0.1:7890"
                    proxy.requestFocus()
                }
            }, 30)
            put(button("清除代理") { save("") }, 12)
        }
        Page.TOOLS -> {
            section("屏幕共享")
            row("保存当前画面") { confirmSnapshot() }
            row("防截屏测试") { open(Intent(context, SecureTestActivity::class.java)) }
            section("无障碍")
            val input = field("中文输入测试", "测试文字会出现在这里")
            input.inputType = InputType.TYPE_CLASS_TEXT
            row("输入「你好，Skyphone」") {
                input.requestFocus()
                input.postDelayed({
                    val svc = SkyAccessibilityService.instance
                    if (svc == null) toast("请先开启无障碍服务") else svc.typeText("你好，Skyphone")
                }, 250)
            }
            row("最近日志") { show(Page.LOG) }
        }
        Page.AI -> {
            var vision = aiCfg.vision
            var humanize = aiCfg.humanize
            var asrMode = aiCfg.asrMode

            val baseUrl = field("API 地址（兼容 OpenAI 格式）", "https://api.deepseek.com", aiCfg.baseUrl)
            val apiKey = field("API Key", "sk-...", aiCfg.apiKey).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            val model = field("模型名称", "deepseek-chat", aiCfg.model)

            section("一键填入常用服务")
            for (preset in AiConfig.PRESETS) {
                row(preset.name, preset.model) {
                    baseUrl.setText(preset.baseUrl)
                    model.setText(preset.model)
                    vision = preset.vision
                    toast("已填入 ${preset.name}，填好 API Key 后点保存")
                }
            }

            section("识屏与风控")
            row("发送屏幕截图（仅限多模态模型）", if (vision) "开启" else "关闭") {
                vision = !vision
                toast(if (vision) "已开启截图（DeepSeek 纯文本不支持，请用 VL/GPT-4o/Gemini）" else "已关闭截图，仅发控件文字")
            }
            row("微信/敏感应用拟人防风控", if (humanize) "开启（推荐）" else "关闭") {
                humanize = !humanize
                toast(if (humanize) "已开启拟人点击与节奏控制" else "已关闭（全速点击）")
            }

            section("语音识别（ASR）")
            row("识别方式", if (asrMode == AiConfig.ASR_CLOUD) "云端接口" else "系统本机") {
                asrMode = if (asrMode == AiConfig.ASR_CLOUD) AiConfig.ASR_SYSTEM else AiConfig.ASR_CLOUD
                toast(if (asrMode == AiConfig.ASR_CLOUD) "已切换为云端语音识别，请保存" else "已切换为系统语音识别，请保存")
            }
            val asrUrl = field("云端语音 API 地址（可选）", "https://api.siliconflow.cn/v1", aiCfg.asrBaseUrl)
            val asrKey = field("云端语音 API Key（可选）", "sk-...", aiCfg.asrKey).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            val asrModel = field("云端语音模型（可选）", "FunAudioLLM/SenseVoiceSmall", aiCfg.asrModel)

            put(button("保存配置", true) {
                val next = aiCfg.copy(
                    baseUrl = baseUrl.text.toString().trim(),
                    apiKey = apiKey.text.toString().trim(),
                    model = model.text.toString().trim(),
                    vision = vision,
                    asrMode = asrMode,
                    asrBaseUrl = asrUrl.text.toString().trim(),
                    asrKey = asrKey.text.toString().trim(),
                    asrModel = asrModel.text.toString().trim(),
                    humanize = humanize,
                )
                AiConfig.save(this@settingsPage, next)
                toast("已保存 AI 配置")
                back()
            }, 24)

            section("Root 辅助（仅改本应用权限与白名单，绝不读写文件）")
            row("用 Root 开启无障碍服务") {
                uiScope.launch {
                    val ok = RootShell.enableAccessibility(this@settingsPage)
                    toast(if (ok) "已通过 Root 开启无障碍" else "Root 授权失败或未 Root")
                }
            }
            row("用 Root 加入省电白名单（随叫随到）") {
                uiScope.launch {
                    val ok = RootShell.whitelistBattery(this@settingsPage)
                    toast(if (ok) "已加入电池白名单" else "Root 授权失败或未 Root")
                }
            }
        }
        Page.LOG -> put(label(OverlayLog.snapshot().takeLast(40).reversed().joinToString("\n\n")
            .ifBlank { "暂无记录" }, 15, muted).apply { gravity = Gravity.START }, 22)
        else -> error("Unexpected settings page")
    }
}

fun android.app.Activity.confirmSnapshot() {
    if (!OverlayService.status.active) {
        android.widget.Toast.makeText(this, "请先开始共享屏幕", android.widget.Toast.LENGTH_SHORT).show()
        return
    }
    AlertDialog.Builder(this).setTitle("将画面保存到本机？")
        .setMessage("请先确认画面中没有敏感信息。")
        .setPositiveButton("保存") { _, _ -> OverlayService.instance?.saveCaptureSnapshot("manual") }
        .setNegativeButton("取消", null).show()
}
