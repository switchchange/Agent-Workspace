package com.bubu.agentworkspace.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.Room
import com.bubu.agentworkspace.ai.adapter.AdapterFactory
import com.bubu.agentworkspace.ai.adapter.AgentAdapter
import com.bubu.agentworkspace.ai.adapter.UsageRecorder
import com.bubu.agentworkspace.data.local.AppDatabase
import com.bubu.agentworkspace.data.local.RoomUsageRecorder
import com.bubu.agentworkspace.data.local.dao.AgentDao
import com.bubu.agentworkspace.data.local.dao.AgentSettingsDao
import com.bubu.agentworkspace.data.local.dao.AgentUsageDao
import com.bubu.agentworkspace.data.local.dao.AuditLogDao
import com.bubu.agentworkspace.data.local.dao.BriefingScheduleDao
import com.bubu.agentworkspace.data.local.dao.BroadcastDao
import com.bubu.agentworkspace.data.local.dao.CollaborationDao
import com.bubu.agentworkspace.data.local.dao.JobQueueDao
import com.bubu.agentworkspace.data.local.dao.KnowledgeDao
import com.bubu.agentworkspace.data.local.dao.MessageDao
import com.bubu.agentworkspace.data.local.dao.PollDao
import com.bubu.agentworkspace.data.local.dao.ProxyPoolDao
import com.bubu.agentworkspace.data.local.dao.ScheduledNotificationDao
import com.bubu.agentworkspace.data.local.dao.RoomDao
import com.bubu.agentworkspace.data.local.dao.SkillDao
import com.bubu.agentworkspace.data.local.dao.TicketApproverDao
import com.bubu.agentworkspace.data.local.dao.TicketDao
import com.bubu.agentworkspace.data.local.dao.UserDao
import com.bubu.agentworkspace.data.local.entity.MessageEntity
import com.bubu.agentworkspace.domain.model.AgentStatus
import com.bubu.agentworkspace.domain.model.TicketState
import com.bubu.agentworkspace.domain.usecase.AuditLogger
import com.bubu.agentworkspace.domain.usecase.AgentDispatch
import com.bubu.agentworkspace.domain.usecase.BroadcastUseCase
import com.bubu.agentworkspace.domain.usecase.CollaborationUseCase
import com.bubu.agentworkspace.domain.usecase.KeepAliveUseCase
import com.bubu.agentworkspace.domain.usecase.PollUseCase
import com.bubu.agentworkspace.domain.usecase.MonitorUseCase
import com.bubu.agentworkspace.domain.usecase.PromptBuilder
import com.bubu.agentworkspace.domain.usecase.WorkingTracker
import com.bubu.agentworkspace.service.JobRunner
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.appSettingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "app_settings")

/** Thread-safe per-agent adapter registry (Solo mode). */
@Singleton
class AdapterRegistry {
    val adapters: MutableMap<String, AgentAdapter> = ConcurrentHashMap()

    /** Register (or replace) the adapter for one agent. */
    fun register(adapter: AgentAdapter) {
        adapters[adapter.agentId] = adapter
    }

    /** Remove the adapter for one agent. No-op when absent. */
    fun unregister(agentId: String) {
        adapters.remove(agentId)
    }
}

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, AppDatabase.DATABASE_NAME)
            .addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5, AppDatabase.MIGRATION_5_6, AppDatabase.MIGRATION_6_7, AppDatabase.MIGRATION_7_8)
            .build()

    @Provides fun provideAgentDao(db: AppDatabase): AgentDao = db.agentDao()
    @Provides fun provideRoomDao(db: AppDatabase): RoomDao = db.roomDao()
    @Provides fun provideUserDao(db: AppDatabase): UserDao = db.userDao()
    @Provides fun provideBroadcastDao(db: AppDatabase): BroadcastDao = db.broadcastDao()
    @Provides fun provideAgentUsageDao(db: AppDatabase): AgentUsageDao = db.agentUsageDao()
    @Provides fun provideAgentSettingsDao(db: AppDatabase): AgentSettingsDao = db.agentSettingsDao()
    @Provides fun provideMessageDao(db: AppDatabase): MessageDao = db.messageDao()
    @Provides fun provideTicketDao(db: AppDatabase): TicketDao = db.ticketDao()
    @Provides fun provideTicketApproverDao(db: AppDatabase): TicketApproverDao = db.ticketApproverDao()
    @Provides fun provideJobQueueDao(db: AppDatabase): JobQueueDao = db.jobQueueDao()
    @Provides fun provideKnowledgeDao(db: AppDatabase): KnowledgeDao = db.knowledgeDao()
    @Provides fun provideBriefingScheduleDao(db: AppDatabase): BriefingScheduleDao = db.briefingScheduleDao()
    @Provides fun provideAuditLogDao(db: AppDatabase): AuditLogDao = db.auditLogDao()
    @Provides fun provideCollaborationDao(db: AppDatabase): CollaborationDao = db.collaborationDao()
    @Provides fun providePollDao(db: AppDatabase): PollDao = db.pollDao()
    @Provides fun provideSkillDao(db: AppDatabase): SkillDao = db.skillDao()
    @Provides fun provideProxyPoolDao(db: AppDatabase): ProxyPoolDao = db.proxyPoolDao()
    @Provides fun provideScheduledNotificationDao(db: AppDatabase): ScheduledNotificationDao = db.scheduledNotificationDao()

    @Provides
    @Singleton
    fun provideAuditLogger(auditLogDao: AuditLogDao): AuditLogger = AuditLogger(auditLogDao)

    @Provides
    @Singleton
    fun provideWorkingTracker(): WorkingTracker = WorkingTracker()

    @Provides
    @Singleton
    fun providePromptBuilder(knowledgeDao: KnowledgeDao): PromptBuilder = PromptBuilder(knowledgeDao)

    @Provides
    @Singleton
    fun provideAgentDispatch(
        registry: AdapterRegistry,
        promptBuilder: PromptBuilder,
        workingTracker: WorkingTracker,
        skillDao: SkillDao,
        adapterFactory: AdapterFactory,
    ): AgentDispatch = AgentDispatch(
        registry = registry,
        promptBuilder = promptBuilder,
        workingTracker = workingTracker,
        skillDao = skillDao,
        ensureAdapter = { agentId -> adapterFactory.ensureAdapter(agentId) },
    )

    @Provides
    @Singleton
    fun provideCollaborationUseCase(
        agentDispatch: AgentDispatch,
        collaborationDao: CollaborationDao,
        messageDao: MessageDao,
        auditLogger: AuditLogger,
    ): CollaborationUseCase = CollaborationUseCase(agentDispatch, collaborationDao, messageDao, auditLogger)

    @Provides
    @Singleton
    fun providePollUseCase(
        pollDao: PollDao,
        agentDispatch: AgentDispatch,
        auditLogger: AuditLogger,
    ): PollUseCase = PollUseCase(pollDao, agentDispatch, auditLogger)

    @Provides
    @Singleton
    fun provideDataStore(@ApplicationContext context: Context): DataStore<Preferences> =
        context.appSettingsDataStore

    /** Global keep-alive settings live in DataStore (default OFF). */
    @Provides
    @Singleton
    fun provideKeepAliveGlobalStore(dataStore: DataStore<Preferences>): KeepAliveUseCase.KeepAliveGlobalStore =
        object : KeepAliveUseCase.KeepAliveGlobalStore {
            private val enabledKey = booleanPreferencesKey("keep_alive_global_enabled")
            private val intervalKey = intPreferencesKey("keep_alive_global_interval_minutes")
            override val globalEnabled: Flow<Boolean> = dataStore.data.map { it[enabledKey] ?: false }
            override val globalIntervalMinutes: Flow<Int> = dataStore.data.map { it[intervalKey] ?: 0 }
            override suspend fun setGlobal(enabled: Boolean, intervalMinutes: Int) {
                dataStore.edit {
                    it[enabledKey] = enabled
                    it[intervalKey] = if (enabled) intervalMinutes else 0
                }
            }
        }

    @Provides
    @Singleton
    fun provideKeepAliveUseCase(
        settingsDao: AgentSettingsDao,
        globalStore: KeepAliveUseCase.KeepAliveGlobalStore,
    ): KeepAliveUseCase = KeepAliveUseCase(settingsDao, globalStore)

    @Provides
    @Singleton
    fun provideMonitorUseCase(usageDao: AgentUsageDao): MonitorUseCase = MonitorUseCase(usageDao)

    @Provides
    @Singleton
    fun provideUsageRecorder(usageDao: AgentUsageDao): UsageRecorder = RoomUsageRecorder(usageDao)

    @Provides
    @Singleton
    fun provideAdapterRegistry(): AdapterRegistry = AdapterRegistry()

    @Provides
    @Singleton
    fun provideBroadcastUseCase(
        broadcastDao: BroadcastDao,
        usageRecorder: UsageRecorder,
        adapterFactory: AdapterFactory,
        agentDao: AgentDao,
        messageDao: MessageDao,
        promptBuilder: PromptBuilder,
        workingTracker: WorkingTracker,
        auditLogger: AuditLogger,
    ): BroadcastUseCase = BroadcastUseCase(
        broadcastDao = broadcastDao,
        usageRecorder = usageRecorder,
        // v1.1: lazily rebuilds the adapter from Keystore + Room when the
        // registry has no live instance (strict superset of registry lookup).
        adapterFor = { agentId -> adapterFactory.ensureAdapter(agentId) },
        onAudit = { roomId, broadcastId, agentId, status, error ->
            val now = System.currentTimeMillis()
            if (status.name == "SENT") {
                agentDao.updateLastSeen(agentId, now)
                agentDao.updateStatus(agentId, AgentStatus.IDLE.name)
            }
            auditLogger.log(
                action = if (status.name == "SENT") "broadcast.sent" else "broadcast.failed",
                actorId = "owner",
                targetId = broadcastId,
                targetType = "broadcast",
                detail = "$agentId:${error ?: "ok"}",
            )
        },
        // v1.1: post the agent's broadcast reply back into the room chat.
        onAgentReply = { roomId, agentId, replyText ->
            if (roomId != "all" && roomId.isNotBlank()) {
                val agentName = agentDao.byId(agentId)?.name ?: "Agent"
                messageDao.insert(
                    MessageEntity(
                        id = UUID.randomUUID().toString(),
                        roomId = roomId,
                        senderId = agentId,
                        senderName = agentName,
                        senderType = "agent",
                        body = replyText,
                        createdAtMillis = System.currentTimeMillis(),
                    ),
                )
            }
        },
        promptBuilder = { roomId, message -> promptBuilder.build(roomId, "", message) },
        workingTracker = workingTracker,
        onKnowledgeInjected = { ids ->
            auditLogger.log(
                action = "knowledge.injected",
                actorId = "owner",
                targetId = "",
                targetType = "knowledge",
                detail = "entries=${ids.size}",
            )
        },
    )

    /**
     * Queue job runner (Solo, v1.2 + audit v1.1 priority #3). Real adapter
     * dispatch — the "no_adapter" placeholder is gone:
     *   - ticket missing / no assignee / no adapter -> short error code
     *     (job retries with back-off, then the ticket goes BLOCKED)
     *   - agent resolution falls back assignee -> room co-manager -> moderator (v1.1)
     *   - adapter call -> knowledge-injected prompt, Working badge held
     *   - success -> completion summary posted into the room chat (v1.1),
     *     guarded transition to DONE (IN_PROGRESS goes via REVIEW first —
     *     queueing was already approval-gated), sets completedAtMillis,
     *     clears the queued flag, audits each step
     * The runner never invents success: a null return means the adapter
     * really answered ok.
     */
    @Provides
    @Singleton
    fun provideJobRunner(
        ticketDao: TicketDao,
        roomDao: RoomDao,
        agentDao: AgentDao,
        messageDao: MessageDao,
        adapterFactory: AdapterFactory,
        promptBuilder: PromptBuilder,
        workingTracker: WorkingTracker,
        auditLogger: AuditLogger,
    ): JobRunner = JobRunner { ticketId ->
        val ticket = ticketDao.byId(ticketId) ?: return@JobRunner "ticket_not_found"
        val from = runCatching { TicketState.valueOf(ticket.state) }.getOrNull()
            ?: return@JobRunner "invalid_state"
        if (from != TicketState.REVIEW && from != TicketState.IN_PROGRESS) {
            return@JobRunner "invalid_state"
        }
        // v1.1 agent fallback: explicit assignee -> room co-manager -> moderator.
        val room = roomDao.byId(ticket.roomId)
        val agentId = ticket.assigneeId?.takeIf { agentDao.byId(it) != null }
            ?: room?.coManagerAgentId
            ?: agentDao.allAgentsOnce().firstOrNull { it.isModerator }?.id
            ?: return@JobRunner "no_assignee"
        val agent = agentDao.byId(agentId) ?: return@JobRunner "agent_not_found"
        val adapter = adapterFactory.ensureAdapter(agentId) ?: return@JobRunner "no_adapter"
        try {
            workingTracker.markWorking(agentId)
            agentDao.updateStatus(agentId, AgentStatus.WORKING.name)
            val userMessage = "Ticket: ${ticket.title}\n${ticket.description}".trim()
            val (prompt, injectedIds) = promptBuilder.build(ticket.roomId, "", userMessage)
            if (injectedIds.isNotEmpty()) {
                auditLogger.log("knowledge.injected", agentId, ticket.id, "ticket", "entries=${injectedIds.size}")
            }
            val result = adapter.sendMessage(prompt)
            val now = System.currentTimeMillis()
            if (!result.ok) {
                agentDao.updateStatus(agentId, AgentStatus.ERROR.name)
                auditLogger.log("queue.attempt_failed", agentId, ticket.id, "ticket", "Queue job gagal untuk '${ticket.title.take(50)}': ${result.error ?: "adapter_error"}")
                return@JobRunner (result.error ?: "adapter_error")
            }
            agentDao.updateLastSeen(agentId, now)
            agentDao.updateStatus(agentId, AgentStatus.IDLE.name)
            // v1.1: post the completion summary into the room chat.
            val reply = result.replyText?.trim().orEmpty().ifEmpty { "Ticket processed." }
            messageDao.insert(
                MessageEntity(
                    id = UUID.randomUUID().toString(),
                    roomId = ticket.roomId,
                    senderId = agentId,
                    senderName = agent.name,
                    senderType = "agent",
                    body = "\u2705 [${ticket.title}]\n$reply",
                    createdAtMillis = now,
                ),
            )
            var currentState = from
            var current = ticket
            if (currentState == TicketState.IN_PROGRESS) {
                ticketDao.update(current.copy(state = TicketState.REVIEW.name, assigneeId = agentId, assigneeType = "agent", updatedAtMillis = now))
                auditLogger.log("ticket.transition", agentId, ticket.id, "ticket", "IN_PROGRESS->REVIEW")
                current = current.copy(state = TicketState.REVIEW.name)
                currentState = TicketState.REVIEW
            }
            if (TicketState.canTransition(currentState, TicketState.DONE)) {
                ticketDao.update(
                    current.copy(
                        state = TicketState.DONE.name,
                        assigneeId = agentId,
                        assigneeType = "agent",
                        completedAtMillis = now,
                        isQueued = false,
                        updatedAtMillis = now,
                    ),
                )
                auditLogger.log("ticket.transition", agentId, ticket.id, "ticket", "REVIEW->DONE")
                auditLogger.log("queue.completed", agentId, ticket.id, "ticket", "Menyelesaikan antrean tiket '${ticket.title.take(50)}' -> DONE")
            } else {
                // REVIEW-only path (v1.1): job done, ticket stays for human review.
                ticketDao.update(
                    current.copy(
                        assigneeId = agentId,
                        assigneeType = "agent",
                        isQueued = false,
                        updatedAtMillis = now,
                    ),
                )
                auditLogger.log("queue.completed", agentId, ticket.id, "ticket", "Menyelesaikan antrean tiket '${ticket.title.take(50)}' -> ${currentState.name}")
            }
            null
        } catch (_: Exception) {
            "error"
        } finally {
            workingTracker.markIdle(agentId)
        }
    }
}
