package com.bubu.agentworkspace.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Minimal parent tables referenced by the Broadcast / Monitor / Keep-Alive
 * entities below. Full Agent/Room/User fields live in their own modules;
 * these columns are the ones this feature set depends on (id + FK targets).
 * Keep-Alive state is stored in [AgentSettingsEntity], not here, so a
 * settings change never rewrites the agent row.
 */
@Entity(tableName = "agents")
data class AgentEntity(
    @PrimaryKey val id: String,
    val name: String,
    val emailOrId: String,
    val provider: String, // Provider.name
    val status: String = "OFFLINE", // AgentStatus.name
    val quotaLimit: Long? = null,
    val quotaUsed: Long = 0,
    val quotaResetsAtMillis: Long? = null,
    val lastSeenAtMillis: Long? = null,
    /** KontenHub §2.3: self-approve is OFF by default (4-eyes rule). */
    val canSelfApprove: Boolean = false,
    /** Webhook or custom OpenAI-compatible base URL (https); secret never stored here. */
    val webhookUrl: String? = null,
    /** Custom avatar per slot (docs/03 §5): app-private file path, e.g. files/avatars/<id>.jpg. Null = initials fallback. */
    val avatarUri: String? = null,
    /** Per-agent role prompt (docs/03 §7.4, docs/04 §1.2): prepended to adapter prompts via PromptBuilder. */
    val rolePrompt: String = "",
    /** Manual proxy per account (docs/03 §7.6). Host/port/username only — the password is write-only in the Keystore (ApiKeyStore proxy secret), never in Room, never logged, never returned by any GET. */
    val proxyHost: String? = null,
    val proxyPort: Int? = null,
    val proxyUsername: String? = null,
    val modelName: String = "",
    val proxyUrl: String? = null,
    val isModerator: Boolean = false,
    /** Enterprise v1.5: assigned proxy_pool id; null = per-agent proxy fields / direct. */
    val proxyId: String? = null,
    /** v1.6 pin + tags (muse-switcher adoption): pinned agents sort first; tagsCsv comma-separated. */
    val isPinned: Boolean = false,
    val tagsCsv: String = "",
)

@Entity(tableName = "rooms")
data class RoomEntity(
    @PrimaryKey val id: String,
    val name: String,
    /** Room PIN hash (Argon2) lives on the server / in secure storage — never here. */
    val requireApproval: Boolean = false,
    /** Office channels (docs/04 §1.1): a channel IS a Room. */
    val channelType: String = "GENERAL", // ChannelType.name
    val isDm: Boolean = false,
    /** @ai target for this room; null = fall back to the Moderator agent. */
    val coManagerAgentId: String? = null,
    /** Morning briefing (docs/04 §3). */
    val briefingEnabled: Boolean = false,
    /** HH:mm WIB (Asia/Jakarta). Default 08:00. */
    val briefingTimeWib: String = "08:00",
)

@Entity(tableName = "users")
data class UserEntity(
    @PrimaryKey val id: String,
    val displayName: String,
    val role: String, // Role.name: ADMIN / MEMBER / REVIEWER / MODERATOR
)
