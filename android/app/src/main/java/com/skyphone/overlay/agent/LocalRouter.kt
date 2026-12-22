package com.skyphone.overlay.agent

/**
 * Instant path for simple commands: no network, no model — executes in a few milliseconds.
 * Anything not recognised here goes to the AI.
 */
sealed interface LocalRoute {
    data class Key(val key: String) : LocalRoute
    data class OpenApp(val app: String) : LocalRoute
    /** Open the app locally right away, then let the AI finish the rest of the instruction. */
    data class OpenAppThen(val app: String, val instruction: String) : LocalRoute
    data class Scroll(val direction: String) : LocalRoute
    data object Stop : LocalRoute
    data object None : LocalRoute
}

object LocalRouter {
    private val FILLER = Regex("^(请|麻烦|帮我|给我|你|帮忙|快|马上|立刻)+")
    private val TRAIL = Regex("(一下|吧|呀|啊|呢|哦|了)+$")
    private val PUNCT = Regex("[\\s，。！？,.!?、~～]+")
    private val OPEN = Regex("^(打开|启动|开启|进入|去|切换到|切到)(.+)$")
    private val CONNECTOR = Regex("(然后|并且|接着|之后|再|给|搜索)")

    fun parse(raw: String): LocalRoute {
        val s0 = PUNCT.replace(raw.trim(), "")
        if (s0.isEmpty()) return LocalRoute.None
        val s = TRAIL.replace(FILLER.replace(s0, ""), "")
        when (s) {
            "停", "停止", "停下", "别动", "暂停", "取消", "stop" -> return LocalRoute.Stop
            "返回", "后退", "上一步", "返回上一页", "退出", "back" -> return LocalRoute.Key("back")
            "回到桌面", "回桌面", "桌面", "主页", "回主页", "主屏幕", "回到主页", "home" -> return LocalRoute.Key("home")
            "通知", "通知栏", "下拉通知", "下拉通知栏", "打开通知栏", "看通知" -> return LocalRoute.Key("notifications")
            "最近任务", "多任务", "后台", "最近应用", "任务列表" -> return LocalRoute.Key("recents")
            "往下翻", "向下翻", "下一页", "往下滑", "向下滚动", "下滑" -> return LocalRoute.Scroll("down")
            "往上翻", "向上翻", "上一页", "往上滑", "向上滚动", "上滑" -> return LocalRoute.Scroll("up")
        }
        val m = OPEN.find(s) ?: return LocalRoute.None
        val rest = m.groupValues[2]
        val split = CONNECTOR.find(rest)
        if (split == null) {
            return if (rest.length in 1..12) LocalRoute.OpenApp(rest) else LocalRoute.None
        }
        val app = rest.substring(0, split.range.first)
        return if (app.length in 1..12) LocalRoute.OpenAppThen(app, raw.trim()) else LocalRoute.None
    }
}
