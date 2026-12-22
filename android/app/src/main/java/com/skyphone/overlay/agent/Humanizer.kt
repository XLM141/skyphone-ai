package com.skyphone.overlay.agent

import kotlin.random.Random

/**
 * Human-like input for risk-sensitive apps. Apps like WeChat flag accounts mainly for machine-like
 * patterns: identical pixel-perfect taps, zero-ms gaps, bursts of actions and bulk messaging. Here taps
 * land at a random point inside the element, last a random time, and are spaced like a person would.
 * Outside sensitive apps everything runs at full speed.
 */
class Humanizer(private val random: Random = Random.Default) {
    companion object {
        val SENSITIVE_PACKAGES = setOf(
            "com.tencent.mm", "com.tencent.mobileqq", "com.tencent.tim", "com.tencent.wework",
            "com.eg.android.AlipayGphone", "com.taobao.taobao", "com.ss.android.ugc.aweme",
            "com.xingin.xhs", "com.sina.weibo", "com.jingdong.app.mall", "com.sankuai.meituan",
            "com.unionpay", "com.chinamworld.main", "com.icbc", "cmb.pb", "com.chinamworld.bocmbci",
        )
        private const val MAX_ACTIONS_PER_MINUTE = 40
    }

    private val recent = ArrayDeque<Long>()
    private var lastActionAt = 0L

    fun isSensitive(pkg: String?): Boolean = pkg != null && (pkg in SENSITIVE_PACKAGES || pkg.startsWith("com.tencent.mm"))

    /** Point to tap inside the element: fast mode = center, human mode = gaussian around the center within the inner 60%. */
    fun tapPoint(n: UiNode, human: Boolean): Pair<Float, Float> {
        if (!human) return n.cx.toFloat() to n.cy.toFloat()
        val hw = (n.r - n.l) * 0.3
        val hh = (n.b - n.t) * 0.3
        val dx = (random.nextGaussian() * hw / 2).coerceIn(-hw, hw)
        val dy = (random.nextGaussian() * hh / 2).coerceIn(-hh, hh)
        return (n.cx + dx).toFloat() to (n.cy + dy).toFloat()
    }

    fun jitter(x: Float, y: Float, human: Boolean): Pair<Float, Float> =
        if (!human) x to y else (x + random.nextInt(-6, 7)) to (y + random.nextInt(-6, 7))

    fun tapDuration(human: Boolean): Long = if (human) random.nextLong(55, 125) else 40L

    fun swipeDuration(human: Boolean): Long = if (human) random.nextLong(260, 460) else 180L

    /** How long to wait before the next action so the rhythm looks human. 0 in fast mode. */
    fun delayBeforeAction(nowMs: Long, human: Boolean): Long {
        if (!human) return 0
        while (recent.isNotEmpty() && nowMs - recent.first() > 60_000) recent.removeFirst()
        val gap = random.nextLong(280, 720)
        var wait = (lastActionAt + gap - nowMs).coerceAtLeast(0)
        if (recent.size >= MAX_ACTIONS_PER_MINUTE) wait = maxOf(wait, 60_000 - (nowMs - recent.first()))
        return wait
    }

    /** Typing time a person would need, applied before pressing send. */
    fun typingDelay(text: String, human: Boolean): Long =
        if (!human) 0 else (text.length * random.nextLong(60, 140)).coerceIn(200, 2500)

    fun recordAction(nowMs: Long) {
        lastActionAt = nowMs
        recent.addLast(nowMs)
    }

    /** Slightly curved swipe path, like a thumb. */
    fun swipePath(x0: Float, y0: Float, x1: Float, y1: Float, human: Boolean, steps: Int = 12): List<Pair<Float, Float>> {
        val bow = if (human) random.nextDouble(-0.06, 0.06).toFloat() else 0f
        val nx = -(y1 - y0)
        val ny = x1 - x0
        return (0 until steps).map { i ->
            val t = i.toFloat() / (steps - 1)
            val curve = 4f * t * (1 - t) * bow
            (x0 + (x1 - x0) * t + nx * curve) to (y0 + (y1 - y0) * t + ny * curve)
        }
    }
}

private fun Random.nextGaussian(): Double {
    // Box–Muller
    var u = 0.0
    while (u == 0.0) u = nextDouble()
    val v = nextDouble()
    return kotlin.math.sqrt(-2.0 * kotlin.math.ln(u)) * kotlin.math.cos(2.0 * Math.PI * v)
}
