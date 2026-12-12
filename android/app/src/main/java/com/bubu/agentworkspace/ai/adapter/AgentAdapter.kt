package com.bubu.agentworkspace.ai.adapter

import com.bubu.agentworkspace.domain.model.AgentUsage

/**
 * Minimal adapter contract used by Broadcast fan-out and Keep-Alive.
 * One implementation per provider (OpenAI / Anthropic / Gemini /
 * DeepSeek / Custom-Muse). Each instance owns its own OkHttpClient,
 * cookie jar and session dir — no state is shared across agents,
 * so a proxy / session for agent A can never leak to agent B.
 *
 * Implementations must report usage via [UsageRecorder] (counts only).
 */
interface AgentAdapter {
    val agentId: String
    /** Per-agent send timeout is applied by the caller (BroadcastUseCase). */
    suspend fun sendMessage(text: String): AdapterResult
    /** Lightweight liveness ping. Must NOT send a chat message. */
    suspend fun ping(): Boolean
    /**
     * Human-readable reason for the last ping failure (HTTP code + provider
     * error message, sanitized — never a key). Null when unknown/success.
     */
    suspend fun pingErrorDetail(): String? = null
}

data class AdapterResult(
    val ok: Boolean,
    val replyText: String? = null,
    val tokensIn: Long = 0,
    val tokensOut: Long = 0,
    val responseMillis: Long = 0,
    val error: String? = null, // error code + sanitized provider message — never a key
    /** The agent's reply text (null when the call failed). Rendered in chat, never logged. */
    val text: String? = null,
)

/** Counts-only usage sink. Implementations must never pass message text here. */
interface UsageRecorder {
    suspend fun record(agentId: String, delta: AgentUsageDelta)
}

data class AgentUsageDelta(
    val messagesSent: Long = 0,
    val messagesReceived: Long = 0,
    val tokensIn: Long = 0,
    val tokensOut: Long = 0,
    val apiCalls: Long = 0,
    val errors: Long = 0,
    val responseMillis: Long = 0,
)
