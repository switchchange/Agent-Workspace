package com.bubu.agentworkspace.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import com.bubu.agentworkspace.data.local.dao.AgentDao
import com.bubu.agentworkspace.data.local.dao.AuditLogDao
import com.bubu.agentworkspace.data.local.dao.BriefingScheduleDao
import com.bubu.agentworkspace.data.local.dao.KnowledgeDao
import com.bubu.agentworkspace.data.local.dao.MessageDao
import com.bubu.agentworkspace.data.local.dao.RoomDao
import com.bubu.agentworkspace.data.local.dao.TicketDao
import com.bubu.agentworkspace.data.local.dao.UserDao
import com.bubu.agentworkspace.data.local.entity.AgentEntity
import com.bubu.agentworkspace.data.local.entity.AuditLogEntity
import com.bubu.agentworkspace.data.local.entity.BriefingScheduleEntity
import com.bubu.agentworkspace.data.local.entity.KnowledgeEntryEntity
import com.bubu.agentworkspace.data.local.entity.MessageEntity
import com.bubu.agentworkspace.data.local.entity.RoomEntity
import com.bubu.agentworkspace.data.local.entity.TicketEntity
import com.bubu.agentworkspace.data.local.entity.UserEntity
import com.bubu.agentworkspace.domain.model.AgentStatus
import com.bubu.agentworkspace.domain.model.ChannelType
import com.bubu.agentworkspace.domain.model.Provider
import com.bubu.agentworkspace.domain.model.Role
import com.bubu.agentworkspace.domain.model.TicketState
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

/**
 * Seeds the workspace once on fresh install (audit v1.1 priority #5):
 * - 3 human members (Owner/Admin, Moderator, Reviewer)
 * - 10 sample AI agents across all 5 providers (Kurator is Moderator / @ai)
 * - 3 channels (#general, #dev-sprint, #announcements)
 * - 5 sample tickets across Kanban states + welcome chat + audit logs.
 *
 * Guarded by a DataStore flag so user edits/deletions are never overwritten
 * on subsequent app launches. Can also be invoked explicitly from Settings.
 */
@Singleton
class SeedDataInitializer @Inject constructor(
    private val dataStore: DataStore<Preferences>,
    private val userDao: UserDao,
    private val agentDao: AgentDao,
    private val roomDao: RoomDao,
    private val messageDao: MessageDao,
    private val ticketDao: TicketDao,
    private val knowledgeDao: KnowledgeDao,
    private val briefingScheduleDao: BriefingScheduleDao,
    private val auditLogDao: AuditLogDao,
) {
    companion object {
        private val SEED_DONE_KEY = booleanPreferencesKey("seed_v1_1_done")
        const val OWNER_USER_ID = "owner"
        const val ROOM_GENERAL_ID = "room-general"
        const val ROOM_DEV_ID = "room-dev-sprint"
        const val ROOM_ANNOUNCE_ID = "room-announcements"
    }

    suspend fun ensureSeededOnce() {
        val prefs = dataStore.data.first()
        if (prefs[SEED_DONE_KEY] == true) return
        if (agentDao.allAgentsOnce().isEmpty() && roomDao.allRoomsOnce().isEmpty()) {
            seedSampleWorkspace()
        }
        dataStore.edit { it[SEED_DONE_KEY] = true }
    }

    suspend fun seedSampleWorkspace() {
        val now = System.currentTimeMillis()

        // 1. Three human members
        val humans = listOf(
            UserEntity(id = OWNER_USER_ID, displayName = "Jimmy", role = Role.ADMIN.name),
            UserEntity(id = "human-moderator", displayName = "Rina", role = Role.MODERATOR.name),
            UserEntity(id = "human-reviewer", displayName = "Budi", role = Role.REVIEWER.name),
        )
        humans.forEach { userDao.insert(it) }

        // 2. Ten sample AI agents across the 5 providers (slots 10/20 since v1.2.1; editable via Dashboard -> Edit)
        val kuratorId = "agent-kurator"
        val koderId = "agent-koder"
        val risetId = "agent-riset"
        val arsitekId = "agent-arsitek"
        val sampleAgents = listOf(
            AgentEntity(
                id = kuratorId,
                name = "Kurator",
                emailOrId = "kurator@workspace.ai",
                provider = Provider.OPENAI.name,
                status = AgentStatus.OFFLINE.name,
                quotaLimit = 100_000,
                quotaUsed = 0,
                rolePrompt = "Moderator & Triage Coordinator",
                modelName = "gpt-4o-mini",
                isModerator = true,
            ),
            AgentEntity(
                id = arsitekId,
                name = "Arsitek",
                emailOrId = "arsitek@workspace.ai",
                provider = Provider.ANTHROPIC.name,
                status = AgentStatus.OFFLINE.name,
                quotaLimit = 100_000,
                quotaUsed = 0,
                rolePrompt = "System Architect & Security Reviewer",
                modelName = "claude-3-5-haiku-latest",
            ),
            AgentEntity(
                id = risetId,
                name = "Riset",
                emailOrId = "riset@workspace.ai",
                provider = Provider.GEMINI.name,
                status = AgentStatus.OFFLINE.name,
                quotaLimit = 150_000,
                quotaUsed = 0,
                rolePrompt = "Deep Researcher & Fact Checker",
                modelName = "gemini-3.8-flash",
            ),
            AgentEntity(
                id = koderId,
                name = "Koder",
                emailOrId = "koder@workspace.ai",
                provider = Provider.DEEPSEEK.name,
                status = AgentStatus.OFFLINE.name,
                quotaLimit = 200_000,
                quotaUsed = 0,
                rolePrompt = "Kotlin & FastAPI Engineer",
                modelName = "deepseek-chat",
            ),
            AgentEntity(
                id = "agent-penulis",
                name = "Penulis",
                emailOrId = "penulis@workspace.ai",
                provider = Provider.OPENAI.name,
                status = AgentStatus.OFFLINE.name,
                rolePrompt = "Technical Writer & Copywriter",
                modelName = "gpt-4o-mini",
            ),
            AgentEntity(
                id = "agent-analis",
                name = "Analis",
                emailOrId = "analis@workspace.ai",
                provider = Provider.GEMINI.name,
                status = AgentStatus.OFFLINE.name,
                rolePrompt = "Metrics & Data Analyst",
                modelName = "gemini-3.8-flash",
            ),
            AgentEntity(
                id = "agent-qa",
                name = "QA-Tester",
                emailOrId = "qa@workspace.ai",
                provider = Provider.ANTHROPIC.name,
                status = AgentStatus.OFFLINE.name,
                rolePrompt = "QA & Edge-Case Auditor",
                modelName = "claude-3-5-haiku-latest",
            ),
            AgentEntity(
                id = "agent-devops",
                name = "DevOps",
                emailOrId = "devops@workspace.ai",
                provider = Provider.DEEPSEEK.name,
                status = AgentStatus.OFFLINE.name,
                rolePrompt = "Docker & CI/CD Maintainer",
                modelName = "deepseek-chat",
            ),
            AgentEntity(
                id = "agent-planner",
                name = "Planner",
                emailOrId = "planner@workspace.ai",
                provider = Provider.OPENAI.name,
                status = AgentStatus.OFFLINE.name,
                rolePrompt = "Sprint & Ticket Planner",
                modelName = "gpt-4o-mini",
            ),
            AgentEntity(
                id = "agent-muse",
                name = "Muse",
                emailOrId = "muse@workspace.ai",
                provider = Provider.CUSTOM.name,
                status = AgentStatus.OFFLINE.name,
                rolePrompt = "Co-Creator & Creative Strategist",
                modelName = "gpt-4o-mini",
                webhookUrl = "https://api.openai.com/v1",
            ),
        )
        val existingIds = agentDao.allAgentsOnce().map { it.id }.toSet()
        var currentCount = existingIds.size
        for (agent in sampleAgents) {
            if (agent.id in existingIds) continue
            if (currentCount >= 10) break
            agentDao.insert(agent)
            currentCount++
        }

        // 3. Channels
        val rooms = listOf(
            RoomEntity(
                id = ROOM_GENERAL_ID,
                name = "general",
                channelType = ChannelType.GENERAL.name,
                coManagerAgentId = kuratorId,
                briefingEnabled = true,
                briefingTimeWib = "08:00",
            ),
            RoomEntity(
                id = ROOM_DEV_ID,
                name = "dev-sprint",
                channelType = ChannelType.PROJECT.name,
                coManagerAgentId = koderId,
            ),
            RoomEntity(
                id = ROOM_ANNOUNCE_ID,
                name = "announcements",
                channelType = ChannelType.ANNOUNCEMENT.name,
                coManagerAgentId = kuratorId,
            ),
        )
        rooms.forEach { roomDao.insert(it) }
        briefingScheduleDao.upsert(
            BriefingScheduleEntity(
                roomId = ROOM_GENERAL_ID,
                enabled = true,
                timeWib = "08:00",
            ),
        )

        // 4. Shared knowledge & welcome message
        knowledgeDao.insert(
            KnowledgeEntryEntity(
                id = "kb-welcome",
                roomId = ROOM_GENERAL_ID,
                title = "Workspace SOP",
                bodyMd = "Agent Workspace Phase 1: 4-eyes ticket review, max 20 active AI agents, counts-only usage telemetry.",
                tagsCsv = "sop,phase1",
                isGlobal = true,
                allowAiRead = true,
                allowAiAppend = false,
                createdById = OWNER_USER_ID,
                updatedAtMillis = now,
            ),
        )

        if (messageDao.recentForRoomOnce(ROOM_GENERAL_ID, 1).isEmpty()) {
            messageDao.insert(
                MessageEntity(
                    id = "msg-welcome-1",
                    roomId = ROOM_GENERAL_ID,
                    senderId = "system",
                    senderName = "Agent Workspace",
                    senderType = "system",
                    body = "Selamat datang di Agent Workspace! Buka Dashboard → tombol Edit pada agen (mis. Kurator) untuk mengisi API key, lalu sapa @Kurator atau @ai di sini.",
                    createdAtMillis = now - 60_000L,
                ),
            )
            messageDao.insert(
                MessageEntity(
                    id = "msg-welcome-2",
                    roomId = ROOM_GENERAL_ID,
                    senderId = kuratorId,
                    senderName = "Kurator",
                    senderType = "agent",
                    body = "Halo tim! Saya Kurator (Moderator #general). Mention @ai atau @Kurator untuk diskusi, atau gunakan + Task untuk membuat tiket baru.",
                    createdAtMillis = now - 30_000L,
                ),
            )
        }

        // 5. Sample tickets across Kanban states
        val sampleTickets = listOf(
            TicketEntity(
                id = "tkt-seed-open",
                roomId = ROOM_GENERAL_ID,
                title = "Siapkan API key provider AI di Dashboard",
                description = "Tap Edit pada agen di Dashboard untuk menyimpan API key ke Android Keystore.",
                state = TicketState.OPEN.name,
                assigneeId = kuratorId,
                assigneeType = "agent",
                createdById = OWNER_USER_ID,
                createdAtMillis = now - 300_000L,
                updatedAtMillis = now - 300_000L,
            ),
            TicketEntity(
                id = "tkt-seed-claimed",
                roomId = ROOM_GENERAL_ID,
                title = "Riset kompetitor multi-agent",
                description = "Bandingkan fitur antrean FIFO dan morning briefing.",
                state = TicketState.CLAIMED.name,
                assigneeId = risetId,
                assigneeType = "agent",
                createdById = OWNER_USER_ID,
                createdAtMillis = now - 240_000L,
                updatedAtMillis = now - 200_000L,
            ),
            TicketEntity(
                id = "tkt-seed-progress",
                roomId = ROOM_GENERAL_ID,
                title = "Integrasi adapter multi-provider",
                description = "Pastikan OpenAI, Anthropic, Gemini, DeepSeek, dan Custom berjalan terisolasi.",
                state = TicketState.IN_PROGRESS.name,
                assigneeId = koderId,
                assigneeType = "agent",
                createdById = OWNER_USER_ID,
                createdAtMillis = now - 180_000L,
                updatedAtMillis = now - 120_000L,
            ),
            TicketEntity(
                id = "tkt-seed-review",
                roomId = ROOM_GENERAL_ID,
                title = "Audit keamanan Android Keystore AES-256",
                description = "Verifikasi enkripsi GCM tanpa kebocoran log.",
                state = TicketState.REVIEW.name,
                assigneeId = arsitekId,
                assigneeType = "agent",
                createdById = "human-moderator",
                createdAtMillis = now - 150_000L,
                updatedAtMillis = now - 90_000L,
            ),
            TicketEntity(
                id = "tkt-seed-done",
                roomId = ROOM_DEV_ID,
                title = "Setup CI build Debug APK GitHub Actions",
                description = "Workflow assembleDebug otomatis setiap push.",
                state = TicketState.DONE.name,
                assigneeId = "agent-devops",
                assigneeType = "agent",
                createdById = OWNER_USER_ID,
                createdAtMillis = now - 500_000L,
                updatedAtMillis = now - 60_000L,
            ),
        )
        sampleTickets.forEach { ticket ->
            if (ticketDao.byId(ticket.id) == null) {
                ticketDao.insert(ticket)
            }
        }

        auditLogDao.insert(
            AuditLogEntity(
                id = UUID.randomUUID().toString(),
                action = "workspace.seeded",
                actorId = kuratorId,
                targetId = ROOM_GENERAL_ID,
                targetType = "room",
                detail = "Workspace diinisialisasi (3 manusia, 10 agen, 3 channel, 5 tiket contoh)",
                createdAtMillis = now,
            ),
        )
    }
}
