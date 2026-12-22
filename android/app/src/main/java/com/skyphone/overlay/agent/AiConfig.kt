package com.skyphone.overlay.agent

import android.content.Context

/** A ready-made OpenAI-compatible provider entry. Any other provider can be typed in manually. */
data class Preset(val name: String, val baseUrl: String, val model: String, val vision: Boolean)

/**
 * User-selected AI provider. Every provider is reached through the OpenAI-compatible
 * `/chat/completions` endpoint, so DeepSeek, Qwen, Kimi, GLM, OpenAI, Gemini, local servers, etc.
 * all work by changing [baseUrl], [apiKey] and [model].
 */
data class AiConfig(
    val baseUrl: String = DEFAULT.baseUrl,
    val apiKey: String = "",
    val model: String = DEFAULT.model,
    /** Also send a screenshot each step. Only enable with a vision-capable model. DeepSeek is text-only. */
    val vision: Boolean = false,
    /** "system" = Android SpeechRecognizer (on-device when available), "cloud" = OpenAI-compatible transcription. */
    val asrMode: String = ASR_SYSTEM,
    val asrBaseUrl: String = "",
    val asrKey: String = "",
    val asrModel: String = "",
    /** Human-like pacing inside risk-sensitive apps (WeChat, QQ, Alipay, banks). */
    val humanize: Boolean = true,
    /** Use root to re-enable the accessibility service if the ROM kills it. Opt-in. */
    val rootAutoRestore: Boolean = false,
    val maxSteps: Int = 20,
) {
    val configured: Boolean get() = baseUrl.isNotBlank() && apiKey.isNotBlank() && model.isNotBlank()
    val cloudAsrConfigured: Boolean get() = asrBaseUrl.isNotBlank() && asrKey.isNotBlank() && asrModel.isNotBlank()

    companion object {
        const val PREFS = "skyphone_ai"
        const val ASR_SYSTEM = "system"
        const val ASR_CLOUD = "cloud"

        val DEFAULT = Preset("DeepSeek", "https://api.deepseek.com", "deepseek-chat", false)

        val PRESETS = listOf(
            DEFAULT,
            Preset("通义千问 VL（可看图）", "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-vl-max-latest", true),
            Preset("Kimi", "https://api.moonshot.cn/v1", "moonshot-v1-8k", false),
            Preset("智谱 GLM", "https://open.bigmodel.cn/api/paas/v4", "glm-4-flash", false),
            Preset("OpenAI（可看图）", "https://api.openai.com/v1", "gpt-4o-mini", true),
            Preset("Gemini（可看图）", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.0-flash", true),
        )

        fun load(context: Context): AiConfig {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return AiConfig(
                baseUrl = p.getString("base_url", DEFAULT.baseUrl).orEmpty(),
                apiKey = p.getString("api_key", "").orEmpty(),
                model = p.getString("model", DEFAULT.model).orEmpty(),
                vision = p.getBoolean("vision", false),
                asrMode = p.getString("asr_mode", ASR_SYSTEM).orEmpty(),
                asrBaseUrl = p.getString("asr_base_url", "").orEmpty(),
                asrKey = p.getString("asr_key", "").orEmpty(),
                asrModel = p.getString("asr_model", "").orEmpty(),
                humanize = p.getBoolean("humanize", true),
                rootAutoRestore = p.getBoolean("root_auto_restore", false),
                maxSteps = p.getInt("max_steps", 20).coerceIn(3, 60),
            )
        }

        fun save(context: Context, c: AiConfig) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("base_url", c.baseUrl.trim().trimEnd('/'))
                .putString("api_key", c.apiKey.trim())
                .putString("model", c.model.trim())
                .putBoolean("vision", c.vision)
                .putString("asr_mode", c.asrMode)
                .putString("asr_base_url", c.asrBaseUrl.trim().trimEnd('/'))
                .putString("asr_key", c.asrKey.trim())
                .putString("asr_model", c.asrModel.trim())
                .putBoolean("humanize", c.humanize)
                .putBoolean("root_auto_restore", c.rootAutoRestore)
                .putInt("max_steps", c.maxSteps)
                .apply()
        }
    }
}
