package com.skyphone.overlay.agent

import android.content.Context
import android.os.SystemClock
import com.skyphone.overlay.OverlayLog
import com.skyphone.overlay.capture.Geometry
import com.skyphone.overlay.input.AppLauncher
import com.skyphone.overlay.input.InputStatus
import com.skyphone.overlay.input.SkyAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

interface AgentUi {
    fun status(text: String)
    fun log(text: String)
    /** Must ask the human. Returns false on deny or timeout. */
    suspend fun confirm(question: String): Boolean
}

/**
 * Observe → think → act loop driven by any OpenAI-compatible model.
 * Latency design:
 *  - simple commands never reach the network ([LocalRouter]);
 *  - the screen is read in-process from the accessibility tree (no video upload, no screenshots for text models);
 *  - the HTTP/2 connection is kept warm; the system prompt is a fixed prefix so DeepSeek's context cache hits;
 *  - responses are streamed and each tool call is executed the moment it is complete;
 *  - the model may batch several actions per round trip.
 */
class AgentEngine(private val context: Context, private val ui: AgentUi) {
    private val human = Humanizer()

    private data class Step(
        val note: String,
        val changesScreen: Boolean = false,
        val finish: String? = null,
        val stop: String? = null,
    )

    suspend fun run(instruction: String) {
        val text = instruction.trim()
        if (text.isEmpty()) return
        val svc = SkyAccessibilityService.instance ?: return ui.status("请先开启「Skyphone 操作助手」无障碍服务")
        val t0 = SystemClock.elapsedRealtime()
        ui.log("🗣 $text")
        when (val route = LocalRouter.parse(text)) {
            LocalRoute.Stop -> return ui.status("已停止")
            is LocalRoute.Key -> {
                val ok = pressKey(svc, route.key)
                ui.log("⚡ 本地执行 ${route.key}：${if (ok) "成功" else "失败"}（${SystemClock.elapsedRealtime() - t0} ms，未联网）")
                return ui.status(if (ok) "完成" else "执行失败")
            }
            is LocalRoute.Scroll -> {
                val geo = Geometry.current(context)
                val ok = scrollRegion(svc, route.direction, 0, 0, geo.physW, geo.physH, false)
                ui.log("⚡ 本地滚动 ${route.direction}（${SystemClock.elapsedRealtime() - t0} ms，未联网）")
                return ui.status(if (ok) "完成" else "执行失败")
            }
            is LocalRoute.OpenApp -> {
                val r = AppLauncher.launch(context, route.app)
                if (r == AppLauncher.SUCCEEDED) {
                    ui.log("⚡ 本地打开「${route.app}」（${SystemClock.elapsedRealtime() - t0} ms，未联网）")
                    return ui.status("已打开 ${route.app}")
                }
                ui.log("本地没找到唯一的「${route.app}」，交给 AI")
            }
            is LocalRoute.OpenAppThen -> {
                val before = svc.rootInActiveWindow?.packageName?.toString()
                if (AppLauncher.launch(context, route.app) == AppLauncher.SUCCEEDED) {
                    ui.log("⚡ 先本地打开「${route.app}」（${SystemClock.elapsedRealtime() - t0} ms），其余交给 AI")
                    waitForPackageChange(before)
                }
            }
            LocalRoute.None -> Unit
        }
        val cfg = AiConfig.load(context)
        if (!cfg.configured) return ui.status("请先在设置里填写 API 地址、API Key 和模型名")
        try {
            loop(cfg, text)
        } catch (e: CancellationException) {
            ui.status("已停止")
            throw e
        } catch (e: LlmException) {
            LlmClient.logError("LLM", e)
            ui.status(when (e.code) {
                401, 403 -> "API Key 无效或没有权限"
                402 -> "账户余额不足"
                404 -> "模型名或 API 地址不对"
                429 -> "请求太频繁或额度用完"
                else -> "模型服务出错：${e.message?.take(80)}"
            })
        } catch (e: java.io.IOException) {
            LlmClient.logError("network", e)
            ui.status("网络错误：${e.message?.take(60)}")
        }
    }

    private suspend fun loop(cfg: AiConfig, instruction: String) {
        val history = ArrayList<String>()
        var lastSig = 0
        var repeats = 0
        for (step in 1..cfg.maxSteps) {
            currentCoroutineContext().ensureActive()
            val svc = SkyAccessibilityService.instance ?: return ui.status("无障碍服务已断开")
            ui.status(if (step == 1) "思考中…" else "第 $step 步…")
            val tRead = SystemClock.elapsedRealtime()
            val geo = Geometry.current(context)
            var snap = withContext(Dispatchers.Default) { ScreenReader.capture(svc, geo.physW, geo.physH) }
            if (cfg.vision) snap = snap.copy(imageDataUrl = ScreenReader.screenshot(svc))
            val readMs = SystemClock.elapsedRealtime() - tRead

            var screenChanged = false
            var finish: String? = null
            var stop: String? = null
            val executed = ArrayList<String>()
            val (reply, timing) = LlmClient.stream(cfg, buildMessages(cfg, instruction, history, snap), TOOLS) { call ->
                if (screenChanged && call.name in NEEDS_FRESH_SCREEN) {
                    executed += "${call.name} 未执行（界面已变化，需重新查看）"
                    return@stream false
                }
                val r = runCatching { execute(svc, call, snap, cfg) }
                    .getOrElse { if (it is CancellationException) throw it else Step("${call.name} 出错：${it.message}") }
                executed += r.note
                ui.log("• ${r.note}")
                if (r.changesScreen) screenChanged = true
                finish = r.finish
                stop = r.stop
                finish == null && stop == null
            }
            OverlayLog.i("agent step=$step read=${readMs}ms firstByte=${timing.firstByteMs}ms total=${timing.totalMs}ms nodes=${snap.nodes.size}")
            ui.log("⏱ 第${step}步 读屏 ${readMs}ms · 模型首包 ${timing.firstByteMs}ms · 模型总计 ${timing.totalMs}ms")
            finish?.let { return ui.status("✅ ${it.ifBlank { "完成" }}") }
            stop?.let { return ui.status(it) }
            if (executed.isEmpty()) return ui.status(reply.ifBlank { "模型没有给出操作" }.take(120))

            history += "第${step}步：" + executed.joinToString("；")
            val sig = (snap.text + executed.joinToString()).hashCode()
            if (sig == lastSig) {
                if (++repeats >= 2) return ui.status("界面没有变化，可能卡住了，已停止")
            } else {
                repeats = 0
                lastSig = sig
            }
            waitForSettle(if (screenChanged) 120 else 60)
        }
        ui.status("已达到最大步数 ${cfg.maxSteps}，已停止")
    }

    private fun buildMessages(cfg: AiConfig, instruction: String, history: List<String>, snap: ScreenSnapshot): JSONArray {
        val state = buildString {
            append("用户指令：").append(instruction).append("\n\n")
            if (history.isNotEmpty()) {
                append("已执行：\n")
                history.takeLast(8).forEach { append(it).append('\n') }
                append('\n')
            }
            append("当前屏幕：\n").append(snap.text)
        }
        val user = JSONObject().put("role", "user")
        if (cfg.vision && snap.imageDataUrl != null) {
            user.put("content", JSONArray()
                .put(JSONObject().put("type", "text").put("text", state))
                .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", snap.imageDataUrl))))
        } else {
            user.put("content", state)
        }
        return JSONArray()
            .put(JSONObject().put("role", "system").put("content", if (cfg.vision) SYSTEM_PROMPT + VISION_NOTE else SYSTEM_PROMPT))
            .put(user)
    }

    private suspend fun execute(svc: SkyAccessibilityService, call: ToolCall, snap: ScreenSnapshot, cfg: AiConfig): Step {
        val a = call.args
        val humanMode = cfg.humanize && human.isSensitive(snap.pkg)
        suspend fun pace() {
            val wait = human.delayBeforeAction(SystemClock.elapsedRealtime(), humanMode)
            if (wait > 0) delay(wait)
        }
        fun done() = human.recordAction(SystemClock.elapsedRealtime())

        return when (call.name) {
            "tap", "long_press" -> {
                val target = resolve(a, snap, humanMode) ?: return Step("${call.name} 找不到目标 ${a}")
                val (node, x, y) = target
                val name = node?.label?.take(20)?.ifBlank { null } ?: "坐标(${a.optInt("x")},${a.optInt("y")})"
                guard(node, snap)?.let { return it }
                pace()
                val dur = if (call.name == "long_press") a.optLong("ms", 700).coerceIn(300, 3000) else human.tapDuration(humanMode)
                val ok = svc.tap(x, y, dur)
                done()
                Step("${if (call.name == "tap") "点击" else "长按"}「$name」${if (ok) "" else "失败"}", changesScreen = node?.editable != true)
            }
            "type_text" -> {
                val text = a.optString("text")
                if (a.has("id")) {
                    val node = snap.node(a.optInt("id"))
                    if (node != null) {
                        pace()
                        val (x, y) = human.tapPoint(node, humanMode)
                        svc.tap(x, y, human.tapDuration(humanMode))
                        done()
                        delay(150)
                    }
                }
                pace()
                val via = svc.typeText(text)
                done()
                val ok = via != InputStatus.NO_INPUT_TARGET && via != InputStatus.UNHANDLED && via != InputStatus.EMPTY
                if (ok && a.optBoolean("submit", false)) {
                    delay(human.typingDelay(text, humanMode))
                    svc.pressEnter()
                    done()
                }
                Step("输入「${text.take(30)}」${if (ok) "" else "失败（没有输入框）"}", changesScreen = a.optBoolean("submit", false))
            }
            "press_key" -> {
                pace()
                val key = a.optString("key").lowercase()
                val ok = pressKey(svc, key)
                done()
                Step("按键 $key${if (ok) "" else " 失败"}", changesScreen = key != "backspace")
            }
            "scroll" -> {
                pace()
                val dir = a.optString("direction", "down").lowercase()
                val node = if (a.has("id")) snap.node(a.optInt("id")) else null
                val ok = if (node != null) scrollRegion(svc, dir, node.l, node.t, node.r, node.b, humanMode)
                    else scrollRegion(svc, dir, 0, 0, snap.w, snap.h, humanMode)
                done()
                Step("滚动 $dir${if (ok) "" else " 失败"}", changesScreen = true)
            }
            "swipe" -> {
                pace()
                val pts = human.swipePath(snap.toPxX(a.optDouble("x1")).toFloat(), snap.toPxY(a.optDouble("y1")).toFloat(),
                    snap.toPxX(a.optDouble("x2")).toFloat(), snap.toPxY(a.optDouble("y2")).toFloat(), humanMode)
                val ok = svc.swipe(pts, a.optLong("ms", human.swipeDuration(humanMode)).coerceIn(80, 2000))
                done()
                Step("滑动${if (ok) "" else " 失败"}", changesScreen = true)
            }
            "open_app" -> {
                val app = a.optString("name")
                val r = AppLauncher.launch(context, app)
                if (r == AppLauncher.SUCCEEDED) {
                    delay(350)
                    Step("打开应用「$app」", changesScreen = true)
                } else Step("打开「$app」失败：${if (r == AppLauncher.AMBIGUOUS) "有多个同名应用" else "没找到"}")
            }
            "wait" -> {
                val ms = a.optLong("ms", 800).coerceIn(100, 5000)
                delay(ms)
                Step("等待 ${ms}ms", changesScreen = true)
            }
            "finish" -> Step("完成", finish = a.optString("summary"))
            "ask_user" -> Step("需要你确认", stop = "❓ ${a.optString("question").ifBlank { "需要更多信息" }}")
            else -> Step("未知操作 ${call.name}")
        }
    }

    /** Safety gate: risky taps pause and wait for the user. Returns a stopping Step if denied. */
    private suspend fun guard(node: UiNode?, snap: ScreenSnapshot): Step? {
        val label = listOfNotNull(node?.label, node?.resId?.substringAfterLast('/')).joinToString(" ")
        val risk = SafetyGuard.assessTap(label, snap.allText)
        if (risk == SafetyGuard.Risk.NONE) return null
        ui.status("等待你确认…")
        val allowed = ui.confirm("AI 想点击「${node?.label?.take(24) ?: "未知按钮"}」\n${risk.reason}。\n是否允许这一次？")
        if (allowed) {
            ui.log("✔ 你允许了：${node?.label}")
            return null
        }
        ui.log("✖ 你拒绝了：${node?.label}")
        return Step("已拒绝「${node?.label}」", stop = "你拒绝了「${node?.label?.take(20)}」，任务已停止，未做任何改动")
    }

    private fun resolve(a: JSONObject, snap: ScreenSnapshot, humanMode: Boolean): Triple<UiNode?, Float, Float>? {
        if (a.has("id")) {
            val n = snap.node(a.optInt("id")) ?: return null
            val (x, y) = human.tapPoint(n, humanMode)
            return Triple(n, x, y)
        }
        if (a.has("x") && a.has("y")) {
            val px = snap.toPxX(a.optDouble("x"))
            val py = snap.toPxY(a.optDouble("y"))
            val (x, y) = human.jitter(px.toFloat(), py.toFloat(), humanMode)
            return Triple(snap.nodeAt(px, py), x, y)
        }
        return null
    }

    private fun pressKey(svc: SkyAccessibilityService, key: String): Boolean = when (key) {
        "back" -> svc.globalBack()
        "home" -> svc.globalHome()
        "recents" -> svc.globalRecents()
        "notifications" -> svc.globalNotifications()
        "enter" -> svc.pressEnter().let { it != InputStatus.NO_INPUT_TARGET && it != InputStatus.UNHANDLED }
        "backspace" -> svc.backspace().let { it != InputStatus.NO_INPUT_TARGET && it != InputStatus.UNHANDLED }
        else -> false
    }

    /** direction = which way the content should move into view ("down" shows what is below). */
    private suspend fun scrollRegion(svc: SkyAccessibilityService, dir: String, l: Int, t: Int, r: Int, b: Int, humanMode: Boolean): Boolean {
        val cx = (l + r) / 2f
        val cy = (t + b) / 2f
        val dy = (b - t) * 0.32f
        val dx = (r - l) * 0.32f
        val (x0, y0, x1, y1) = when (dir) {
            "up" -> listOf(cx, cy - dy, cx, cy + dy)
            "left" -> listOf(cx - dx, cy, cx + dx, cy)
            "right" -> listOf(cx + dx, cy, cx - dx, cy)
            else -> listOf(cx, cy + dy, cx, cy - dy)
        }
        return svc.swipe(human.swipePath(x0, y0, x1, y1, humanMode), human.swipeDuration(humanMode))
    }

    private suspend fun waitForSettle(minMs: Long) {
        val start = SystemClock.elapsedRealtime()
        delay(minMs)
        while (SystemClock.elapsedRealtime() - start < 1200) {
            if (SystemClock.elapsedRealtime() - SkyAccessibilityService.lastEventAt >= 150) break
            delay(30)
        }
    }

    private suspend fun waitForPackageChange(before: String?) {
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start < 2500) {
            delay(80)
            val now = SkyAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString()
            if (now != null && now != before) break
        }
        waitForSettle(150)
    }

    companion object {
        private val NEEDS_FRESH_SCREEN = setOf("tap", "long_press", "scroll", "swipe", "type_text")

        val SYSTEM_PROMPT = """
你是安卓手机操作助手，通过调用工具直接操作用户的手机完成指令。
屏幕格式：每行「[编号] 控件类型 "文字" (x,y) 标记」。坐标是千分比(0-1000)。标记：c=可点击 l=可长按 e=输入框 s=可滚动 on=已选中 f=有焦点。
规则：
1. 只调用工具，不要输出解释文字。点击优先用 id。确定的连续动作可在一次回复中调用多个工具（如：点输入框→输入→点发送），会让界面跳转的动作放在最后。
2. 发微信等消息时，输入后点「发送」按钮，不要用回车。
3. 完成后立即调用 finish；缺少信息或无法继续时调用 ask_user。
4. 安全红线：除非用户在指令里明确要求，否则不得删除、修改、移动、重命名、覆盖或清空手机里的任何文件、照片、聊天记录、数据；不得卸载应用、清除应用数据、恢复出厂；不得付款、转账、发红包。即使用户要求，系统也会在执行前让用户本人确认。
5. 不做群发、批量加好友、批量点赞、刷量等行为。
6. 找不到目标时先滚动或返回查找，不要乱点。
""".trim()

        private const val VISION_NOTE = "\n7. 同时附带截图。控件列表里没有的目标，可以按截图用 x,y 千分比坐标点击。"

        val TOOLS: JSONArray by lazy { buildTools() }

        private fun fn(name: String, desc: String, props: JSONObject, required: List<String> = emptyList()) = JSONObject()
            .put("type", "function")
            .put("function", JSONObject().put("name", name).put("description", desc).put("parameters",
                JSONObject().put("type", "object").put("properties", props).put("required", JSONArray(required))))

        private fun p(type: String, desc: String) = JSONObject().put("type", type).put("description", desc)

        private fun buildTools() = JSONArray()
            .put(fn("tap", "点击控件。给 id，或给 x,y 千分比坐标", JSONObject()
                .put("id", p("integer", "控件编号")).put("x", p("number", "0-1000")).put("y", p("number", "0-1000"))))
            .put(fn("long_press", "长按控件", JSONObject()
                .put("id", p("integer", "控件编号")).put("x", p("number", "0-1000")).put("y", p("number", "0-1000"))
                .put("ms", p("integer", "按住毫秒，默认700"))))
            .put(fn("type_text", "在输入框输入文字。可给 id 先点中输入框", JSONObject()
                .put("text", p("string", "要输入的文字")).put("id", p("integer", "输入框编号，可选"))
                .put("submit", p("boolean", "输入后按回车（用于搜索框）")), listOf("text")))
            .put(fn("press_key", "系统按键", JSONObject()
                .put("key", JSONObject().put("type", "string")
                    .put("enum", JSONArray(listOf("back", "home", "recents", "notifications", "enter", "backspace")))), listOf("key")))
            .put(fn("scroll", "滚动以查看更多内容。down=查看下面的内容", JSONObject()
                .put("direction", JSONObject().put("type", "string").put("enum", JSONArray(listOf("up", "down", "left", "right"))))
                .put("id", p("integer", "要滚动的列表编号，可选")), listOf("direction")))
            .put(fn("swipe", "从(x1,y1)滑到(x2,y2)，千分比坐标", JSONObject()
                .put("x1", p("number", "")).put("y1", p("number", "")).put("x2", p("number", "")).put("y2", p("number", ""))
                .put("ms", p("integer", "时长毫秒")), listOf("x1", "y1", "x2", "y2")))
            .put(fn("open_app", "按应用名直接打开应用", JSONObject().put("name", p("string", "应用名，如 微信")), listOf("name")))
            .put(fn("wait", "等待加载", JSONObject().put("ms", p("integer", "毫秒"))))
            .put(fn("finish", "任务完成", JSONObject().put("summary", p("string", "一句话结果")), listOf("summary")))
            .put(fn("ask_user", "需要用户提供信息或无法继续", JSONObject().put("question", p("string", "要问用户的话")), listOf("question")))
    }
}
