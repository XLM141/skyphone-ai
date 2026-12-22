package com.skyphone.overlay.agent

import com.skyphone.overlay.OverlayLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class LlmException(val code: Int, message: String) : Exception(message)

data class ToolCall(val id: String, val name: String, val arguments: String) {
    val args: JSONObject
        get() = runCatching { JSONObject(arguments.ifBlank { "{}" }) }.getOrDefault(JSONObject())
}

data class LlmTimings(val firstByteMs: Long, val totalMs: Long)

/**
 * Assembles streamed `tool_calls` deltas. A call is emitted as soon as the next call starts, so the
 * engine can execute call #1 while the model is still generating call #2.
 */
class ToolCallAccumulator {
    private class Part(var key: Int, var id: String = "", var name: String = "", val args: StringBuilder = StringBuilder())

    private var current: Part? = null
    val text = StringBuilder()
    var finishReason: String = ""
        private set

    fun feed(chunk: JSONObject): List<ToolCall> {
        chunk.optJSONObject("error")?.let { throw LlmException(-1, it.optString("message", "provider error")) }
        val choices = chunk.optJSONArray("choices") ?: return emptyList()
        if (choices.length() == 0) return emptyList()
        val choice = choices.getJSONObject(0)
        if (!choice.isNull("finish_reason")) finishReason = choice.optString("finish_reason")
        val delta = choice.optJSONObject("delta") ?: choice.optJSONObject("message") ?: return emptyList()
        if (delta.has("content") && !delta.isNull("content")) text.append(delta.optString("content"))
        val calls = delta.optJSONArray("tool_calls") ?: return emptyList()
        val done = ArrayList<ToolCall>(1)
        for (i in 0 until calls.length()) {
            val tc = calls.optJSONObject(i) ?: continue
            val key = if (tc.has("index")) tc.optInt("index") else (current?.key ?: -1) + 1
            val id = if (tc.isNull("id")) "" else tc.optString("id")
            val fn = tc.optJSONObject("function")
            val name = if (fn == null || fn.isNull("name")) "" else fn.optString("name")
            var part = current
            // New call when the index changes, or the same index gets a different id (some providers reuse index 0).
            val startsNew = part == null || key != part.key ||
                (id.isNotEmpty() && part.id.isNotEmpty() && id != part.id && part.name.isNotEmpty())
            if (startsNew) {
                part?.let { p -> toCall(p)?.let(done::add) }
                part = Part(key)
                current = part
            }
            if (id.isNotEmpty()) part!!.id = id
            if (name.isNotEmpty()) part!!.name += name
            if (fn != null && fn.has("arguments") && !fn.isNull("arguments")) part!!.args.append(fn.optString("arguments"))
        }
        return done
    }

    fun finish(): List<ToolCall> {
        val p = current ?: return emptyList()
        current = null
        return listOfNotNull(toCall(p))
    }

    private fun toCall(p: Part): ToolCall? =
        if (p.name.isBlank()) null else ToolCall(p.id.ifEmpty { "call_${p.key}" }, p.name.trim(), p.args.toString())
}

/** OpenAI-compatible client with a shared, kept-alive connection so each request skips DNS/TCP/TLS. */
object LlmClient {
    private val JSON = "application/json; charset=utf-8".toMediaType()

    val http: OkHttpClient = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
        .connectionPool(ConnectionPool(4, 10, TimeUnit.MINUTES))
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    @Volatile private var lastWarm = 0L

    fun endpoint(baseUrl: String, path: String): String = baseUrl.trim().trimEnd('/') + path

    /** Open the TLS connection ahead of time (called when the user starts talking). */
    fun warmUp(cfg: AiConfig) {
        if (!cfg.configured) return
        val now = System.currentTimeMillis()
        if (now - lastWarm < 30_000) return
        lastWarm = now
        val req = runCatching {
            Request.Builder().url(endpoint(cfg.baseUrl, "/models"))
                .header("Authorization", "Bearer ${cfg.apiKey}").get().build()
        }.getOrNull() ?: return
        http.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = Unit
            override fun onResponse(call: Call, response: Response) = response.close()
        })
    }

    /**
     * Streams a chat completion. [onToolCall] fires for each fully-received tool call, in order,
     * while later calls are still streaming. Returns the assistant text (if any) and timings.
     */
    suspend fun stream(
        cfg: AiConfig,
        messages: JSONArray,
        tools: JSONArray,
        onToolCall: suspend (ToolCall) -> Boolean,
    ): Pair<String, LlmTimings> = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("model", cfg.model)
            .put("stream", true)
            .put("temperature", 0)
            .put("max_tokens", 600)
            .put("messages", messages)
            .put("tools", tools)
            .put("tool_choice", "auto")
        val req = Request.Builder()
            .url(endpoint(cfg.baseUrl, "/chat/completions"))
            .header("Authorization", "Bearer ${cfg.apiKey}")
            .header("Accept", "text/event-stream")
            .post(body.toString().toRequestBody(JSON))
            .build()
        val call = http.newCall(req)
        coroutineContext[Job]?.invokeOnCompletion { call.cancel() }
        val t0 = System.nanoTime()
        var firstByte = -1L
        val acc = ToolCallAccumulator()
        call.execute().use { resp ->
            if (!resp.isSuccessful) {
                val snippet = resp.body?.string().orEmpty().take(300)
                throw LlmException(resp.code, "HTTP ${resp.code}: $snippet")
            }
            val source = resp.body!!.source()
            var keepGoing = true
            while (keepGoing) {
                val line = source.readUtf8Line() ?: break
                if (firstByte < 0) firstByte = (System.nanoTime() - t0) / 1_000_000
                if (!line.startsWith("data:")) continue
                val data = line.substring(5).trim()
                if (data == "[DONE]") break
                val obj = runCatching { JSONObject(data) }.getOrNull() ?: continue
                for (c in acc.feed(obj)) {
                    if (!onToolCall(c)) { keepGoing = false; break }
                }
            }
            if (keepGoing) for (c in acc.finish()) if (!onToolCall(c)) break
        }
        val total = (System.nanoTime() - t0) / 1_000_000
        acc.text.toString().trim() to LlmTimings(firstByte, total)
    }

    /** OpenAI-compatible `/audio/transcriptions` (Whisper, SenseVoice via SiliconFlow, Groq, etc.). */
    suspend fun transcribe(cfg: AiConfig, wav: ByteArray): String = withContext(Dispatchers.IO) {
        val form = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model", cfg.asrModel)
            .addFormDataPart("file", "speech.wav", wav.toRequestBody("audio/wav".toMediaType()))
            .build()
        val req = Request.Builder()
            .url(endpoint(cfg.asrBaseUrl, "/audio/transcriptions"))
            .header("Authorization", "Bearer ${cfg.asrKey}")
            .post(form).build()
        val call = http.newCall(req)
        coroutineContext[Job]?.invokeOnCompletion { call.cancel() }
        call.execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw LlmException(resp.code, "ASR HTTP ${resp.code}: ${text.take(200)}")
            runCatching { JSONObject(text).optString("text") }.getOrDefault(text).trim()
        }
    }

    internal fun logError(prefix: String, t: Throwable) {
        OverlayLog.e("$prefix: ${t.message?.take(200)}", t)
    }
}
