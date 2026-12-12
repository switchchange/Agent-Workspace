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
 * Anthropic Messages API adapter (`POST https://api.anthropic.com/v1/messages`).
 * Isolated OkHttpClient per agent; never logs or persists API keys or message bodies.
 */
class AnthropicAdapter(
    override val agentId: String,
    private val apiKey: String,
    private val usageRecorder: UsageRecorder,
    private val model: String = DEFAULT_MODEL,
    private val systemPrompt: String? = null,
    private val client: OkHttpClient = ProxyClientBuilder.build(),
) : AgentAdapter {

    companion object {
        const val DEFAULT_MODEL = "claude-3-5-haiku-latest"
        private const val BASE_URL = "https://api.anthropic.com/v1"
        private const val ANTHROPIC_VERSION = "2023-06-01"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }

    private val cleanApiKey: String = apiKey.trim()
    private val effectiveModel: String = model.trim().ifEmpty { DEFAULT_MODEL }

    override suspend fun sendMessage(text: String): AdapterResult {
        val started = System.currentTimeMillis()
        if (cleanApiKey.isEmpty()) return AdapterResult(ok = false, error = "missing_key")
        return try {
            val payload = JSONObject()
                .put("model", effectiveModel)
                .put("max_tokens", 1024)
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", text)))
            systemPrompt?.trim()?.takeIf { it.isNotEmpty() }?.let { payload.put("system", it) }

            val request = Request.Builder()
                .url("$BASE_URL/messages")
                .addHeader("x-api-key", cleanApiKey)
                .addHeader("anthropic-version", ANTHROPIC_VERSION)
                .addHeader("Content-Type", "application/json")
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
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
            val contentArr = json.optJSONArray("content")
            val replyBuilder = StringBuilder()
            if (contentArr != null) {
                for (i in 0 until contentArr.length()) {
                    val block = contentArr.optJSONObject(i) ?: continue
                    if (block.optString("type") == "text") {
                        if (replyBuilder.isNotEmpty()) replyBuilder.append('\n')
                        replyBuilder.append(block.optString("text", ""))
                    }
                }
            }
            val usage = json.optJSONObject("usage")
            val tokensIn = usage?.optLong("input_tokens", 0) ?: 0
            val tokensOut = usage?.optLong("output_tokens", 0) ?: 0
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
                replyText = replyBuilder.toString().trim().ifEmpty { "(Empty response)" },
                text = replyBuilder.toString().trim().ifEmpty { "(Empty response)" },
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
                .url("$BASE_URL/models")
                .addHeader("x-api-key", cleanApiKey)
                .addHeader("anthropic-version", ANTHROPIC_VERSION)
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
