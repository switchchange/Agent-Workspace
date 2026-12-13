package com.bubu.agentworkspace.ai.adapter

import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * OpenAI-compatible chat-completions adapter (supports OpenAI, DeepSeek, and
 * Custom OpenAI-compatible endpoints such as Muse / vLLM / OpenRouter).
 *
 * One instance per agent: its own OkHttpClient, proxy, model, and API key.
 * Captures the assistant reply text (`choices[0].message.content`) for chat
 * and queue execution, while reporting counts-only usage to [UsageRecorder].
 */
class OpenAiAdapter(
    override val agentId: String,
    private val apiKey: String,
    private val usageRecorder: UsageRecorder,
    private val model: String = DEFAULT_MODEL,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val systemPrompt: String? = null,
    private val client: OkHttpClient = ProxyClientBuilder.build(),
) : AgentAdapter {

    companion object {
        const val DEFAULT_MODEL = "gpt-4o-mini"
        const val DEEPSEEK_DEFAULT_MODEL = "deepseek-chat"
        const val DEFAULT_BASE_URL = "https://api.openai.com/v1"
        const val DEEPSEEK_BASE_URL = "https://api.deepseek.com/v1"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }

    private val cleanBaseUrl: String = baseUrl.trim().trimEnd('/').ifEmpty { DEFAULT_BASE_URL }
    private val cleanApiKey: String = apiKey.trim()
    private val effectiveModel: String = model.trim().ifEmpty { DEFAULT_MODEL }

    override suspend fun sendMessage(text: String): AdapterResult {
        val started = System.currentTimeMillis()
        if (cleanApiKey.isEmpty()) {
            return AdapterResult(ok = false, error = "missing_key")
        }
        return try {
            val messages = JSONArray()
            systemPrompt?.trim()?.takeIf { it.isNotEmpty() }?.let { sys ->
                messages.put(JSONObject().put("role", "system").put("content", sys))
            }
            messages.put(JSONObject().put("role", "user").put("content", text))
            val bodyJson = JSONObject()
                .put("model", effectiveModel)
                .put("messages", messages)
                .put("max_tokens", 4096)
            if (cleanBaseUrl.contains("openrouter", ignoreCase = true)) {
                bodyJson.put("reasoning", JSONObject().put("exclude", true))
            }
            val body = bodyJson.toString()
            val request = Request.Builder()
                .url("$cleanBaseUrl/chat/completions")
                .addHeader("Authorization", "Bearer $cleanApiKey")
                .addHeader("Content-Type", "application/json")
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val (code, responseBody) = withContext(Dispatchers.IO) {
                client.newCall(request).execute().use { response ->
                    response.code to (response.body?.string().orEmpty())
                }
            }
            val elapsed = System.currentTimeMillis() - started
            if (code !in 200..299) {
                usageRecorder.record(agentId, AgentUsageDelta(apiCalls = 1, errors = 1, responseMillis = elapsed))
                return AdapterResult(ok = false, responseMillis = elapsed, error = ProxyClientBuilder.describeHttpError(code, responseBody))
            }
            val json = JSONObject(responseBody)
            // v1.7.3: reasoning models (NVIDIA/OpenRouter free) can burn
            // the whole token budget thinking, leaving JSON content null.
            // org.json optString turns that into the literal text "null",
            // which used to be posted and counted as success. Treat
            // null/blank/"null" as empty, fall back to reasoning fields,
            // and fail honestly with empty_reply when still empty so
            // retry/fallback and the partial banner count it as failed.
            val message = json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
            fun cleanField(name: String): String =
                message?.optString(name, "")?.trim()
                    ?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
                    .orEmpty()
            // v1.7.4: reasoning fields are NEVER the reply. Falling back
            // to them posted the model's internal monologue as a clean
            // success (OpenRouter leak, 13 Des simulation).
            val reply = cleanField("content")
            val hasReasoningOnly = reply.isEmpty() &&
                (cleanField("reasoning_content").isNotEmpty() ||
                    cleanField("reasoning").isNotEmpty())
            val usage = json.optJSONObject("usage")
            val tokensIn = usage?.optLong("prompt_tokens", 0) ?: 0
            val tokensOut = usage?.optLong("completion_tokens", 0) ?: 0
            // The reply text is returned to the caller (chat / queue) — it is
            // never logged and never passed to the usage recorder.
            val replyText = reply.takeIf { it.isNotBlank() }
            if (replyText == null) {
                usageRecorder.record(agentId, AgentUsageDelta(apiCalls = 1, errors = 1, responseMillis = elapsed))
                return AdapterResult(
                    ok = false, responseMillis = elapsed,
                    error = if (hasReasoningOnly) {
                        "reasoning_leak: provider hanya mengirim penalaran internal, content kosong"
                    } else {
                        "empty_reply: provider membalas kosong (token habis untuk reasoning?)"
                    },
                )
            }
            usageRecorder.record(
                agentId,
                AgentUsageDelta(
                    messagesSent = 1,
                    messagesReceived = 1,
                    tokensIn = tokensIn,
                    tokensOut = tokensOut,
                    apiCalls = 1,
                    responseMillis = elapsed,
                ),
            )
            AdapterResult(
                ok = true,
                replyText = reply,
                text = replyText,
                tokensIn = tokensIn,
                tokensOut = tokensOut,
                responseMillis = elapsed,
            )
        } catch (_: SocketTimeoutException) {
            val elapsed = System.currentTimeMillis() - started
            usageRecorder.record(agentId, AgentUsageDelta(apiCalls = 1, errors = 1, responseMillis = elapsed))
            AdapterResult(ok = false, responseMillis = elapsed, error = "timeout")
        } catch (_: IOException) {
            val elapsed = System.currentTimeMillis() - started
            usageRecorder.record(agentId, AgentUsageDelta(apiCalls = 1, errors = 1, responseMillis = elapsed))
            AdapterResult(ok = false, responseMillis = elapsed, error = "network")
        } catch (_: Exception) {
            val elapsed = System.currentTimeMillis() - started
            usageRecorder.record(agentId, AgentUsageDelta(apiCalls = 1, errors = 1, responseMillis = elapsed))
            AdapterResult(ok = false, responseMillis = elapsed, error = "adapter_error")
        }
    }

    override suspend fun ping(): Boolean {
        if (cleanApiKey.isEmpty()) return false
        return try {
            val request = Request.Builder()
                .url("$cleanBaseUrl/models")
                .addHeader("Authorization", "Bearer $cleanApiKey")
                .get()
                .build()
            withContext(Dispatchers.IO) {
                client.newCall(request).execute().use { response -> response.code in 200..299 }
            }
        } catch (_: Exception) {
            false
        }
    }
}
