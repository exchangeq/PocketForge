package com.pocketforge.ai.net

import com.pocketforge.ai.core.StreamCipher
import com.pocketforge.ai.data.AppConfig
import com.pocketforge.ai.data.ChatMessage
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

sealed class AiEvent {
    data class Delta(val text: String) : AiEvent()
    data class ToolDelta(
        val index: Int,
        val id: String? = null,
        val name: String? = null,
        val args: String? = null,
    ) : AiEvent()

    data class Failed(val message: String) : AiEvent()
    data object Done : AiEvent()
}

/**
 * OpenAI 兼容客户端（/v1/chat/completions），支持 SSE 流式与 function calling。
 * 若配置了流密钥且上游返回加密帧（PF1.…），会先解密再解析，实现“数据流解密 → 转化操作”。
 */
class AiClient {

    @Volatile
    private var active: HttpURLConnection? = null

    /** 用户点“停止”时立刻掐断正在阻塞的读取 */
    fun cancel() {
        runCatching { active?.disconnect() }
        active = null
    }

    fun chat(
        config: AppConfig,
        messages: List<ChatMessage>,
        tools: JSONArray?,
        onEvent: (AiEvent) -> Unit,
    ) {
        val bodyBytes = JSONObject().apply {
            put("model", config.model)
            put("messages", JSONArray().also { arr -> messages.forEach { arr.put(it.toApiJson()) } })
            put("temperature", config.temperature)
            put("stream", config.stream)
            put("max_tokens", config.maxTokens)
            wireEffort(config.reasoningEffort)?.let { put("reasoning_effort", it) }
            if (tools != null && tools.length() > 0) {
                put("tools", tools)
                put("tool_choice", "auto")
            }
        }.toString().toByteArray(Charsets.UTF_8)

        // 弱网重试：连接阶段失败（还没收到任何字节）自动重试一次，已经出字就不重试，避免重复输出
        var emitted = false
        val wrapped: (AiEvent) -> Unit = { ev ->
            if (ev !is AiEvent.Done) emitted = true
            onEvent(ev)
        }

        var lastError = ""
        for (attempt in 1..2) {
            if (attempt > 1) Thread.sleep(500)
            var connection: HttpURLConnection? = null
            try {
                val conn = URL(config.endpoint()).openConnection() as HttpURLConnection
                connection = conn
                active = conn
                conn.requestMethod = "POST"
                conn.connectTimeout = 15_000
                // 锁屏 / 弱网时分片间隔会拉长，给到 300s，避免长回答被误判断流
                conn.readTimeout = 300_000
                conn.doOutput = true
                conn.useCaches = false
                conn.setFixedLengthStreamingMode(bodyBytes.size)
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setRequestProperty("Accept", if (config.stream) "text/event-stream" else "application/json")
                conn.setRequestProperty("Authorization", "Bearer ${config.apiKey.trim()}")
                conn.setRequestProperty("User-Agent", "PocketForge/1.12 (Android)")
                conn.setRequestProperty("X-PocketForge-Client", "android")
                conn.outputStream.use { out -> out.write(bodyBytes) }

                val code = conn.responseCode
                if (code !in 200..299) {
                    val errorText = runCatching {
                        conn.errorStream?.bufferedReader()?.use { it.readText() }
                    }.getOrNull().orEmpty()
                    val hint = when (code) {
                        401, 403 -> "（Key 无效或无权限：核对 API Key、额度与模型访问权限）"
                        404 -> "（地址或模型不存在：核对 Base URL 是否到 /v1、模型名是否正确）"
                        429 -> "（限流：等 1–2 分钟再发，或换模型 / 调低 max_tokens）"
                        500, 502, 503 -> "（上游服务异常：稍后重试）"
                        else -> ""
                    }
                    onEvent(AiEvent.Failed("HTTP $code $hint：${errorText.take(600).ifEmpty { "无响应体" }}"))
                    return
                }

                if (!config.stream) {
                    val text = conn.inputStream.bufferedReader().use { it.readText() }
                    parseComplete(text, wrapped)
                    return
                }

                conn.inputStream.bufferedReader().use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        val trimmed = line.trim()
                        if (!trimmed.startsWith("data:")) continue
                        val raw = trimmed.removePrefix("data:").trim()
                        if (raw.isEmpty() || raw == "[DONE]") continue
                        val payload = if (config.streamCipherKey.isNotEmpty() && StreamCipher.isFrame(raw)) {
                            runCatching { StreamCipher.openFrame(raw, config.streamCipherKey) }
                                .getOrElse {
                                    onEvent(AiEvent.Failed("流解密失败：${it.message}"))
                                    return
                                }
                        } else {
                            raw
                        }
                        parseChunk(payload, wrapped)
                    }
                }
                onEvent(AiEvent.Done)
                return
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                if (emitted || attempt == 2) {
                    onEvent(AiEvent.Failed(lastError))
                    return
                }
            } finally {
                if (active === connection) active = null
                runCatching { connection?.disconnect() }
            }
        }
        onEvent(AiEvent.Failed(lastError.ifBlank { "网络中断" }))
    }

    /** 连通性自检：发一条极短请求，确认 Key / 模型 / 网关可用 */
    fun ping(config: AppConfig): String {
        var connection: HttpURLConnection? = null
        return try {
            val body = JSONObject()
                .put("model", config.model)
                .put(
                    "messages",
                    JSONArray().put(JSONObject().put("role", "user").put("content", "ping"))
                )
                .put("max_tokens", 8)
                .put("stream", false)
            val conn = URL(config.endpoint()).openConnection() as HttpURLConnection
            connection = conn
            conn.requestMethod = "POST"
            conn.connectTimeout = 20_000
            conn.readTimeout = 60_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Authorization", "Bearer ${config.apiKey.trim()}")
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code in 200..299) {
                "连接成功：HTTP $code，模型 ${config.model}"
            } else {
                val err = runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }
                    .getOrNull().orEmpty()
                "连接失败：HTTP $code ${err.take(300)}"
            }
        } catch (t: Throwable) {
            "连接失败：${t.message ?: t.javaClass.simpleName}"
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    /**
     * 推理强度归一化：只把严格网关普遍接受的枚举下发；
     * `off` / `medium` / 空值不下发该参数，交由上游用默认值，避免严格网关按枚举直接 400。
     * `max` / `minimal` 映射到安全取值。
     */
    private fun wireEffort(raw: String): String? = when (raw.trim().lowercase()) {
        "low", "minimal", "minimum" -> "low"
        "high", "max", "maximum" -> "high"
        else -> null
    }

    private fun parseComplete(text: String, onEvent: (AiEvent) -> Unit) {
        val obj = runCatching { JSONObject(text) }.getOrElse {
            onEvent(AiEvent.Failed("响应不是合法 JSON：${text.take(200)}"))
            return
        }
        val choice = obj.optJSONArray("choices")?.optJSONObject(0)
        if (choice == null) {
            onEvent(AiEvent.Failed("响应缺少 choices：${text.take(200)}"))
            return
        }
        val message = choice.optJSONObject("message")
        if (message != null) {
            val content = message.optString("content", "")
            if (content.isNotEmpty()) onEvent(AiEvent.Delta(content))
            val calls = message.optJSONArray("tool_calls")
            if (calls != null) {
                for (i in 0 until calls.length()) {
                    val tc = calls.optJSONObject(i) ?: continue
                    val fn = tc.optJSONObject("function")
                    onEvent(
                        AiEvent.ToolDelta(
                            index = tc.optInt("index", i),
                            id = tc.optString("id", "").ifEmpty { null },
                            name = fn?.optString("name", "")?.ifEmpty { null },
                            args = fn?.optString("arguments", "")?.ifEmpty { null },
                        )
                    )
                }
            }
        }
        onEvent(AiEvent.Done)
    }

    private fun parseChunk(payload: String, onEvent: (AiEvent) -> Unit) {
        val obj = runCatching { JSONObject(payload) }.getOrNull() ?: return
        val choice = obj.optJSONArray("choices")?.optJSONObject(0) ?: return
        val delta = choice.optJSONObject("delta") ?: return
        val content = delta.optString("content", "")
        if (content.isNotEmpty()) onEvent(AiEvent.Delta(content))
        val calls = delta.optJSONArray("tool_calls") ?: return
        for (i in 0 until calls.length()) {
            val tc = calls.optJSONObject(i) ?: continue
            val fn = tc.optJSONObject("function")
            onEvent(
                AiEvent.ToolDelta(
                    index = tc.optInt("index", i),
                    id = tc.optString("id", "").ifEmpty { null },
                    name = fn?.optString("name", "")?.ifEmpty { null },
                    args = fn?.optString("arguments", "")?.ifEmpty { null },
                )
            )
        }
    }
}
