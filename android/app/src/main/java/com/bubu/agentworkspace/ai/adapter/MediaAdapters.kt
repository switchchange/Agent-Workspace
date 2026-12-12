package com.bubu.agentworkspace.ai.adapter

import android.util.Base64
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Phase 4 Media AI Expansion (`submit prompt -> poll for result -> return media URL`).
 *
 * Implements isolated per-agent [AgentAdapter] classes for all 7 Media AI providers:
 * - [SunoMediaAdapter] (AI Music / Song)
 * - [ElevenLabsMediaAdapter] (AI Voice / Audio)
 * - [LeonardoMediaAdapter] (AI Image)
 * - [RunwayMediaAdapter] (AI Video — Gen-3 Alpha)
 * - [KlingMediaAdapter] (AI Video — Kling, with native `accessKey:secretKey` HS256 JWT support)
 * - [LumaMediaAdapter] (AI Video — Dream Machine)
 * - [HeyGenMediaAdapter] (AI Avatar Video)
 */
abstract class TaskPollingMediaAdapter(
    override val agentId: String,
    protected val apiKey: String,
    private val usageRecorder: UsageRecorder,
    baseUrl: String,
    defaultBaseUrl: String,
    protected val client: OkHttpClient,
    private val providerLabel: String,
    private val mediaEmoji: String,
    private val pollIntervalMillis: Long = 3_500L,
    private val maxPollAttempts: Int = 40,
) : AgentAdapter {

    companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }

    protected val cleanApiKey: String = apiKey.trim()
    protected val cleanBaseUrl: String = baseUrl.trim().trimEnd('/').ifEmpty { defaultBaseUrl }

    protected sealed interface SubmitOutcome {
        data class AsyncTask(val taskId: String) : SubmitOutcome
        data class ImmediateSuccess(val mediaUrls: List<String>, val note: String? = null) : SubmitOutcome
        data class Failed(val error: String) : SubmitOutcome
    }

    protected sealed interface PollOutcome {
        data object Pending : PollOutcome
        data class Completed(val mediaUrls: List<String>, val note: String? = null) : PollOutcome
        data class Failed(val error: String) : PollOutcome
    }

    protected abstract suspend fun submitTask(prompt: String): SubmitOutcome
    protected abstract suspend fun pollTask(taskId: String): PollOutcome

    override suspend fun sendMessage(text: String): AdapterResult {
        val started = System.currentTimeMillis()
        if (cleanApiKey.isEmpty()) {
            return AdapterResult(ok = false, error = "missing_key")
        }
        val cleanPrompt = text.trim()
        if (cleanPrompt.isEmpty()) {
            return AdapterResult(ok = false, error = "empty_prompt")
        }

        var apiCalls = 0L
        return try {
            apiCalls++
            when (val submit = withContext(Dispatchers.IO) { submitTask(cleanPrompt) }) {
                is SubmitOutcome.Failed -> {
                    val elapsed = System.currentTimeMillis() - started
                    usageRecorder.record(agentId, AgentUsageDelta(apiCalls = apiCalls, errors = 1, responseMillis = elapsed))
                    AdapterResult(ok = false, responseMillis = elapsed, error = submit.error)
                }
                is SubmitOutcome.ImmediateSuccess -> {
                    val elapsed = System.currentTimeMillis() - started
                    val formatted = formatMediaReply(taskId = null, urls = submit.mediaUrls, note = submit.note)
                    usageRecorder.record(
                        agentId,
                        AgentUsageDelta(
                            messagesSent = 1,
                            messagesReceived = 1,
                            tokensIn = (cleanPrompt.length / 4L).coerceAtLeast(1L),
                            tokensOut = submit.mediaUrls.size.toLong().coerceAtLeast(1L),
                            apiCalls = apiCalls,
                            responseMillis = elapsed,
                        ),
                    )
                    AdapterResult(ok = true, replyText = formatted, text = formatted, responseMillis = elapsed)
                }
                is SubmitOutcome.AsyncTask -> {
                    val taskId = submit.taskId.trim()
                    if (taskId.isEmpty()) {
                        val elapsed = System.currentTimeMillis() - started
                        usageRecorder.record(agentId, AgentUsageDelta(apiCalls = apiCalls, errors = 1, responseMillis = elapsed))
                        return AdapterResult(ok = false, responseMillis = elapsed, error = "missing_task_id")
                    }
                    for (attempt in 1..maxPollAttempts) {
                        delay(pollIntervalMillis)
                        apiCalls++
                        when (val poll = withContext(Dispatchers.IO) { pollTask(taskId) }) {
                            is PollOutcome.Pending -> continue
                            is PollOutcome.Failed -> {
                                val elapsed = System.currentTimeMillis() - started
                                usageRecorder.record(agentId, AgentUsageDelta(apiCalls = apiCalls, errors = 1, responseMillis = elapsed))
                                return AdapterResult(ok = false, responseMillis = elapsed, error = poll.error)
                            }
                            is PollOutcome.Completed -> {
                                val elapsed = System.currentTimeMillis() - started
                                val formatted = formatMediaReply(taskId = taskId, urls = poll.mediaUrls, note = poll.note)
                                usageRecorder.record(
                                    agentId,
                                    AgentUsageDelta(
                                        messagesSent = 1,
                                        messagesReceived = 1,
                                        tokensIn = (cleanPrompt.length / 4L).coerceAtLeast(1L),
                                        tokensOut = poll.mediaUrls.size.toLong().coerceAtLeast(1L),
                                        apiCalls = apiCalls,
                                        responseMillis = elapsed,
                                    ),
                                )
                                return AdapterResult(
                                    ok = true,
                                    replyText = formatted,
                                    text = formatted,
                                    responseMillis = elapsed,
                                )
                            }
                        }
                    }
                    val elapsed = System.currentTimeMillis() - started
                    usageRecorder.record(agentId, AgentUsageDelta(apiCalls = apiCalls, errors = 1, responseMillis = elapsed))
                    AdapterResult(ok = false, responseMillis = elapsed, error = "media_poll_timeout")
                }
            }
        } catch (_: SocketTimeoutException) {
            val elapsed = System.currentTimeMillis() - started
            usageRecorder.record(agentId, AgentUsageDelta(apiCalls = apiCalls.coerceAtLeast(1), errors = 1, responseMillis = elapsed))
            AdapterResult(ok = false, responseMillis = elapsed, error = "timeout")
        } catch (_: IOException) {
            val elapsed = System.currentTimeMillis() - started
            usageRecorder.record(agentId, AgentUsageDelta(apiCalls = apiCalls.coerceAtLeast(1), errors = 1, responseMillis = elapsed))
            AdapterResult(ok = false, responseMillis = elapsed, error = "network")
        } catch (_: Exception) {
            val elapsed = System.currentTimeMillis() - started
            usageRecorder.record(agentId, AgentUsageDelta(apiCalls = apiCalls.coerceAtLeast(1), errors = 1, responseMillis = elapsed))
            AdapterResult(ok = false, responseMillis = elapsed, error = "adapter_error")
        }
    }

    private fun formatMediaReply(taskId: String?, urls: List<String>, note: String?): String = buildString {
        append("$mediaEmoji [$providerLabel]")
        if (!taskId.isNullOrBlank()) append(" (task: $taskId)")
        if (!note.isNullOrBlank()) append(" — $note")
        append('\n')
        if (urls.isEmpty()) {
            append("(Completed without media URL)")
        } else {
            urls.forEachIndexed { index, url ->
                if (index > 0) append('\n')
                append(url)
            }
        }
    }

    protected fun executeJson(request: Request): Pair<Int, JSONObject> {
        client.newCall(request).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            val parsed = runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
            return resp.code to parsed
        }
    }
}

/** 1. Suno AI Music Adapter (`submit /generate -> poll /generate/record-info -> audioUrl`). */
class SunoMediaAdapter(
    agentId: String,
    apiKey: String,
    usageRecorder: UsageRecorder,
    model: String = DEFAULT_MODEL,
    baseUrl: String = DEFAULT_BASE_URL,
    client: OkHttpClient = ProxyClientBuilder.build(readTimeoutSeconds = 180L),
) : TaskPollingMediaAdapter(
    agentId = agentId,
    apiKey = apiKey,
    usageRecorder = usageRecorder,
    baseUrl = baseUrl,
    defaultBaseUrl = DEFAULT_BASE_URL,
    client = client,
    providerLabel = "Suno Music AI",
    mediaEmoji = "\uD83C\uDFB5",
) {
    companion object {
        const val DEFAULT_MODEL = "V4"
        const val DEFAULT_BASE_URL = "https://api.sunoapi.org/api/v1"
    }

    private val effectiveModel = model.trim().ifEmpty { DEFAULT_MODEL }

    override suspend fun submitTask(prompt: String): SubmitOutcome {
        val body = JSONObject()
            .put("prompt", prompt.take(2900))
            .put("customMode", false)
            .put("instrumental", false)
            .put("model", effectiveModel)
            .toString()
        val req = Request.Builder()
            .url("$cleanBaseUrl/generate")
            .addHeader("Authorization", "Bearer $cleanApiKey")
            .addHeader("Content-Type", "application/json")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val (code, json) = executeJson(req)
        if (code !in 200..299) return SubmitOutcome.Failed(ProxyClientBuilder.describeHttpError(code, json.toString()))
        val taskId = json.optJSONObject("data")?.optString("taskId").orEmpty()
            .ifBlank { json.optString("task_id") }
            .ifBlank { json.optString("id") }
            .ifBlank { json.optJSONArray("clips")?.optJSONObject(0)?.optString("id").orEmpty() }
        return if (taskId.isNotBlank()) SubmitOutcome.AsyncTask(taskId) else SubmitOutcome.Failed("missing_task_id")
    }

    override suspend fun pollTask(taskId: String): PollOutcome {
        val encoded = URLEncoder.encode(taskId, "UTF-8")
        val req = Request.Builder()
            .url("$cleanBaseUrl/generate/record-info?taskId=$encoded")
            .addHeader("Authorization", "Bearer $cleanApiKey")
            .get()
            .build()
        val (code, json) = executeJson(req)
        if (code !in 200..299) return PollOutcome.Failed(ProxyClientBuilder.describeHttpError(code, json.toString()))
        val data = json.optJSONObject("data") ?: json
        val status = data.optString("status", "").uppercase()
        if (status in setOf("FAILED", "ERROR", "CREATE_TASK_FAILED", "GENERATE_AUDIO_FAILED", "SENSITIVE_WORD_ERROR")) {
            return PollOutcome.Failed("media_task_failed")
        }
        val urls = mutableListOf<String>()
        val sunoData = data.optJSONObject("response")?.optJSONArray("sunoData")
            ?: data.optJSONArray("clips")
            ?: data.optJSONArray("data")
        if (sunoData != null) {
            for (i in 0 until sunoData.length()) {
                val item = sunoData.optJSONObject(i) ?: continue
                val u = item.optString("audioUrl").ifBlank { item.optString("audio_url") }
                    .ifBlank { item.optString("streamAudioUrl") }
                if (u.isNotBlank()) urls += u
            }
        }
        val directUrl = data.optString("audioUrl").ifBlank { data.optString("audio_url") }
        if (directUrl.isNotBlank() && directUrl !in urls) urls += directUrl

        return when {
            status in setOf("SUCCESS", "COMPLETE", "COMPLETED", "FIRST_SUCCESS") && urls.isNotEmpty() ->
                PollOutcome.Completed(urls)
            urls.isNotEmpty() && status.isEmpty() -> PollOutcome.Completed(urls)
            else -> PollOutcome.Pending
        }
    }

    override suspend fun ping(): Boolean = withContext(Dispatchers.IO) {
        if (cleanApiKey.isEmpty()) return@withContext false
        runCatching {
            val req = Request.Builder()
                .url("$cleanBaseUrl/generate/credit")
                .addHeader("Authorization", "Bearer $cleanApiKey")
                .get()
                .build()
            client.newCall(req).execute().use { it.code in 200..299 }
        }.getOrDefault(false)
    }
}

/** 2. ElevenLabs Voice / Audio AI Adapter (supports async task polling + direct MP3 TTS generation). */
class ElevenLabsMediaAdapter(
    agentId: String,
    apiKey: String,
    usageRecorder: UsageRecorder,
    model: String = DEFAULT_MODEL,
    baseUrl: String = DEFAULT_BASE_URL,
    private val mediaOutputDir: File? = null,
    client: OkHttpClient = ProxyClientBuilder.build(readTimeoutSeconds = 180L),
) : TaskPollingMediaAdapter(
    agentId = agentId,
    apiKey = apiKey,
    usageRecorder = usageRecorder,
    baseUrl = baseUrl,
    defaultBaseUrl = DEFAULT_BASE_URL,
    client = client,
    providerLabel = "ElevenLabs Voice AI",
    mediaEmoji = "\uD83C\uDF99\uFE0F",
) {
    companion object {
        const val DEFAULT_MODEL = "eleven_multilingual_v2"
        const val DEFAULT_VOICE_ID = "21m00Tcm4TlvDq8ikWAM"
        const val DEFAULT_BASE_URL = "https://api.elevenlabs.io/v1"
    }

    private val voiceAndModel: Pair<String, String> = run {
        val raw = model.trim()
        when {
            raw.isEmpty() -> DEFAULT_VOICE_ID to DEFAULT_MODEL
            ':' in raw -> {
                val parts = raw.split(':', limit = 2)
                parts[0].ifBlank { DEFAULT_VOICE_ID } to parts[1].ifBlank { DEFAULT_MODEL }
            }
            raw.startsWith("eleven_") -> DEFAULT_VOICE_ID to raw
            else -> raw to DEFAULT_MODEL
        }
    }

    override suspend fun submitTask(prompt: String): SubmitOutcome {
        val (voiceId, modelId) = voiceAndModel
        val payload = JSONObject()
            .put("text", prompt.take(4500))
            .put("model_id", modelId)
            .toString()
        val req = Request.Builder()
            .url("$cleanBaseUrl/text-to-speech/$voiceId")
            .addHeader("xi-api-key", cleanApiKey)
            .addHeader("Content-Type", "application/json")
            .addHeader("Accept", "audio/mpeg, application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code !in 200..299) {
                return SubmitOutcome.Failed(ProxyClientBuilder.classifyHttpError(resp.code))
            }
            val contentType = resp.header("Content-Type").orEmpty().lowercase()
            if (contentType.contains("application/json")) {
                val json = runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrElse { JSONObject() }
                val immediateUrl = json.optString("audio_url").ifBlank { json.optString("url") }
                if (immediateUrl.isNotBlank()) {
                    return SubmitOutcome.ImmediateSuccess(listOf(immediateUrl))
                }
                val taskId = json.optString("task_id").ifBlank { json.optString("history_item_id") }.ifBlank { json.optString("id") }
                return if (taskId.isNotBlank()) SubmitOutcome.AsyncTask(taskId) else SubmitOutcome.Failed("missing_task_id")
            }
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            if (bytes.isEmpty()) return SubmitOutcome.Failed("empty_media")
            val dir = (mediaOutputDir ?: File(System.getProperty("java.io.tmpdir", "/tmp"), "aw_media")).apply { mkdirs() }
            val outFile = File(dir, "elevenlabs_${UUID.randomUUID()}.mp3")
            outFile.writeBytes(bytes)
            return SubmitOutcome.ImmediateSuccess(
                mediaUrls = listOf("file://${outFile.absolutePath}"),
                note = "${bytes.size / 1024} KB MP3",
            )
        }
    }

    override suspend fun pollTask(taskId: String): PollOutcome {
        val encoded = URLEncoder.encode(taskId, "UTF-8")
        val req = Request.Builder()
            .url("$cleanBaseUrl/history/$encoded")
            .addHeader("xi-api-key", cleanApiKey)
            .get()
            .build()
        val (code, json) = executeJson(req)
        if (code !in 200..299) return PollOutcome.Failed(ProxyClientBuilder.describeHttpError(code, json.toString()))
        val state = json.optString("state", json.optString("status", "")).lowercase()
        if (state in setOf("failed", "error")) return PollOutcome.Failed("media_task_failed")
        val audioUrl = json.optString("audio_url").ifBlank { "$cleanBaseUrl/history/$encoded/audio" }
        return if (state in setOf("created", "completed", "done", "ready", "")) {
            PollOutcome.Completed(listOf(audioUrl))
        } else {
            PollOutcome.Pending
        }
    }

    override suspend fun ping(): Boolean = withContext(Dispatchers.IO) {
        if (cleanApiKey.isEmpty()) return@withContext false
        runCatching {
            val req = Request.Builder()
                .url("$cleanBaseUrl/models")
                .addHeader("xi-api-key", cleanApiKey)
                .get()
                .build()
            client.newCall(req).execute().use { it.code in 200..299 }
        }.getOrDefault(false)
    }
}

/** 3. Leonardo AI Image Generation Adapter (`POST /generations -> poll GET /generations/{id}`). */
class LeonardoMediaAdapter(
    agentId: String,
    apiKey: String,
    usageRecorder: UsageRecorder,
    model: String = DEFAULT_MODEL,
    baseUrl: String = DEFAULT_BASE_URL,
    client: OkHttpClient = ProxyClientBuilder.build(readTimeoutSeconds = 180L),
) : TaskPollingMediaAdapter(
    agentId = agentId,
    apiKey = apiKey,
    usageRecorder = usageRecorder,
    baseUrl = baseUrl,
    defaultBaseUrl = DEFAULT_BASE_URL,
    client = client,
    providerLabel = "Leonardo Image AI",
    mediaEmoji = "\uD83C\uDFA8",
) {
    companion object {
        // Leonardo Phoenix official modelId
        const val DEFAULT_MODEL = "6b645e3a-d64f-4341-a6d8-7a3690fbf042"
        const val DEFAULT_BASE_URL = "https://cloud.leonardo.ai/api/rest/v1"
    }

    private val effectiveModel = model.trim().ifEmpty { DEFAULT_MODEL }

    override suspend fun submitTask(prompt: String): SubmitOutcome {
        val payload = JSONObject()
            .put("prompt", prompt.take(1500))
            .put("modelId", effectiveModel)
            .put("width", 1024)
            .put("height", 1024)
            .put("num_images", 1)
            .toString()
        val req = Request.Builder()
            .url("$cleanBaseUrl/generations")
            .addHeader("Authorization", "Bearer $cleanApiKey")
            .addHeader("Content-Type", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val (code, json) = executeJson(req)
        if (code !in 200..299) return SubmitOutcome.Failed(ProxyClientBuilder.describeHttpError(code, json.toString()))
        val genId = json.optJSONObject("sdGenerationJob")?.optString("generationId").orEmpty()
            .ifBlank { json.optString("generationId") }
            .ifBlank { json.optString("id") }
        return if (genId.isNotBlank()) SubmitOutcome.AsyncTask(genId) else SubmitOutcome.Failed("missing_task_id")
    }

    override suspend fun pollTask(taskId: String): PollOutcome {
        val req = Request.Builder()
            .url("$cleanBaseUrl/generations/$taskId")
            .addHeader("Authorization", "Bearer $cleanApiKey")
            .get()
            .build()
        val (code, json) = executeJson(req)
        if (code !in 200..299) return PollOutcome.Failed(ProxyClientBuilder.describeHttpError(code, json.toString()))
        val gen = json.optJSONObject("generations_by_pk") ?: json
        val status = gen.optString("status", "").uppercase()
        if (status == "FAILED") return PollOutcome.Failed("media_task_failed")
        if (status == "COMPLETE" || status == "COMPLETED") {
            val arr = gen.optJSONArray("generated_images") ?: JSONArray()
            val urls = buildList {
                for (i in 0 until arr.length()) {
                    val u = arr.optJSONObject(i)?.optString("url").orEmpty()
                    if (u.isNotBlank()) add(u)
                }
            }
            return if (urls.isNotEmpty()) PollOutcome.Completed(urls) else PollOutcome.Failed("empty_media")
        }
        return PollOutcome.Pending
    }

    override suspend fun ping(): Boolean = withContext(Dispatchers.IO) {
        if (cleanApiKey.isEmpty()) return@withContext false
        runCatching {
            val req = Request.Builder()
                .url("$cleanBaseUrl/me")
                .addHeader("Authorization", "Bearer $cleanApiKey")
                .get()
                .build()
            client.newCall(req).execute().use { it.code in 200..299 }
        }.getOrDefault(false)
    }
}

/** 4. Runway Video Generation Adapter (`POST /text_to_video -> poll GET /tasks/{id}`). */
class RunwayMediaAdapter(
    agentId: String,
    apiKey: String,
    usageRecorder: UsageRecorder,
    model: String = DEFAULT_MODEL,
    baseUrl: String = DEFAULT_BASE_URL,
    client: OkHttpClient = ProxyClientBuilder.build(readTimeoutSeconds = 180L),
) : TaskPollingMediaAdapter(
    agentId = agentId,
    apiKey = apiKey,
    usageRecorder = usageRecorder,
    baseUrl = baseUrl,
    defaultBaseUrl = DEFAULT_BASE_URL,
    client = client,
    providerLabel = "Runway Video AI",
    mediaEmoji = "\uD83C\uDFAC",
    pollIntervalMillis = 4_500L,
    maxPollAttempts = 45,
) {
    companion object {
        const val DEFAULT_MODEL = "gen3a_turbo"
        const val DEFAULT_BASE_URL = "https://api.dev.runwayml.com/v1"
        private const val RUNWAY_VERSION = "2024-11-06"
    }

    private val effectiveModel = model.trim().ifEmpty { DEFAULT_MODEL }

    override suspend fun submitTask(prompt: String): SubmitOutcome {
        val payload = JSONObject()
            .put("model", effectiveModel)
            .put("promptText", prompt.take(1000))
            .toString()
        val req = Request.Builder()
            .url("$cleanBaseUrl/text_to_video")
            .addHeader("Authorization", "Bearer $cleanApiKey")
            .addHeader("X-Runway-Version", RUNWAY_VERSION)
            .addHeader("Content-Type", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val (code, json) = executeJson(req)
        if (code !in 200..299) return SubmitOutcome.Failed(ProxyClientBuilder.describeHttpError(code, json.toString()))
        val id = json.optString("id").ifBlank { json.optString("task_id") }
        return if (id.isNotBlank()) SubmitOutcome.AsyncTask(id) else SubmitOutcome.Failed("missing_task_id")
    }

    override suspend fun pollTask(taskId: String): PollOutcome {
        val req = Request.Builder()
            .url("$cleanBaseUrl/tasks/$taskId")
            .addHeader("Authorization", "Bearer $cleanApiKey")
            .addHeader("X-Runway-Version", RUNWAY_VERSION)
            .get()
            .build()
        val (code, json) = executeJson(req)
        if (code !in 200..299) return PollOutcome.Failed(ProxyClientBuilder.describeHttpError(code, json.toString()))
        return when (json.optString("status", "").uppercase()) {
            "SUCCEEDED", "COMPLETED" -> {
                val outArr = json.optJSONArray("output")
                val urls = buildList {
                    if (outArr != null) {
                        for (i in 0 until outArr.length()) {
                            val u = outArr.optString(i)
                            if (u.isNotBlank()) add(u)
                        }
                    }
                    val single = json.optString("url")
                    if (single.isNotBlank() && single !in this) add(single)
                }
                if (urls.isNotEmpty()) PollOutcome.Completed(urls) else PollOutcome.Failed("empty_media")
            }
            "FAILED", "CANCELLED", "CANCELED" -> PollOutcome.Failed("media_task_failed")
            else -> PollOutcome.Pending
        }
    }

    override suspend fun ping(): Boolean = withContext(Dispatchers.IO) {
        if (cleanApiKey.isEmpty()) return@withContext false
        runCatching {
            val req = Request.Builder()
                .url("$cleanBaseUrl/organization")
                .addHeader("Authorization", "Bearer $cleanApiKey")
                .addHeader("X-Runway-Version", RUNWAY_VERSION)
                .get()
                .build()
            client.newCall(req).execute().use { it.code in 200..299 }
        }.getOrDefault(false)
    }
}

/**
 * 5. Kling Video AI Adapter (`POST /videos/text2video -> poll GET /videos/text2video/{id}`).
 * Supports either a direct Bearer token OR `accessKey:secretKey` (auto-signs an HS256 JWT).
 */
class KlingMediaAdapter(
    agentId: String,
    apiKey: String,
    usageRecorder: UsageRecorder,
    model: String = DEFAULT_MODEL,
    baseUrl: String = DEFAULT_BASE_URL,
    client: OkHttpClient = ProxyClientBuilder.build(readTimeoutSeconds = 180L),
) : TaskPollingMediaAdapter(
    agentId = agentId,
    apiKey = apiKey,
    usageRecorder = usageRecorder,
    baseUrl = baseUrl,
    defaultBaseUrl = DEFAULT_BASE_URL,
    client = client,
    providerLabel = "Kling Video AI",
    mediaEmoji = "\uD83C\uDFA5",
    pollIntervalMillis = 4_500L,
    maxPollAttempts = 45,
) {
    companion object {
        const val DEFAULT_MODEL = "kling-v1-6"
        const val DEFAULT_BASE_URL = "https://api.klingai.com/v1"

        fun buildBearerToken(rawKey: String, nowEpochSeconds: Long = System.currentTimeMillis() / 1000L): String {
            val cleaned = rawKey.trim()
            val colon = cleaned.indexOf(':')
            if (colon <= 0 || colon == cleaned.lastIndex) return cleaned
            val ak = cleaned.substring(0, colon).trim()
            val sk = cleaned.substring(colon + 1).trim()
            val flags = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
            val header = Base64.encodeToString(
                JSONObject().put("alg", "HS256").put("typ", "JWT").toString().toByteArray(Charsets.UTF_8),
                flags,
            )
            val payload = Base64.encodeToString(
                JSONObject()
                    .put("iss", ak)
                    .put("exp", nowEpochSeconds + 1800L)
                    .put("nbf", nowEpochSeconds - 5L)
                    .toString()
                    .toByteArray(Charsets.UTF_8),
                flags,
            )
            val signingInput = "$header.$payload"
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(sk.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            val sig = Base64.encodeToString(mac.doFinal(signingInput.toByteArray(Charsets.UTF_8)), flags)
            return "$signingInput.$sig"
        }
    }

    private val effectiveModel = model.trim().ifEmpty { DEFAULT_MODEL }

    override suspend fun submitTask(prompt: String): SubmitOutcome {
        val token = buildBearerToken(cleanApiKey)
        val payload = JSONObject()
            .put("model_name", effectiveModel)
            .put("prompt", prompt.take(2500))
            .toString()
        val req = Request.Builder()
            .url("$cleanBaseUrl/videos/text2video")
            .addHeader("Authorization", "Bearer $token")
            .addHeader("Content-Type", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val (code, json) = executeJson(req)
        if (code !in 200..299) return SubmitOutcome.Failed(ProxyClientBuilder.describeHttpError(code, json.toString()))
        val taskId = json.optJSONObject("data")?.optString("task_id").orEmpty()
            .ifBlank { json.optString("task_id") }
            .ifBlank { json.optString("id") }
        return if (taskId.isNotBlank()) SubmitOutcome.AsyncTask(taskId) else SubmitOutcome.Failed("missing_task_id")
    }

    override suspend fun pollTask(taskId: String): PollOutcome {
        val token = buildBearerToken(cleanApiKey)
        val req = Request.Builder()
            .url("$cleanBaseUrl/videos/text2video/$taskId")
            .addHeader("Authorization", "Bearer $token")
            .get()
            .build()
        val (code, json) = executeJson(req)
        if (code !in 200..299) return PollOutcome.Failed(ProxyClientBuilder.describeHttpError(code, json.toString()))
        val data = json.optJSONObject("data") ?: json
        return when (data.optString("task_status", "").lowercase()) {
            "succeed", "succeeded", "completed" -> {
                val vids = data.optJSONObject("task_result")?.optJSONArray("videos") ?: JSONArray()
                val urls = buildList {
                    for (i in 0 until vids.length()) {
                        val u = vids.optJSONObject(i)?.optString("url").orEmpty()
                        if (u.isNotBlank()) add(u)
                    }
                }
                if (urls.isNotEmpty()) PollOutcome.Completed(urls) else PollOutcome.Failed("empty_media")
            }
            "failed", "error" -> PollOutcome.Failed("media_task_failed")
            else -> PollOutcome.Pending
        }
    }

    override suspend fun ping(): Boolean = withContext(Dispatchers.IO) {
        if (cleanApiKey.isEmpty()) return@withContext false
        runCatching {
            val token = buildBearerToken(cleanApiKey)
            val req = Request.Builder()
                .url("$cleanBaseUrl/videos/text2video?pageNum=1&pageSize=1")
                .addHeader("Authorization", "Bearer $token")
                .get()
                .build()
            client.newCall(req).execute().use { it.code in 200..299 }
        }.getOrDefault(false)
    }
}

/** 6. Luma Dream Machine Video/Image AI Adapter (`POST /generations -> poll GET /generations/{id}`). */
class LumaMediaAdapter(
    agentId: String,
    apiKey: String,
    usageRecorder: UsageRecorder,
    model: String = DEFAULT_MODEL,
    baseUrl: String = DEFAULT_BASE_URL,
    client: OkHttpClient = ProxyClientBuilder.build(readTimeoutSeconds = 180L),
) : TaskPollingMediaAdapter(
    agentId = agentId,
    apiKey = apiKey,
    usageRecorder = usageRecorder,
    baseUrl = baseUrl,
    defaultBaseUrl = DEFAULT_BASE_URL,
    client = client,
    providerLabel = "Luma Dream Machine",
    mediaEmoji = "\u2728",
    pollIntervalMillis = 4_000L,
    maxPollAttempts = 45,
) {
    companion object {
        const val DEFAULT_MODEL = "ray-2"
        const val DEFAULT_BASE_URL = "https://api.lumalabs.ai/dream-machine/v1"
    }

    private val effectiveModel = model.trim().ifEmpty { DEFAULT_MODEL }

    override suspend fun submitTask(prompt: String): SubmitOutcome {
        val payload = JSONObject()
            .put("prompt", prompt.take(2000))
            .put("model", effectiveModel)
            .toString()
        val req = Request.Builder()
            .url("$cleanBaseUrl/generations")
            .addHeader("Authorization", "Bearer $cleanApiKey")
            .addHeader("Content-Type", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val (code, json) = executeJson(req)
        if (code !in 200..299) return SubmitOutcome.Failed(ProxyClientBuilder.describeHttpError(code, json.toString()))
        val id = json.optString("id")
        return if (id.isNotBlank()) SubmitOutcome.AsyncTask(id) else SubmitOutcome.Failed("missing_task_id")
    }

    override suspend fun pollTask(taskId: String): PollOutcome {
        val req = Request.Builder()
            .url("$cleanBaseUrl/generations/$taskId")
            .addHeader("Authorization", "Bearer $cleanApiKey")
            .get()
            .build()
        val (code, json) = executeJson(req)
        if (code !in 200..299) return PollOutcome.Failed(ProxyClientBuilder.describeHttpError(code, json.toString()))
        return when (json.optString("state", "").lowercase()) {
            "completed" -> {
                val assets = json.optJSONObject("assets")
                val urls = buildList {
                    assets?.optString("video")?.takeIf { it.isNotBlank() }?.let { add(it) }
                    assets?.optString("image")?.takeIf { it.isNotBlank() }?.let { add(it) }
                }
                if (urls.isNotEmpty()) PollOutcome.Completed(urls) else PollOutcome.Failed("empty_media")
            }
            "failed" -> PollOutcome.Failed("media_task_failed")
            else -> PollOutcome.Pending
        }
    }

    override suspend fun ping(): Boolean = withContext(Dispatchers.IO) {
        if (cleanApiKey.isEmpty()) return@withContext false
        runCatching {
            val req = Request.Builder()
                .url("$cleanBaseUrl/generations?limit=1")
                .addHeader("Authorization", "Bearer $cleanApiKey")
                .get()
                .build()
            client.newCall(req).execute().use { it.code in 200..299 }
        }.getOrDefault(false)
    }
}

/** 7. HeyGen AI Avatar Video Adapter (`POST /v2/video/generate -> poll GET /v1/video_status.get`). */
class HeyGenMediaAdapter(
    agentId: String,
    apiKey: String,
    usageRecorder: UsageRecorder,
    model: String = DEFAULT_MODEL,
    baseUrl: String = DEFAULT_BASE_URL,
    client: OkHttpClient = ProxyClientBuilder.build(readTimeoutSeconds = 180L),
) : TaskPollingMediaAdapter(
    agentId = agentId,
    apiKey = apiKey,
    usageRecorder = usageRecorder,
    baseUrl = baseUrl,
    defaultBaseUrl = DEFAULT_BASE_URL,
    client = client,
    providerLabel = "HeyGen Avatar Video",
    mediaEmoji = "\uD83D\uDC64",
    pollIntervalMillis = 5_000L,
    maxPollAttempts = 48,
) {
    companion object {
        const val DEFAULT_MODEL = "Angela-inblackskirt-20220820"
        const val DEFAULT_VOICE_ID = "1bd001e7e50f421d891986aad5158bc8"
        const val DEFAULT_BASE_URL = "https://api.heygen.com"
    }

    private val avatarAndVoice: Pair<String, String> = run {
        val raw = model.trim()
        if ('|' in raw) {
            val parts = raw.split('|', limit = 2)
            parts[0].ifBlank { DEFAULT_MODEL } to parts[1].ifBlank { DEFAULT_VOICE_ID }
        } else {
            raw.ifEmpty { DEFAULT_MODEL } to DEFAULT_VOICE_ID
        }
    }

    override suspend fun submitTask(prompt: String): SubmitOutcome {
        val (avatarId, voiceId) = avatarAndVoice
        val videoInput = JSONObject()
            .put("character", JSONObject().put("type", "avatar").put("avatar_id", avatarId))
            .put("voice", JSONObject().put("type", "text").put("input_text", prompt.take(1500)).put("voice_id", voiceId))
        val payload = JSONObject()
            .put("video_inputs", JSONArray().put(videoInput))
            .put("dimension", JSONObject().put("width", 1280).put("height", 720))
            .toString()
        val req = Request.Builder()
            .url("$cleanBaseUrl/v2/video/generate")
            .addHeader("X-Api-Key", cleanApiKey)
            .addHeader("Content-Type", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val (code, json) = executeJson(req)
        if (code !in 200..299) return SubmitOutcome.Failed(ProxyClientBuilder.describeHttpError(code, json.toString()))
        val videoId = json.optJSONObject("data")?.optString("video_id").orEmpty()
            .ifBlank { json.optString("video_id") }
        return if (videoId.isNotBlank()) SubmitOutcome.AsyncTask(videoId) else SubmitOutcome.Failed("missing_task_id")
    }

    override suspend fun pollTask(taskId: String): PollOutcome {
        val encoded = URLEncoder.encode(taskId, "UTF-8")
        val req = Request.Builder()
            .url("$cleanBaseUrl/v1/video_status.get?video_id=$encoded")
            .addHeader("X-Api-Key", cleanApiKey)
            .get()
            .build()
        val (code, json) = executeJson(req)
        if (code !in 200..299) return PollOutcome.Failed(ProxyClientBuilder.describeHttpError(code, json.toString()))
        val data = json.optJSONObject("data") ?: json
        return when (data.optString("status", "").lowercase()) {
            "completed", "success" -> {
                val url = data.optString("video_url").ifBlank { data.optString("url") }
                if (url.isNotBlank()) PollOutcome.Completed(listOf(url)) else PollOutcome.Failed("empty_media")
            }
            "failed", "error" -> PollOutcome.Failed("media_task_failed")
            else -> PollOutcome.Pending
        }
    }

    override suspend fun ping(): Boolean = withContext(Dispatchers.IO) {
        if (cleanApiKey.isEmpty()) return@withContext false
        runCatching {
            val req = Request.Builder()
                .url("$cleanBaseUrl/v2/user/remaining_quota")
                .addHeader("X-Api-Key", cleanApiKey)
                .get()
                .build()
            client.newCall(req).execute().use { it.code in 200..299 }
        }.getOrDefault(false)
    }
}
