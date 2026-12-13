package com.bubu.agentworkspace.domain.model

/** RBAC roles. See spec: Admin, Member, Reviewer, Moderator. */
enum class Role { ADMIN, MEMBER, REVIEWER, MODERATOR }

enum class AgentStatus { OFFLINE, IDLE, WORKING, WAITING, ERROR, AWAY, RATE_LIMITED }

enum class Provider {
    // Phase 1-2: Text LLM APIs
    OPENAI,
    ANTHROPIC,
    GEMINI,
    DEEPSEEK,
    CUSTOM,
    // Phase 3: Multi-Account WebView Automation
    MUSE_WEB,
    // Phase 4: Media AI Expansion (Task-based Submit -> Poll -> Media URL)
    SUNO,
    ELEVENLABS,
    LEONARDO,
    RUNWAY,
    KLING,
    LUMA,
    HEYGEN,
    ;

    val isWebBased: Boolean get() = this == MUSE_WEB

    val isMediaProvider: Boolean
        get() = this == SUNO || this == ELEVENLABS || this == LEONARDO ||
            this == RUNWAY || this == KLING || this == LUMA || this == HEYGEN

    fun displayLabel(isIndonesian: Boolean = false): String = when (this) {
        OPENAI -> "OpenAI (ChatGPT)"
        ANTHROPIC -> "Anthropic (Claude)"
        GEMINI -> "Google (Gemini)"
        DEEPSEEK -> "DeepSeek"
        CUSTOM -> if (isIndonesian) "External API Agent (OpenAI-compatible)" else "External API Agent (OpenAI-compatible)"
        MUSE_WEB -> if (isIndonesian) "Muse (Web / WebView)" else "Muse (Web / WebView)"
        SUNO -> "Suno (Music AI)"
        ELEVENLABS -> "ElevenLabs (Voice AI)"
        LEONARDO -> "Leonardo (Image AI)"
        RUNWAY -> "Runway (Video AI)"
        KLING -> "Kling (Video AI)"
        LUMA -> "Luma (Dream Machine)"
        HEYGEN -> "HeyGen (Avatar Video)"
    }

    fun defaultEndpoint(): String = when (this) {
        OPENAI -> "https://api.openai.com/v1"
        ANTHROPIC -> "https://api.anthropic.com/v1"
        GEMINI -> "https://generativelanguage.googleapis.com/v1beta"
        DEEPSEEK -> "https://api.deepseek.com/v1"
        CUSTOM -> "https://api.openai.com/v1"
        MUSE_WEB -> "https://muse.ai/chat"
        SUNO -> "https://api.sunoapi.org/api/v1"
        ELEVENLABS -> "https://api.elevenlabs.io/v1"
        LEONARDO -> "https://cloud.leonardo.ai/api/rest/v1"
        RUNWAY -> "https://api.dev.runwayml.com/v1"
        KLING -> "https://api.klingai.com/v1"
        LUMA -> "https://api.lumalabs.ai/dream-machine/v1"
        HEYGEN -> "https://api.heygen.com"
    }
}

/** WebView account session lifecycle (Phase 3 multi-account WebView isolation). */
enum class WebSessionStatus {
    LOGIN_REQUIRED,
    /** v1.7.1: auth wall detected by classifier; user must open the agent session. 0 auto-retry. */
    NEEDS_LOGIN,
    LOGGED_IN,
    SESSION_EXPIRED,
    PAUSED,
}

data class Agent(
    val id: String,
    val name: String,
    val emailOrId: String,
    val provider: Provider,
    val status: AgentStatus = AgentStatus.OFFLINE,
    val avatarUri: String? = null,
    /** Per-agent role prompt (Group C item 9): prepended to adapter prompts via PromptBuilder. */
    val rolePrompt: String = "",
    /** Manual proxy (Group C item 14): host/port/username only. The password is write-only in the Keystore. */
    val proxyHost: String? = null,
    val proxyPort: Int? = null,
    val proxyUsername: String? = null,
    /** Quota: messages/tokens allowed in the current window, null = unlimited/unknown. */
    val quotaLimit: Long? = null,
    val quotaUsed: Long = 0,
    /** Epoch millis when the quota window resets, null = unknown / no reset. */
    val quotaResetsAtMillis: Long? = null,
    val lastSeenAtMillis: Long? = null,
    val keepAliveEnabled: Boolean = false,
    val modelName: String = "",
    val proxyUrl: String? = null,
    val isModerator: Boolean = false,
    val canSelfApprove: Boolean = false,
    val webhookUrl: String? = null,
    val hasApiKey: Boolean = false,
    /** Phase 3 WebView session status (only displayed when provider.isWebBased). */
    val webSessionStatus: WebSessionStatus = WebSessionStatus.LOGIN_REQUIRED,
    val isWebPaused: Boolean = false,
    val isPinned: Boolean = false,
    val tagsCsv: String = "",
) {
    val tags: List<String> get() = tagsCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    val quotaRemaining: Long? get() = quotaLimit?.minus(quotaUsed)?.coerceAtLeast(0)
    val quotaFraction: Float? get() = quotaLimit?.let {
        if (it <= 0) null else (quotaUsed.toFloat() / it).coerceIn(0f, 1f)
    }
    /** Idle > 30 min without a heartbeat/seen timestamp counts as AWAY (doc 03 §3). */
    fun isAway(nowMillis: Long = System.currentTimeMillis()): Boolean {
        val last = lastSeenAtMillis ?: return status == AgentStatus.OFFLINE
        return nowMillis - last > KeepAlive.IDLE_AWAY_THRESHOLD_MILLIS
    }
}
