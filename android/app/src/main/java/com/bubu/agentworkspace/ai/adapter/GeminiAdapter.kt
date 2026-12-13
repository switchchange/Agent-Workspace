package com.bubu.agentworkspace.ai.adapter

import android.util.Log
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Google Gemini generateContent adapter (`generativelanguage.googleapis.com`).
 * Passes the API key strictly in the `x-goog-api-key` header (never in query
 * URLs) so URLs cannot leak secrets.
 */
class GeminiAdapter(
    override val agentId: String,
    private val apiKey: String,
    private val usageRecorder: UsageRecorder,
    private val model: String = DEFAULT_MODEL,
    private val systemPrompt: String? = null,
    private val client: OkHttpClient = ProxyClientBuilder.build(),
) : AgentAdapter {

    companion object {
        const val DEFAULT_MODEL = "gemini-3.8-flash"
        // v1.7.1 free-tier rate pacer: at least ~4s between Gemini
        // request starts across ALL agents (shared), so @all does not
        // burst the free tier into 429s.
        private val pacerMutex = Mutex()
        @Volatile private var lastRequestStartMillis = 0L
        private const val MIN_INTERVAL_MILLIS = 4_000L
        private const val MAX_RETRY_AFTER_WAIT_MILLIS = 25_000L

        private suspend fun pace() {
            pacerMutex.withLock {
                val now = System.currentTimeMillis()
                val wait = lastRequestStartMillis + MIN_INTERVAL_MILLIS - now
                if (wait > 0) delay(wait)
                lastRequestStartMillis = System.currentTimeMillis()
            }
        }

        /** Retry-After header (seconds) or Gemini body retryDelay ("30s"). Null if absent. */
        fun parseRetryAfterMillis(header: String?, body: String): Long? {
            header?.trim()?.toLongOrNull()?.let { return it * 1000L }
            val m = Regex("\"retryDelay\"\\s*:\\s*\"([0-9]+(?:\\.[0-9]+)?)s\"").find(body)
            return m?.groupValues?.get(1)?.toDoubleOrNull()?.let { (it * 1000).toLong() }
        }
        private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }

    private val cleanApiKey: String = apiKey.trim()

    @Volatile private var lastPingError: String? = null

    /** Parse provider error JSON into "HTTP 403 PERMISSION_DENIED: message" (no key). */
    private fun describeHttpError(code: Int, body: String): String {
        val detail = try {
            val err = JSONObject(body).optJSONObject("error")
            val status = err?.optString("status", "").orEmpty()
            val message = err?.optString("message", "").orEmpty()
            listOf(status, message).filter { it.isNotBlank() }.joinToString(": ")
        } catch (_: Exception) { "" }
        return if (detail.isBlank()) "HTTP $code" else "HTTP $code $detail"
    }
    private val effectiveModel: String = model.trim().removePrefix("models/").ifEmpty { DEFAULT_MODEL }

    override suspend fun sendMessage(text: String): AdapterResult {
        val started = System.currentTimeMillis()
        if (cleanApiKey.isEmpty()) return AdapterResult(ok = false, error = "missing_key")
        return try {
            val userParts = JSONArray().put(JSONObject().put("text", text))
            val contents = JSONArray().put(
                JSONObject().put("role", "user").put("parts", userParts),
            )
            val payload = JSONObject().put("contents", contents)
            systemPrompt?.trim()?.takeIf { it.isNotEmpty() }?.let { sys ->
                payload.put(
                    "systemInstruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sys))),
                )
            }

            var code = 0
            var responseBody = ""
            var retryAfterMillis: Long? = null
            // v1.7.1: on 429 read Retry-After first; wait+retry once when
            // the wait is sane, otherwise surface it and let the caller
            // fall back (Smart Switch) instead of hammering the quota.
            for (attempt in 0..1) {
                pace()
                val request = Request.Builder()
                    .url("$BASE_URL/models/$effectiveModel:generateContent")
                    .addHeader("x-goog-api-key", cleanApiKey)
                    .addHeader("Content-Type", "application/json")
                    .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                val triple = withContext(Dispatchers.IO) {
                    client.newCall(request).execute().use { response ->
                        Triple(response.code, response.body?.string().orEmpty(), response.header("Retry-After"))
                    }
                }
                code = triple.first; responseBody = triple.second
                retryAfterMillis = if (code == 429) parseRetryAfterMillis(triple.third, responseBody) else null
                val wait = retryAfterMillis
                if (code == 429 && attempt == 0 && wait != null && wait in 1..MAX_RETRY_AFTER_WAIT_MILLIS) {
                    delay(wait)
                    continue
                }
                break
            }
            val elapsed = System.currentTimeMillis() - started
            if (code !in 200..299) {
                usageRecorder.record(agentId, AgentUsageDelta(apiCalls = 1, errors = 1, responseMillis = elapsed))
                val suffix = retryAfterMillis?.let { " (Retry-After ${it / 1000} dtk)" }.orEmpty()
                return AdapterResult(ok = false, responseMillis = elapsed, error = describeHttpError(code, responseBody) + suffix)
            }
            val json = JSONObject(responseBody)
            val parts = json.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
            val replyBuilder = StringBuilder()
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val partText = parts.optJSONObject(i)?.optString("text", "").orEmpty()
                    if (partText.isNotEmpty()) {
                        if (replyBuilder.isNotEmpty()) replyBuilder.append('\n')
                        replyBuilder.append(partText)
                    }
                }
            }
            val usage = json.optJSONObject("usageMetadata")
            val tokensIn = usage?.optLong("promptTokenCount", 0) ?: 0
            val tokensOut = usage?.optLong("candidatesTokenCount", 0) ?: 0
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
        if (cleanApiKey.isEmpty()) { lastPingError = "API key kosong"; return false }
        return try {
            val request = Request.Builder()
                .url("$BASE_URL/models?pageSize=1")
                .addHeader("x-goog-api-key", cleanApiKey)
                .get()
                .build()
            val (code, body) = withContext(Dispatchers.IO) {
                client.newCall(request).execute().use { response ->
                    response.code to (response.body?.string().orEmpty())
                }
            }
            if (code in 200..299) {
                lastPingError = null
                true
            } else {
                lastPingError = describeHttpError(code, body)
                Log.w("AgentWorkspace", "Gemini ping gagal agent=$agentId model=$effectiveModel: $lastPingError")
                false
            }
        } catch (e: Exception) {
            lastPingError = "Jaringan: ${e.javaClass.simpleName} ${e.message.orEmpty()}".trim()
            Log.w("AgentWorkspace", "Gemini ping gagal agent=$agentId: $lastPingError")
            false
        }
    }

    override suspend fun pingErrorDetail(): String? = lastPingError
}
