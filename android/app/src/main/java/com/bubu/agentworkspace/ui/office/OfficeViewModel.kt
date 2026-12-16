package com.bubu.agentworkspace.ui.office

import com.bubu.agentworkspace.ui.settings.AppLanguage
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bubu.agentworkspace.ai.adapter.AdapterFactory
import com.bubu.agentworkspace.ai.webview.WebViewSessionManager
import com.bubu.agentworkspace.data.local.SeedDataInitializer
import com.bubu.agentworkspace.data.local.dao.AgentDao
import com.bubu.agentworkspace.data.local.dao.JobQueueDao
import com.bubu.agentworkspace.data.local.dao.KnowledgeDao
import com.bubu.agentworkspace.data.local.dao.MessageDao
import com.bubu.agentworkspace.data.local.dao.RoomDao
import com.bubu.agentworkspace.data.local.dao.TicketApproverDao
import com.bubu.agentworkspace.data.local.dao.TicketDao
import com.bubu.agentworkspace.data.local.dao.UserDao
import com.bubu.agentworkspace.data.local.entity.JobQueueEntity
import com.bubu.agentworkspace.data.local.entity.MessageAckEntity
import com.bubu.agentworkspace.data.local.entity.MessageEntity
import com.bubu.agentworkspace.data.local.entity.RoomApproverEntity
import com.bubu.agentworkspace.data.local.entity.TicketApproverEntity
import com.bubu.agentworkspace.data.local.entity.TicketEntity
import com.bubu.agentworkspace.domain.model.Agent
import com.bubu.agentworkspace.domain.model.AgentStatus
import com.bubu.agentworkspace.domain.model.ApprovalPolicy
import com.bubu.agentworkspace.domain.model.AttachmentKind
import com.bubu.agentworkspace.domain.model.BroadcastDeliveryReport
import com.bubu.agentworkspace.domain.model.ChannelType
import com.bubu.agentworkspace.domain.model.ChatMessage
import com.bubu.agentworkspace.domain.model.ComposerAttachment
import com.bubu.agentworkspace.domain.model.MentionKind
import com.bubu.agentworkspace.domain.model.MentionTarget
import com.bubu.agentworkspace.domain.model.OfficeChannel
import com.bubu.agentworkspace.domain.model.Provider
import com.bubu.agentworkspace.domain.model.WebSessionStatus
import com.bubu.agentworkspace.domain.model.QuotedMessage
import com.bubu.agentworkspace.domain.model.Role
import com.bubu.agentworkspace.domain.model.Ticket
import com.bubu.agentworkspace.domain.model.TicketState
import com.bubu.agentworkspace.domain.usecase.AgentDispatch
import com.bubu.agentworkspace.domain.usecase.AuditLogger
import com.bubu.agentworkspace.domain.usecase.BroadcastUseCase
import com.bubu.agentworkspace.domain.usecase.MentionParser
import com.bubu.agentworkspace.domain.usecase.SmartSwitchUseCase
import com.bubu.agentworkspace.domain.usecase.SafetyRules
import com.bubu.agentworkspace.domain.usecase.TicketQueueUseCase
import com.bubu.agentworkspace.ui.enterprise.EnterprisePrefs
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.bubu.agentworkspace.domain.usecase.WorkingTracker
import com.bubu.agentworkspace.security.ApiKeyStore
import com.bubu.agentworkspace.service.QueueWorker
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

/**
 * Office ViewModel (docs/04 §1). Owns channel selection, chat, and the
 * Task Board. It does NOT own Broadcast/Monitor/Keep-Alive state.
 *
 * Guards enforced here (not just in the UI):
 * - + Channel: Admin/Moderator only.
 * - Quoted reply must be in the same room (MessageDao.byIdInRoom).
 * - @all / Broadcast are disabled in DM rooms (MentionParser + caller).
 * - Ticket state changes go through TicketState.canTransition only.
 * - Attachments: files max 20 MB, stored by reference, never base64 inline.
 * - Approve/Reject (v1.2): role/delegated-approver gate + 4-eyes rule
 *   (Ticket.canApprove); every decision is written to the audit log.
 * - @mention dispatch (v1.2): @name/@ai route ONLY to that agent's
 *   adapter; no adapter -> a visible "no_adapter" system message,
 *   never a pretended delivery.
 */
data class OfficeUiState(
    val channels: List<OfficeChannel> = emptyList(),
    val selectedChannelId: String? = null,
    val messages: List<ChatMessage> = emptyList(),
    val tickets: List<TicketEntity> = emptyList(),
    val agents: List<Agent> = emptyList(),
    val queueItems: List<JobQueueEntity> = emptyList(),
    val members: List<MentionParser.RoomMember> = emptyList(),
    /** Agents @-mentioned that have not replied yet ("Waiting: <name>"). */
    val waitingAgentNames: List<String> = emptyList(),
    /** v1.7.6-fix: agentId -> waiting since (banner shows duration). */
    val waitingSince: Map<String, Long> = emptyMap(),
    /** v1.7.6-fix: agentId -> circuit breaker until (banner + retry). */
    val breakerUntil: Map<String, Long> = emptyMap(),
    val ticketApprovers: List<TicketApproverEntity> = emptyList(),
    val roomApprovers: List<RoomApproverEntity> = emptyList(),
    val broadcastReport: BroadcastDeliveryReport? = null,
    val replyToId: String? = null,
    val error: String? = null,
    val notice: String? = null,
    /** Smart Switch pick (v1.2 item 6): agent NAME to @-mention in the
     *  composer, so the next message goes to the agent with the most
     *  remaining quota. Null when no pick was made. */
    val smartSwitchMention: String? = null,
    /** v1.6 Best-Quota Handoff prefill text for the composer. */
    val handoffPrefill: String? = null,
    /** v1.7.7 relay mandor: kartu progres Office. */
    val relayProgress: String? = null,
    val relayRunning: Boolean = false,
    val currentRole: Role = Role.MEMBER,
    val currentUserId: String = "",
)

@HiltViewModel
class OfficeViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val messageDao: MessageDao,
    private val ticketDao: TicketDao,
    private val approverDao: TicketApproverDao,
    private val knowledgeDao: KnowledgeDao,
    private val roomDao: RoomDao,
    private val agentDao: AgentDao,
    private val jobQueueDao: JobQueueDao,
    private val agentDispatch: AgentDispatch,
    private val workingTracker: WorkingTracker,
    private val auditLogger: AuditLogger,
    private val userDao: UserDao,
    private val apiKeyStore: ApiKeyStore,
    private val adapterFactory: AdapterFactory,
    private val broadcastUseCase: BroadcastUseCase,
    private val ticketQueueUseCase: TicketQueueUseCase,
    private val seedDataInitializer: SeedDataInitializer,
    private val dataStore: DataStore<Preferences>,
    private val webViewSessionManager: WebViewSessionManager,
) : ViewModel() {

    private val _state = MutableStateFlow(OfficeUiState())
    val state: StateFlow<OfficeUiState> = _state.asStateFlow()

    private val queueUseCase = TicketQueueUseCase()
    // v1.7.1: split semaphores — slow WebView turns must not block the
    // fast API agents (head-of-line blocking), and only one Chromium
    // renderer works at a time. Shared across messages.
    private val apiSemaphore = Semaphore(2)
    private val webViewSemaphore = Semaphore(2) // v1.7.4: 2 Muse WebView paralel (pool 3, per-agen mutex+profil terisolasi); fallback cookie-swap tetap serial via mutex-nya
    private var activeCollectedChannelId: String? = null
    private var relayJob: Job? = null
    @Volatile private var relayStopRequested = false
    @Volatile private var relayActiveIndukId: String? = null
    @Volatile private var relayActiveChildId: String? = null
    private var messagesJob: Job? = null
    private var ticketsJob: Job? = null

    init {
        viewModelScope.launch {
            seedDataInitializer.ensureSeededOnce()
            adapterFactory.restoreAll()
        }
        viewModelScope.launch {
            combine(agentDao.allAgents(), userDao.allUsers(), webViewSessionManager.sessions) { agentEntities, userEntities, webSessions ->
                val domainAgents = agentEntities.map { entity ->
                    Agent(
                        id = entity.id,
                        name = entity.name,
                        emailOrId = entity.emailOrId,
                        provider = runCatching { Provider.valueOf(entity.provider) }.getOrDefault(Provider.CUSTOM),
                        status = runCatching { AgentStatus.valueOf(entity.status) }.getOrDefault(AgentStatus.OFFLINE),
                        quotaLimit = entity.quotaLimit,
                        quotaUsed = entity.quotaUsed,
                        quotaResetsAtMillis = entity.quotaResetsAtMillis,
                        lastSeenAtMillis = entity.lastSeenAtMillis,
                        rolePrompt = entity.rolePrompt,
                        modelName = entity.modelName,
                        proxyUrl = entity.proxyUrl,
                        isModerator = entity.isModerator,
                        canSelfApprove = entity.canSelfApprove,
                        webhookUrl = entity.webhookUrl,
                        hasApiKey = apiKeyStore.hasApiKey(entity.id),
                        webSessionStatus = webSessions[entity.id]?.effectiveStatus
                            ?: WebSessionStatus.LOGIN_REQUIRED,
                        isPinned = entity.isPinned,
                        tagsCsv = entity.tagsCsv,
                    )
                }
                val roomMembers = buildList {
                    userEntities.forEach { u ->
                        add(
                            MentionParser.RoomMember(
                                id = u.id,
                                name = u.displayName,
                                kind = MentionKind.HUMAN,
                                role = u.role,
                                isModerator = u.role == Role.MODERATOR.name || u.role == Role.ADMIN.name,
                            ),
                        )
                    }
                    agentEntities.forEach { a ->
                        add(
                            MentionParser.RoomMember(
                                id = a.id,
                                name = a.name,
                                kind = MentionKind.AGENT,
                                provider = a.provider.lowercase(),
                                role = a.rolePrompt.ifBlank { a.provider },
                                isModerator = a.isModerator,
                            ),
                        )
                    }
                }
                domainAgents to roomMembers
            }.collect { (domainAgents, roomMembers) ->
                _state.value = _state.value.copy(agents = domainAgents, members = roomMembers)
                refreshWaitingNames()
            }
        }
        viewModelScope.launch {
            roomDao.allRooms().collect { rooms ->
                val channels = rooms.map {
                    OfficeChannel(
                        id = it.id,
                        name = it.name,
                        channelType = runCatching { ChannelType.valueOf(it.channelType) }
                            .getOrDefault(ChannelType.GENERAL),
                        isDm = it.isDm,
                        coManagerAgentId = it.coManagerAgentId,
                    )
                }
                val currentSelected = _state.value.selectedChannelId
                val remembered = runCatching {
                    dataStore.data.map { it[stringPreferencesKey("office_last_channel")] }.first()
                }.getOrNull()
                val validSelected = currentSelected?.takeIf { id -> channels.any { it.id == id } }
                    ?: remembered?.takeIf { id -> channels.any { it.id == id } }
                    ?: channels.firstOrNull { it.name == "general" }?.id
                    ?: channels.firstOrNull()?.id
                _state.value = _state.value.copy(
                    channels = channels,
                    selectedChannelId = validSelected,
                )
                if (validSelected != null && validSelected != activeCollectedChannelId) {
                    selectChannel(validSelected)
                }
            }
        }
        // Queue-status view (v1.2 item 2): live list of JobQueue items.
        viewModelScope.launch {
            jobQueueDao.allFlow().collect { jobs ->
                _state.value = _state.value.copy(queueItems = jobs)
            }
        }
        // "Waiting:" — agents @-mentioned that have not replied yet.
        viewModelScope.launch {
            workingTracker.waiting.collect {
                refreshWaitingNames()
            }
        }
        // v1.7.6-fix: circuit breaker banner state (sisa jeda + retry).
        viewModelScope.launch {
            webViewSessionManager.breakerUntil.collect { until ->
                _state.value = _state.value.copy(breakerUntil = until)
            }
        }
        // v1.7.6-fix: stale queue cleanup. Waiting entries older
        // than 6 minutes are leftovers, never live turns; clear
        // them with an honest notice instead of holding the channel.
        // Stale RUNNING jobs are re-queued once. Sessions/API keys
        // are never touched by this cleanup.
        viewModelScope.launch {
            val now0 = System.currentTimeMillis()
            val requeued = runCatching {
                jobQueueDao.requeueStaleRunning(now0 - 5 * 60_000L, now0)
            }.getOrDefault(0)
            if (requeued > 0) {
                _state.value = _state.value.copy(
                    notice = "Antrean stale dibersihkan: $requeued job RUNNING lama " +
                        "dikembalikan ke QUEUED (status jujur, sesi/API utuh).",
                )
            }
            // v1.7.7: tiket expired lama otomatis BLOCKED (bukan
            // label saja), sesi/API utuh.
            val swept = sweepExpiredTickets()
            if (swept > 0) {
                _state.value = _state.value.copy(
                    notice = "Tiket expired lama otomatis BLOCKED: $swept tiket " +
                        "(>6 menit tanpa hasil, alasan jujur di kartu; sesi/API utuh).",
                )
            }
            while (true) {
                delay(30_000L)
                // Watchdog expired: sapu berkala, bukan hanya init,
                // supaya tiket CLAIMED/IN_PROGRESS lama tidak
                // menggantung diam (relay aktif tidak disentuh).
                val sweptLoop = runCatching { sweepExpiredTickets() }.getOrDefault(0)
                if (sweptLoop > 0) {
                    _state.value = _state.value.copy(
                        notice = "Tiket expired otomatis BLOCKED: $sweptLoop tiket " +
                            "(>6 menit tanpa hasil; sesi/API utuh).",
                    )
                }
                val expired = workingTracker.pruneStaleWaiting()
                if (expired.isNotEmpty()) {
                    val names = expired.map { id ->
                        _state.value.agents.firstOrNull { it.id == id }?.name ?: id.take(8)
                    }
                    _state.value = _state.value.copy(
                        notice = "Antrean stale dibersihkan: Menunggu " +
                            names.joinToString(", ") +
                            " kedaluwarsa (>6 menit, bukan turn aktif) — " +
                            "daftar Menunggu dikosongkan, sesi/API utuh.",
                    )
                    refreshWaitingNames()
                }
            }
        }
    }

    /** v1.7.6-fix: manual "Bersihkan daftar Menunggu" from banner. */
    fun clearStaleWaiting() {
        val cleared = workingTracker.clearAllWaiting()
        if (cleared.isNotEmpty()) {
            val names = cleared.map { id ->
                _state.value.agents.firstOrNull { it.id == id }?.name ?: id.take(8)
            }
            _state.value = _state.value.copy(
                notice = "Daftar Menunggu dibersihkan manual: " +
                    names.joinToString(", ") +
                    " (status jujur: dibersihkan user, balasan yang " +
                    "masih jalan tetap tampil bila tiba; sesi/API utuh).",
            )
        }
        refreshWaitingNames()
    }

    /** v1.7.6-fix: "Coba lagi sekarang" resets one agent's breaker. */
    fun resetBreaker(agentId: String) {
        webViewSessionManager.resetBreaker(agentId)
        val name = _state.value.agents.firstOrNull { it.id == agentId }?.name ?: agentId.take(8)
        _state.value = _state.value.copy(
            notice = "Circuit breaker $name direset manual — agen bisa " +
                "dipanggil lagi sekarang (sesi/API utuh).",
        )
    }

    private fun refreshWaitingNames() {
        val agents = _state.value.agents
        val names = workingTracker.waiting.value.keys.mapNotNull { id ->
            agents.firstOrNull { it.id == id }?.name ?: id.take(8)
        }
        _state.value = _state.value.copy(
            waitingAgentNames = names,
            waitingSince = workingTracker.waiting.value,
        )
    }

    fun setIdentity(userId: String, role: Role) {
        _state.value = _state.value.copy(currentUserId = userId, currentRole = role)
    }

    fun setChannels(channels: List<OfficeChannel>) {
        _state.value = _state.value.copy(channels = channels)
    }

    fun clearError() {
        _state.value = _state.value.copy(error = null)
    }

    fun clearBroadcastReport() {
        _state.value = _state.value.copy(broadcastReport = null)
    }

    fun selectChannel(channelId: String) {
        activeCollectedChannelId = channelId
        viewModelScope.launch {
            runCatching {
                dataStore.edit { it[stringPreferencesKey("office_last_channel")] = channelId }
            }
        }
        messagesJob?.cancel()
        ticketsJob?.cancel()
        _state.value = _state.value.copy(selectedChannelId = channelId, replyToId = null, error = null)

        messagesJob = viewModelScope.launch {
            combine(
                messageDao.messagesForRoom(channelId),
                messageDao.acksForRoom(channelId),
            ) { entities, acks ->
                val byId = entities.associateBy { it.id }
                val acksByMsg = acks.groupBy({ it.messageId }, { it.ackerId })
                val memberMap = _state.value.members.associateBy { it.id }
                entities.map { entity ->
                    entity.toChatMessage(
                        byId = byId,
                        acks = acksByMsg[entity.id].orEmpty(),
                        memberMap = memberMap,
                    )
                }
            }.collect { mapped ->
                _state.value = _state.value.copy(messages = mapped)
            }
        }
        ticketsJob = viewModelScope.launch {
            ticketDao.ticketsForRoom(channelId).collect { tickets ->
                // Approvers for these tickets + the room, so the Task Board
                // can show Approve/Reject buttons for delegated approvers
                // without opening the Approvers dialog first.
                val ticketApprovers = tickets.flatMap { approverDao.forTicket(it.id) }
                val roomApprovers = approverDao.forRoom(channelId)
                _state.value = _state.value.copy(
                    tickets = tickets,
                    ticketApprovers = ticketApprovers,
                    roomApprovers = roomApprovers,
                )
            }
        }
    }

    /** + Channel & Broadcast — Admin/Moderator only. */
    fun canCreateChannel(): Boolean =
        _state.value.currentRole == Role.ADMIN || _state.value.currentRole == Role.MODERATOR

    fun setChannelModerator(agentId: String?) {
        val channelId = _state.value.selectedChannelId ?: return
        if (!canCreateChannel()) return
        viewModelScope.launch {
            roomDao.updateCoManager(channelId, agentId)
            val agentName = agentId?.let { id -> _state.value.agents.firstOrNull { it.id == id }?.name } ?: "None"
            auditLogger.log("channel.moderator_changed", "owner", channelId, "room", "Moderator channel diubah ke $agentName")
        }
    }

    fun startReply(messageId: String) {
        _state.value = _state.value.copy(replyToId = messageId)
    }

    fun cancelReply() {
        _state.value = _state.value.copy(replyToId = null)
    }

    /**
     * Send a chat message. [members] is used only for @mention resolution;
     * unresolved mentions stay plain text (MentionParser). Registered
     * agents are always added to the member list, so @name works in Solo
     * even when the caller passes no members.
     *
     * After the message is stored, every resolved @name/@ai agent target
     * is dispatched to its adapter (only that agent). No adapter ->
     * a visible "no_adapter" system message, never a pretended delivery.
     * Also persists attachments & real tickets from `+ Task`, and
     * dispatches live AI responses for any @mention (@name, @ai, @all, @provider).
     */
    fun sendMessage(
        body: String,
        members: List<MentionParser.RoomMember> = emptyList(),
        coManagerAgentId: String? = null,
        attachments: List<ComposerAttachment> = emptyList(),
    ) {
        val channelId = _state.value.selectedChannelId ?: run {
            _state.value = _state.value.copy(error = AppLanguage.t("Belum ada channel — buat channel dulu", "No channel yet — create a channel first"))
            return
        }
        val channel = _state.value.channels.firstOrNull { it.id == channelId }
        val isDm = channel?.isDm == true
        val trimmed = body.trim()
        if (trimmed.isEmpty() && attachments.isEmpty()) return

        val oversized = attachments.firstOrNull {
            it.kind == AttachmentKind.FILE &&
                (it.sizeBytes ?: 0) > ComposerAttachment.MAX_FILE_BYTES
        }
        if (oversized != null) {
            _state.value = _state.value.copy(error = AppLanguage.t("File terlalu besar (maks 20 MB): ${oversized.displayName}", "File too large (max 20 MB): ${oversized.displayName}"))
            return
        }
        // Solo members = caller members + every registered agent (HEAD),
        // falling back to the room's member list (v1.1).
        val agentMembers = _state.value.agents.map {
            MentionParser.RoomMember(
                id = it.id, name = it.name, kind = MentionKind.AGENT,
                provider = it.provider.name.lowercase(),
            )
        }
        val effectiveMembers = if (members.isNotEmpty()) {
            (members + agentMembers).distinctBy { it.id }
        } else {
            (_state.value.members + agentMembers).distinctBy { it.id }
        }
        val effectiveModeratorId = coManagerAgentId
            ?: channel?.coManagerAgentId
            ?: _state.value.agents.firstOrNull { it.isModerator }?.id

        val resolution = MentionParser.parse(trimmed, effectiveMembers, effectiveModeratorId, isDm)
        val recipientAgentIds = MentionParser.expandRecipients(
            resolution = resolution,
            members = effectiveMembers,
            senderId = _state.value.currentUserId,
        ).filter { targetId ->
            effectiveMembers.any { it.id == targetId && it.kind == MentionKind.AGENT }
        }

        viewModelScope.launch {
            val replyTo = _state.value.replyToId?.let { messageDao.byIdInRoom(it, channelId) }
            if (_state.value.replyToId != null && replyTo == null) {
                _state.value = _state.value.copy(error = AppLanguage.t("Pesan yang dikutip tidak ada di ruangan ini", "Quoted message is not in this room"), replyToId = null)
                return@launch
            }
            val now = System.currentTimeMillis()
            val firstAgentAssignee = recipientAgentIds.firstOrNull()

            // Materialize any + Task attachments into real TicketEntity rows!
            val persistedAttachments = attachments.map { att ->
                if (att.kind == AttachmentKind.TASK) {
                    val ticketId = UUID.randomUUID().toString()
                    val title = att.displayName?.trim().takeUnless { it.isNullOrEmpty() }
                        ?: trimmed.take(80).ifEmpty { "New Task" }
                    ticketDao.insert(
                        TicketEntity(
                            id = ticketId,
                            roomId = channelId,
                            title = title,
                            description = trimmed,
                            state = TicketState.OPEN.name,
                            assigneeId = firstAgentAssignee,
                            assigneeType = if (firstAgentAssignee != null) "agent" else null,
                            createdById = _state.value.currentUserId,
                            createdAtMillis = now,
                            updatedAtMillis = now,
                        ),
                    )
                    auditLogger.log("ticket.created", _state.value.currentUserId, ticketId, "ticket", "Tiket dibuat dari chat: '${title.take(50)}'")
                    att.copy(ref = ticketId, displayName = title)
                } else {
                    att
                }
            }

            val mentionCsv = resolution.targets.mapNotNull { it.targetId }.distinct().joinToString(",")
            messageDao.insert(
                MessageEntity(
                    id = UUID.randomUUID().toString(),
                    roomId = channelId,
                    senderId = _state.value.currentUserId,
                    senderName = "You",
                    body = trimmed.ifEmpty { "(Attachment)" },
                    replyToId = replyTo?.id,
                    mentionTargetIds = mentionCsv,
                    attachmentsJson = serializeAttachments(persistedAttachments),
                    createdAtMillis = now,
                ),
            )
            val infoError = if (resolution.unresolved.isNotEmpty()) {
                AppLanguage.t("Mention tidak dikenali: ${resolution.unresolved.joinToString(", ")} (gunakan @ai, @all, atau @NamaAgen)", "Unrecognized mention: ${resolution.unresolved.joinToString(", ")} (use @ai, @all, or @AgentName)")
            } else {
                null
            }
            _state.value = _state.value.copy(replyToId = null, error = infoError)
            // @mention dispatch (v1.2 item 5): only the mentioned agents.
            val isAllMention = resolution.targets.any { it.kind == MentionKind.ALL }
            val mentionedAgents = recipientAgentIds
                .mapNotNull { id -> _state.value.agents.firstOrNull { it.id == id } }
            val eligibleAgents = mentionedAgents
                .filter { agent ->
                    // v1.7.2: free CUSTOM agents are reserved as quota
                    // fallback; @all does not spend them up front.
                    !(isAllMention && isFreeFallbackAgent(agent)) &&
                    (!isAllMention || agent.hasApiKey ||
                        (agent.provider.isWebBased &&
                            (agent.webSessionStatus == WebSessionStatus.LOGGED_IN ||
                                // NEEDS_LOGIN joins @all only to fail
                                // instantly with a visible warning.
                                agent.webSessionStatus == WebSessionStatus.NEEDS_LOGIN)))
                }
            // v1.7.4: cap is the 20 agent slots, never a silent cut.
            // Anyone over the cap or not ready is named in a system
            // message and counted in the banner denominator (= mentions).
            val agentTargets = eligibleAgents.take(20)
            val skippedOverCap = eligibleAgents.drop(20)
            val notReady = mentionedAgents.filter { m ->
                eligibleAgents.none { it.id == m.id } &&
                    !(isAllMention && isFreeFallbackAgent(m))
            }
            if (skippedOverCap.isNotEmpty() || notReady.isNotEmpty()) {
                postSystemMessage(
                    channelId,
                    buildString {
                        append("Dispatch v1.7.6-fix: ${agentTargets.size}/${mentionedAgents.size} agen mention didispatch. ")
                        if (skippedOverCap.isNotEmpty()) {
                            append("Dilewati (batas 20): " +
                                skippedOverCap.joinToString(", ") { "@" + it.name } + ". ")
                        }
                        if (notReady.isNotEmpty()) {
                            append("Tidak didispatch (belum siap: tanpa API key / sesi belum login): " +
                                notReady.joinToString(", ") { "@" + it.name } + ".")
                        }
                    },
                )
            }
            // v1.7.6-fix: clear stale waiting leftovers BEFORE a new
            // dispatch so old names never hold this channel.
            val staleExpired = workingTracker.pruneStaleWaiting()
            if (staleExpired.isNotEmpty()) {
                val staleNames = staleExpired.map { id ->
                    _state.value.agents.firstOrNull { it.id == id }?.name ?: id.take(8)
                }
                postSystemMessage(
                    channelId,
                    "Antrean stale dibersihkan sebelum dispatch: Menunggu " +
                        staleNames.joinToString(", ") +
                        " kedaluwarsa (>6 menit) — status jujur, sesi/API utuh.",
                )
            }
            // v1.7.7 Relay Mandor: sekali chat ke mandor Planner
            // (atau satu agen) memuat mandor/autopilot/relay masuk
            // mode relay autopilot. Chat biasa tidak berubah.
            val relayKeywords = listOf("mandor", "autopilot", "relay")
            // v1.7.8: mandor = Planner bila disebut, selain itu agen
            // mention PERTAMA. Pekerja boleh ikut di-@mention dalam
            // perintah ("tahap1 wajib @X tahap2 wajib @Y") — itu
            // instruksi untuk mandor, bukan dispatch massal ke semua
            // mention (bug terbukti 15 Des: relay tidak jalan, semua
            // agen didispatch sendiri-sendiri).
            // Konsultasi Carbon low 15 Des: @all = broadcast biasa,
            // jangan masuk relay (fan-out 14 agen). Relay hanya bila
            // kata kunci mandor/autopilot/relay eksplisit di prompt.
            val mandorAgent = if (trimmed.contains("@all", ignoreCase = true)) {
                null
            } else {
                agentTargets.firstOrNull {
                    it.name.equals("Planner", ignoreCase = true)
                } ?: agentTargets.firstOrNull()
            }
            if (mandorAgent != null && relayKeywords.any {
                    trimmed.contains(it, ignoreCase = true)
                } && relayJob?.isActive != true) {
                val indukId = createChatTicket(
                    channelId = channelId,
                    agent = mandorAgent,
                    prompt = trimmed,
                    note = "tiket induk relay mandor v1.7.7",
                    titlePrefix = "Relay induk @${mandorAgent.name}: ",
                    extraDescription = "[RELAY|run:${System.currentTimeMillis()}|parent:induk|step:0/0|rev:0|retry:0]",
                )
                postSystemMessage(
                    channelId,
                    "Relay Mandor v1.7.12 dimulai: tiket induk [${indukId.take(8)}] " +
                        "@${mandorAgent.name}. Mandor menyusun rencana tahap, hasil tiap " +
                        "tahap balik ke mandor untuk putusan LANJUT/REVISI/GAGAL, " +
                        "FINAL dikirim ke Master. Maks 8 tahap, 2 revisi/tahap, " +
                        "1 retry/tahap. Tombol Stop relay ada di kartu progres Office.",
                )
                relayStopRequested = false
                relayJob = viewModelScope.launch {
                    runRelayMandor(channelId, mandorAgent, trimmed, indukId)
                }
                _state.value = _state.value.copy(replyToId = null, error = infoError)
                return@launch
            }
            if (mandorAgent != null && relayKeywords.any {
                    trimmed.contains(it, ignoreCase = true)
                } && relayJob?.isActive == true) {
                postSystemMessage(
                    channelId,
                    "Relay Mandor masih jalan — perintah relay baru tidak dimulai " +
                        "bersamaan. Pantau kartu progres atau tekan Stop relay dulu.",
                )
                _state.value = _state.value.copy(replyToId = null, error = infoError)
                return@launch
            }
            // v1.7.6-fix: every chat command to an agent becomes a
            // REAL ticket on the board (OPEN) before dispatch; the
            // dispatch then claims it and drives it to DONE/STAMPED
            // or BLOCKED. Board is never empty for a mandor order.
            val ticketIds = mutableMapOf<String, String>()
            for (agent in agentTargets) {
                ticketIds[agent.id] = createChatTicket(
                    channelId = channelId,
                    agent = agent,
                    prompt = trimmed,
                    note = "perintah chat",
                )
            }
            if (ticketIds.isNotEmpty()) {
                postSystemMessage(
                    channelId,
                    "Tiket dibuat v1.7.6-fix (OPEN, lihat tab Tasks): " +
                        agentTargets.joinToString(", ") {
                            "@${it.name} [${ticketIds[it.id]?.take(8)}]"
                        } +
                        ". Alur: open -> claimed -> in_progress -> review -> done -> stamped.",
                )
            }
            for (agent in agentTargets) {
                workingTracker.markWaiting(agent.id)
            }
            refreshWaitingNames()
            // Parallel bounded dispatch (max 3), retry/backoff, quota
            // fallback, and mention delegation with hop/visited guards.
            dispatchAgentsParallel(
                channelId = channelId,
                prompt = trimmed,
                targets = agentTargets,
                ticketIds = ticketIds,
                // Satu tugas jalan: single target or mandor order
                // runs sequentially, result returns before the next.
                sequential = agentTargets.size <= 1 ||
                    trimmed.contains("mandor", ignoreCase = true),
                hop = 0,
                batchIds = agentTargets.map { it.id }.toSet(),
                delegatedExecuted = mutableSetOf(),
                allowFallback = true,
                delegationBudget = java.util.concurrent.atomic.AtomicInteger(6),
                bannerDenominator = mentionedAgents.size,
                skippedNames = (skippedOverCap + notReady).map { it.name },
            )
            refreshWaitingNames()

            val infoError2 = if (resolution.unresolved.isNotEmpty()) {
                AppLanguage.t("Mention tidak dikenali: ${resolution.unresolved.joinToString(", ")} (gunakan @ai, @all, atau @NamaAgen)", "Unrecognized mention: ${resolution.unresolved.joinToString(", ")} (use @ai, @all, or @AgentName)")
            } else {
                null
            }
            _state.value = _state.value.copy(replyToId = null, error = infoError2)
            // (v1.2 path). The v1.1 dispatchToAgents() below is retained but
            // NOT called here — calling both would reply twice per agent.
        }
    }


    /** v1.7.2: free CUSTOM agents reserved for quota fallback. */
    private fun isFreeFallbackAgent(agent: Agent): Boolean =
        agent.provider == Provider.CUSTOM &&
            listOf("groq", "nvidia", "openrouter").any { agent.name.contains(it, ignoreCase = true) }

    private suspend fun postSystemMessage(channelId: String, body: String) {
        messageDao.insert(
            MessageEntity(
                id = UUID.randomUUID().toString(),
                roomId = channelId,
                senderId = "system",
                senderName = "System",
                senderType = "system",
                body = body,
                createdAtMillis = System.currentTimeMillis(),
            ),
        )
    }

    private suspend fun dispatchAgentsParallel(
        channelId: String,
        prompt: String,
        targets: List<Agent>,
        ticketIds: Map<String, String> = emptyMap(),
        sequential: Boolean = false,
        hop: Int,
        batchIds: Set<String>,
        delegatedExecuted: MutableSet<String>,
        allowFallback: Boolean,
        delegationBudget: java.util.concurrent.atomic.AtomicInteger =
            java.util.concurrent.atomic.AtomicInteger(6),
        bannerDenominator: Int = targets.size,
        skippedNames: List<String> = emptyList(),
    ) {
        // v1.7.2 partial @all: consume outcomes as each agent finishes
        // (concurrency still bounded: API semaphore 2 + WebView 1 = max
        // 3 parallel, the rest queue). A slow/failed agent never holds
        // back results that are already in, and quota fallback fires
        // per failed agent immediately instead of after awaitAll().
        val outcomes = mutableListOf<Pair<Agent, AgentDispatch.Result>>()
        coroutineScope {
            // v1.7.6-fix sequential gate: mandor / single-task mode
            // runs ONE agent at a time; the result lands before the
            // next ticket starts. @all keeps bounded parallelism.
            val sequentialGate = if (sequential) Semaphore(1) else null
            val pending = targets.map { agent ->
                async {
                    val semaphore = if (agent.provider.isWebBased) webViewSemaphore else apiSemaphore
                    if (sequentialGate != null) {
                        sequentialGate.withPermit {
                            semaphore.withPermit {
                                agent to dispatchOneWithRetry(
                                    channelId, prompt, agent, ticketIds[agent.id],
                                )
                            }
                        }
                    } else {
                        semaphore.withPermit {
                            agent to dispatchOneWithRetry(
                                channelId, prompt, agent, ticketIds[agent.id],
                            )
                        }
                    }
                }
            }.toMutableList()
            val fallbackJobs = mutableListOf<kotlinx.coroutines.Deferred<Pair<Agent, AgentDispatch.Result>>>()
            while (pending.isNotEmpty()) {
                val done = select {
                    pending.forEach { deferred -> deferred.onAwait { it to deferred } }
                }
                pending.remove(done.second)
                val (agent, outcome) = done.first
                outcomes += agent to outcome
                if (allowFallback && outcome is AgentDispatch.Result.Failed &&
                    (outcome.error.contains("429") || outcome.error.contains("503") ||
                        outcome.error.contains("RESOURCE_EXHAUSTED") ||
                        outcome.error.contains("empty_reply") ||
                        outcome.error.contains("reasoning_leak"))
                ) {
                    scheduleQuotaRetry(channelId, prompt, agent, outcome.error, ticketIds[agent.id])
                    // Fallback: ONLY the failed agent is diverted, to a
                    // ready free CUSTOM agent first; honest status when
                    // none is ready (e.g. key not filled yet).
                    val fallback = _state.value.agents.firstOrNull { candidate ->
                        candidate.id !in batchIds && candidate.id !in delegatedExecuted &&
                            isFreeFallbackAgent(candidate) && candidate.hasApiKey
                    } ?: _state.value.agents.firstOrNull { candidate ->
                        candidate.id !in batchIds && candidate.id !in delegatedExecuted &&
                            (candidate.hasApiKey ||
                                (candidate.provider.isWebBased &&
                                    candidate.webSessionStatus == WebSessionStatus.LOGGED_IN))
                    }
                    if (fallback != null) {
                        delegatedExecuted += fallback.id
                        val fallbackTicketId = createChatTicket(
                            channelId = channelId,
                            agent = fallback,
                            prompt = prompt,
                            note = "fallback kuota dari @${agent.name}",
                        )
                        workingTracker.markWaiting(fallback.id)
                        refreshWaitingNames()
                        fallbackJobs += async {
                            val fbOutcome = apiSemaphore.withPermit {
                                dispatchOneWithRetry(
                                    channelId,
                                    prompt + "\n\n[Fallback kuota v1.7.4: agen ${agent.name} gagal 429/503/kosong, tolong ambil alih tugas ini.]",
                                    fallback,
                                    fallbackTicketId,
                                )
                            }
                            workingTracker.clearWaiting(fallback.id)
                            refreshWaitingNames()
                            // v1.7.3: fallback outcome counts in the banner.
                            fallback to fbOutcome
                        }
                    } else {
                        val waitingFree = _state.value.agents.filter {
                            isFreeFallbackAgent(it) && !it.hasApiKey
                        }
                        postSystemMessage(
                            channelId,
                            if (waitingFree.isNotEmpty()) {
                                "Fallback kuota untuk ${agent.name} belum siap: agen gratis " +
                                    waitingFree.joinToString(", ") { it.name } +
                                    " belum ada API key — hasil agen lain tetap tampil (parsial)."
                            } else {
                                "Fallback kuota untuk ${agent.name} tidak tersedia — hasil agen lain tetap tampil (parsial)."
                            },
                        )
                    }
                }
            }
            outcomes += fallbackJobs.awaitAll()
        }
        if (bannerDenominator > 1) {
            val targetIds = targets.map { it.id }.toSet()
            val initial = outcomes.filter { it.first.id in targetIds }
            val fallbackOutcomes = outcomes.filter { it.first.id !in targetIds }
            val clean = initial.count {
                (it.second as? AgentDispatch.Result.Delivered)?.warning == null &&
                    it.second is AgentDispatch.Result.Delivered
            }
            val warned = initial.count {
                (it.second as? AgentDispatch.Result.Delivered)?.warning != null
            }
            val failed = initial.size - clean - warned
            val fbOk = fallbackOutcomes.count { it.second is AgentDispatch.Result.Delivered }
            postSystemMessage(
                channelId,
                buildString {
                    append("Hasil dispatch v1.7.6-fix: $clean/$bannerDenominator agen mention berhasil bersih")
                    if (warned > 0) append(", $warned berhasil dengan catatan")
                    append(", $failed gagal")
                    if (skippedNames.isNotEmpty()) {
                        append(", ${skippedNames.size} dilewati (" +
                            skippedNames.joinToString(", ") { "@" + it } + ")")
                    }
                    if (fallbackOutcomes.isNotEmpty()) {
                        append(", fallback $fbOk/${fallbackOutcomes.size} berhasil")
                    }
                    append(" (detail per agen di atas).")
                },
            )
        }
        // v1.7.4 explicit delegation ONLY: [[DELEGASI: @NamaAgen | instruksi]]
        // Carbon consultation: wave coalescing. Delegation to an agent
        // that already ran in the initial batch is LEGAL and executes
        // exactly once as delegatee (the old visited=all-batch set
        // silently swallowed every such delegation). All delegations
        // to the same target in one wave merge into one run; each
        // agent runs at most once as delegatee per user message;
        // self-delegation is rejected; hop <= 2; global budget 6.
        if (hop < 2) {
            val pattern = Regex(
                "\\[\\[DELEGASI:\\s*@([^\\]|]+?)\\s*\\|\\s*([^\\]]+)\\]\\]",
                RegexOption.IGNORE_CASE,
            )
            data class Pending(val from: Agent, val target: Agent, val instruction: String)
            val pending = mutableListOf<Pending>()
            val dropped = mutableListOf<String>()
            for ((agent, outcome) in outcomes) {
                if (outcome !is AgentDispatch.Result.Delivered) continue
                val reply = outcome.text.orEmpty()
                for (match in pattern.findAll(reply)) {
                    val name = match.groupValues[1].trim()
                    val instruction = match.groupValues[2].trim()
                    val candidate = _state.value.agents.firstOrNull {
                        it.name.equals(name, ignoreCase = true)
                    } ?: continue
                    when {
                        candidate.id == agent.id ->
                            dropped += "@${candidate.name} (delegasi ke diri sendiri)"
                        candidate.id in delegatedExecuted ->
                            dropped += "@${candidate.name} (sudah jalan sebagai penerima delegasi)"
                        else -> pending += Pending(agent, candidate, instruction)
                    }
                }
            }
            val groups = pending.groupBy { it.target.id }.values.toList()
            for (group in groups) {
                val candidate = group.first().target
                if (delegationBudget.getAndDecrement() <= 0) {
                    dropped += "@${candidate.name} (budget delegasi habis)"
                    continue
                }
                delegatedExecuted += candidate.id
                val unique = group.distinctBy { it.instruction.lowercase() }
                val merged = unique.joinToString("\n") {
                    "- [Dari @${it.from.name}]: ${it.instruction}"
                }
                postSystemMessage(
                    channelId,
                    "Delegasi dieksekusi v1.7.6-fix (hop ${hop + 1}): @${candidate.name} " +
                        "dari " + group.map { "@" + it.from.name }.distinct().joinToString(", ") +
                        " — ${unique.size} instruksi digabung jadi 1 eksekusi.",
                )
                workingTracker.markWaiting(candidate.id)
                refreshWaitingNames()
                val delegationTicketId = createChatTicket(
                    channelId = channelId,
                    agent = candidate,
                    prompt = merged,
                    note = "delegasi dari mandor " +
                        group.map { "@" + it.from.name }.distinct().joinToString(", ") +
                        "; hasil balik ke mandor",
                )
                dispatchAgentsParallel(
                    channelId = channelId,
                    prompt = "Delegasi eksplisit untukmu:\n$merged\n\n" +
                        "Tolong kerjakan sesuai peranmu, jawab substantif dan singkat. " +
                        "Hasilmu balik ke mandor " +
                        group.map { "@" + it.from.name }.distinct().joinToString(", ") + ".",
                    targets = listOf(candidate),
                    ticketIds = mapOf(candidate.id to delegationTicketId),
                    sequential = true,
                    hop = hop + 1,
                    batchIds = batchIds,
                    delegatedExecuted = delegatedExecuted,
                    allowFallback = false,
                    delegationBudget = delegationBudget,
                    bannerDenominator = 1,
                )
                workingTracker.clearWaiting(candidate.id)
                refreshWaitingNames()
            }
            if (dropped.isNotEmpty()) {
                postSystemMessage(
                    channelId,
                    "Delegasi tidak dieksekusi v1.7.6-fix: " +
                        dropped.distinct().joinToString(", ") + ".",
                )
            }
        }
    }

    /**
     * v1.7.2 P1: automatic in-app reschedule of a 429 agent after its
     * Retry-After window. Honest scope: the timer lives in this
     * ViewModel; if the app process dies first, the retry does not run.
     */
    private fun scheduleQuotaRetry(
        channelId: String,
        prompt: String,
        agent: Agent,
        error: String,
        ticketId: String? = null,
    ) {
        val seconds = Regex("Retry-After\\s+(\\d+)\\s*dtk").find(error)
            ?.groupValues?.get(1)?.toLongOrNull() ?: return
        if (seconds <= 0L) return
        viewModelScope.launch {
            postSystemMessage(
                channelId,
                "Jadwal ulang otomatis: ${agent.name} akan dicoba lagi setelah Retry-After " +
                    "$seconds dtk (selama aplikasi tetap hidup).",
            )
            delay(seconds * 1000L)
            workingTracker.markWaiting(agent.id)
            refreshWaitingNames()
            val semaphore = if (agent.provider.isWebBased) webViewSemaphore else apiSemaphore
            semaphore.withPermit { dispatchOneWithRetry(channelId, prompt, agent, ticketId) }
            workingTracker.clearWaiting(agent.id)
            refreshWaitingNames()
        }
    }

    private suspend fun dispatchOneWithRetry(
        channelId: String,
        prompt: String,
        agent: Agent,
        ticketId: String? = null,
        relayMode: Boolean = false,
    ): AgentDispatch.Result {
        // v1.7.6-fix: mandor/agent claims its ticket, then works it.
        if (ticketId != null) claimTicket(ticketId, agent)
        adapterFactory.ensureAdapter(agent.id)
        var outcome = agentDispatch.dispatch(agent.id, channelId, "", prompt)
        var attempt = 1
        // v1.7.1: WebView turns retry internally (ack resend guard +
        // circuit breaker); an outer retry would re-send the prompt.
        // API agents retry 503/timeout; 429 already waited Retry-After
        // inside GeminiAdapter before quota fallback.
        while (!agent.provider.isWebBased &&
            outcome is AgentDispatch.Result.Failed && attempt < 3 &&
            (outcome.error.contains("503") || outcome.error.contains("timeout"))
        ) {
            delay(1_500L * attempt)
            attempt++
            outcome = agentDispatch.dispatch(agent.id, channelId, "", prompt)
        }
        val injected = when (outcome) {
            is AgentDispatch.Result.Delivered -> outcome.injectedEntryIds
            is AgentDispatch.Result.NoAdapter -> outcome.injectedEntryIds
            is AgentDispatch.Result.Failed -> outcome.injectedEntryIds
        }
        if (injected.isNotEmpty()) {
            auditLogger.log("knowledge.injected", _state.value.currentUserId, agent.id, "agent", "entries=${injected.size}")
        }
        val now = System.currentTimeMillis()
        when (outcome) {
            is AgentDispatch.Result.Delivered -> {
                auditLogger.log("mention.dispatch", _state.value.currentUserId, agent.id, "agent", "delivered")
                agentDao.updateLastSeen(agent.id, now)
                agentDao.updateStatus(agent.id, AgentStatus.IDLE.name)
                messageDao.insert(
                    MessageEntity(
                        id = UUID.randomUUID().toString(),
                        roomId = channelId,
                        senderId = agent.id,
                        senderName = agent.name,
                        senderType = "agent",
                        // Konsultasi Carbon low 15 Des bug4: tag
                        // DELEGASI bocor di pesan mandor relay
                        // disaring dari chat (tidak dieksekusi relay).
                        body = (outcome.text ?: "(agent replied with no text)").let { t ->
                            if (relayMode) {
                                t.replace(
                                    Regex("\\[\\[\\s*DELEGASI\\s*:[^\\]]*\\]\\]", RegexOption.IGNORE_CASE),
                                    "",
                                ).trim().ifBlank { t }
                            } else t
                        },
                        createdAtMillis = now,
                    ),
                )
            }
            is AgentDispatch.Result.NoAdapter -> {
                auditLogger.log("mention.dispatch", _state.value.currentUserId, agent.id, "agent", "no_adapter")
                messageDao.insert(
                    MessageEntity(
                        id = UUID.randomUUID().toString(),
                        roomId = channelId,
                        senderId = "system",
                        senderName = "System",
                        senderType = "system",
                        body = "no_adapter — agent ${agent.name} has no working adapter",
                        createdAtMillis = now,
                    ),
                )
            }
            is AgentDispatch.Result.Failed -> {
                auditLogger.log("mention.dispatch", _state.value.currentUserId, agent.id, "agent", "failed:${outcome.error}")
                agentDao.updateLastSeen(agent.id, now)
                // v1.7.3: quota exhaustion is RATE_LIMITED, not generic
                // ERROR and never misleading IDLE, until a later success
                // or ping proves the quota window has reset.
                val failedStatus = if (outcome.error.contains("429") ||
                    outcome.error.contains("RESOURCE_EXHAUSTED")
                ) AgentStatus.RATE_LIMITED else AgentStatus.ERROR
                agentDao.updateStatus(agent.id, failedStatus.name)
                messageDao.insert(
                    MessageEntity(
                        id = UUID.randomUUID().toString(),
                        roomId = channelId,
                        senderId = "system",
                        senderName = "System",
                        senderType = "system",
                        body = "agent ${agent.name} failed: ${outcome.error}",
                        createdAtMillis = now,
                    ),
                )
            }
        }
        // v1.7.6-fix: ticket follows the real outcome. Delivered
        // goes review -> done -> stamped with durations recorded;
        // failure goes BLOCKED (expired/failed, reason + duration),
        // never a silent empty board.
        if (ticketId != null) {
            when (outcome) {
                is AgentDispatch.Result.Delivered -> {
                    transitionTicket(ticketId, TicketState.REVIEW, "balasan segar diterima")
                    if (relayMode) {
                        // v1.7.7: hasil REVIEW dikirim balik ke mandor;
                        // DONE/STAMPED hanya sesudah putusan LANJUT.
                        postSystemMessage(
                            channelId,
                            "Relay: hasil @${agent.name} [${ticketId.take(8)}] masuk REVIEW, " +
                                "dikirim balik ke mandor untuk putusan.",
                        )
                    } else {
                    transitionTicket(ticketId, TicketState.DONE, "hasil balik ke mandor/user")
                    transitionTicket(ticketId, TicketState.STAMPED, "selesai terverifikasi")
                    val t = ticketDao.byId(ticketId)
                    if (t != null && !relayMode) {
                        val secs = ((t.completedAtMillis ?: now) - t.createdAtMillis) / 1000L
                        postSystemMessage(
                            channelId,
                            "Tiket @${agent.name} [${ticketId.take(8)}] DONE -> STAMPED " +
                                "dalam ${secs} detik (open->claimed->in_progress->review->done->stamped, " +
                                "lihat tab Tasks).",
                        )
                    }
                    }
                }
                is AgentDispatch.Result.NoAdapter -> {
                    transitionTicket(ticketId, TicketState.BLOCKED, "no_adapter")
                }
                is AgentDispatch.Result.Failed -> {
                    transitionTicket(
                        ticketId, TicketState.BLOCKED,
                        "gagal/kedaluwarsa: ${outcome.error.take(160)}",
                    )
                    val t = ticketDao.byId(ticketId)
                    if (t != null) {
                        val secs = (now - t.createdAtMillis) / 1000L
                        postSystemMessage(
                            channelId,
                            "Tiket @${agent.name} [${ticketId.take(8)}] BLOCKED setelah " +
                                "${secs} detik: ${outcome.error.take(200)}",
                        )
                    }
                }
            }
        }
        workingTracker.clearWaiting(agent.id)
        refreshWaitingNames()
        return outcome
    }

    /** v1.7.6-fix: create the real OPEN ticket for a chat command. */
    private suspend fun createChatTicket(
        channelId: String,
        agent: Agent,
        prompt: String,
        note: String,
        titlePrefix: String? = null,
        extraDescription: String? = null,
    ): String {
        val now = System.currentTimeMillis()
        val ticketId = UUID.randomUUID().toString()
        ticketDao.insert(
            TicketEntity(
                id = ticketId,
                roomId = channelId,
                title = (titlePrefix ?: "@${agent.name}: ") +
                    prompt.replace("\n", " ").take(70),
                description = (extraDescription?.let { it + "\n" } ?: "") +
                    prompt.take(600) +
                    "\n[tiket] OPEN +0s $note; kedaluwarsa bila >6 menit tanpa hasil",
                state = TicketState.OPEN.name,
                assigneeId = agent.id,
                assigneeType = "agent",
                createdById = _state.value.currentUserId,
                isQueued = true,
                queuedAtMillis = now,
                createdAtMillis = now,
                updatedAtMillis = now,
            ),
        )
        auditLogger.log(
            "ticket.created", _state.value.currentUserId, ticketId, "ticket",
            "Tiket chat v1.7.6-fix untuk @${agent.name}: $note",
        )
        return ticketId
    }

    /** OPEN/BLOCKED -> CLAIMED -> IN_PROGRESS, history in description. */
    private suspend fun claimTicket(ticketId: String, agent: Agent) {
        val current = ticketDao.byId(ticketId) ?: return
        when (current.state) {
            TicketState.OPEN.name, TicketState.BLOCKED.name -> {
                transitionTicket(ticketId, TicketState.CLAIMED, "diklaim @${agent.name} (mandor/pekerja)")
                transitionTicket(ticketId, TicketState.IN_PROGRESS, "mulai kerja")
            }
            TicketState.CLAIMED.name, TicketState.REVIEW.name ->
                transitionTicket(ticketId, TicketState.IN_PROGRESS, "mulai kerja/revisi")
            else -> Unit
        }
    }

    /**
     * One legal ticket transition with elapsed duration appended to
     * the description, so claim/done/expired times are visible on
     * the board card. Illegal transitions are skipped, never forced.
     */
    private suspend fun transitionTicket(ticketId: String, to: TicketState, note: String) {
        val ticket = ticketDao.byId(ticketId) ?: return
        val from = runCatching { TicketState.valueOf(ticket.state) }.getOrNull() ?: return
        if (!TicketState.canTransition(from, to)) return
        val now = System.currentTimeMillis()
        val elapsedSecs = (now - ticket.createdAtMillis) / 1000L
        ticketDao.update(
            ticket.copy(
                state = to.name,
                isQueued = to == TicketState.OPEN || to == TicketState.CLAIMED,
                completedAtMillis = if (to == TicketState.DONE) {
                    ticket.completedAtMillis ?: now
                } else {
                    ticket.completedAtMillis
                },
                description = ticket.description +
                    "\n[tiket] $from->$to +${elapsedSecs}s $note",
                updatedAtMillis = now,
            ),
        )
        auditLogger.log(
            "ticket.transition", _state.value.currentUserId, ticketId, "ticket",
            "$from->$to +${elapsedSecs}s",
        )
    }


    // ================= v1.7.7 Relay Mandor =================
    // Sekali perintah ke mandor -> rencana TAHAP -> tiket anak
    // berurutan -> hasil REVIEW balik ke mandor -> putusan
    // LANJUT/REVISI/GAGAL -> FINAL ke Master. Metadata relay
    // disimpan di deskripsi tiket (tanpa migrasi Room, konsultasi
    // Gemini Carbon 14 Des 2026; Claude kuota habis).

    fun stopRelay() {
        relayStopRequested = true
        val induk = relayActiveIndukId
        val child = relayActiveChildId
        relayJob?.cancel()
        viewModelScope.launch {
            if (child != null) {
                transitionTicket(child, TicketState.BLOCKED, "dihentikan Master (Stop relay)")
            }
            if (induk != null) {
                transitionTicket(induk, TicketState.BLOCKED, "dihentikan Master (Stop relay)")
            }
            _state.value = _state.value.copy(
                relayRunning = false,
                relayProgress = "Relay dihentikan Master — tahap jalan BLOCKED, sesi/API agen utuh.",
                notice = "Stop relay: tahap jalan ditandai BLOCKED dihentikan Master (sesi/API utuh).",
            )
        }
    }

    private fun setRelayProgress(text: String, running: Boolean = true) {
        _state.value = _state.value.copy(relayProgress = text, relayRunning = running)
    }

    /** Tiket chat/relay lama >6 menit non-terminal -> BLOCKED. */
    private suspend fun sweepExpiredTickets(): Int {
        val now = System.currentTimeMillis()
        val all = runCatching { ticketDao.allTickets() }.getOrDefault(emptyList())
        var swept = 0
        for (t in all) {
            val nonTerminal = t.state in setOf(
                TicketState.OPEN.name, TicketState.CLAIMED.name,
                TicketState.IN_PROGRESS.name,
            )
            val isChatOrRelay = t.description.contains("[tiket]") ||
                t.description.contains("[RELAY")
            // CLAIMED/IN_PROGRESS lama apa pun = expired, jangan menggantung;
            // OPEN hanya tiket chat/relay (tugas manual Master tidak disentuh).
            val expiredKind = t.state != TicketState.OPEN.name || isChatOrRelay
            if (nonTerminal && expiredKind &&
                now - t.updatedAtMillis > 6 * 60_000L &&
                relayJob?.isActive != true
            ) {
                transitionTicket(
                    t.id, TicketState.BLOCKED,
                    "expired otomatis v1.7.7: >6 menit tanpa hasil, tidak menggantung",
                )
                swept++
            }
        }
        return swept
    }

    private fun cleanRelayText(raw: String): String = raw
        .replace(Regex("[\\u200B-\\u200D\\uFEFF]"), "")
        .replace("**", "")

    private data class RelayStage(
        val n: Int, val agent: Agent, val task: String, val doneWhen: String,
    )

    private fun parseRelayStages(raw: String, mandor: Agent): List<RelayStage> {
        val text = cleanRelayText(raw)
        val pattern = Regex(
            "\\[\\[\\s*TAHAP\\s+(\\d+)\\s*\\|\\s*@?([^\\]|]+?)\\s*\\|\\s*(.*?)\\s*\\|\\s*selesai\\s*bila\\s*:\\s*(.*?)\\s*\\]\\]",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        return pattern.findAll(text).mapNotNull { m ->
            val name = m.groupValues[2].trim().removePrefix("@")
            val agent = _state.value.agents.firstOrNull {
                it.name.equals(name, ignoreCase = true)
            } ?: return@mapNotNull null
            if (agent.id == mandor.id) return@mapNotNull null
            RelayStage(
                n = m.groupValues[1].toIntOrNull() ?: 0,
                agent = agent,
                task = m.groupValues[3].trim(),
                doneWhen = m.groupValues[4].trim(),
            )
        }.filter { it.task.isNotBlank() }
            .sortedBy { it.n }.take(8).toList()
    }

    private data class RelayDecision(val kind: String, val note: String)

    private fun parseRelayDecision(raw: String): RelayDecision? {
        val text = cleanRelayText(raw)
        val pattern = Regex(
            "\\[\\[\\s*PUTUSAN\\s*:\\s*(LANJUT|REVISI|GAGAL|RETRY|GANTI|BERHENTI)(?:\\s*\\|\\s*(.*?))?\\s*\\]\\]",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        val m = pattern.findAll(text).lastOrNull() ?: return null
        return RelayDecision(m.groupValues[1].uppercase(), m.groupValues[2].trim())
    }

    private fun parseRelayFinal(raw: String): String? {
        val text = cleanRelayText(raw)
        val pattern = Regex(
            "\\[\\[\\s*FINAL\\s*(?:[:|]\\s*)?(.*?)\\s*\\]\\]",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        pattern.findAll(text).lastOrNull()?.let {
            val body = it.groupValues[1].trim()
            if (body.isNotBlank()) return body
        }
        val idx = text.uppercase().lastIndexOf("[[FINAL")
        if (idx >= 0) {
            val tail = text.substring(idx).substringAfter("]]", "")
                .ifBlank { text.substring(idx).removePrefix("[[FINAL").trim(' ', ':', '|') }
            if (tail.isNotBlank()) return tail.trim()
        }
        return null
    }

    /** Dispatch satu agen relay, tanpa tiket baru, hasil apa adanya. */
    private suspend fun dispatchRelayAgent(
        channelId: String,
        agent: Agent,
        prompt: String,
        ticketId: String?,
    ): AgentDispatch.Result? {
        workingTracker.markWaiting(agent.id)
        refreshWaitingNames()
        val timeoutMs = if (agent.provider.isWebBased) 420_000L else 240_000L
        return try {
            kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
                val semaphore = if (agent.provider.isWebBased) webViewSemaphore else apiSemaphore
                semaphore.withPermit {
                    dispatchOneWithRetry(channelId, prompt, agent, ticketId, relayMode = true)
                }
            }
        } finally {
            workingTracker.clearWaiting(agent.id)
            refreshWaitingNames()
        }
    }

    private fun outcomeText(outcome: AgentDispatch.Result?): String? =
        (outcome as? AgentDispatch.Result.Delivered)?.text?.takeIf { it.isNotBlank() }

    private fun outcomeError(outcome: AgentDispatch.Result?): String = when (outcome) {
        null -> "timeout tahap relay (batas waktu lewat, balasan tidak terverifikasi)"
        is AgentDispatch.Result.Failed -> outcome.error
        is AgentDispatch.Result.NoAdapter -> "no_adapter"
        is AgentDispatch.Result.Delivered -> "balasan kosong"
    }

    private suspend fun runRelayMandor(
        channelId: String,
        mandor: Agent,
        userPrompt: String,
        indukId: String,
    ) {
        relayActiveIndukId = indukId
        val runId = System.currentTimeMillis()
        try {
            sweepExpiredTickets()
            claimTicket(indukId, mandor)
            setRelayProgress("Relay: @${mandor.name} menyusun rencana tahap…")
            val team = _state.value.agents.filter { it.id != mandor.id }
            val teamList = team.joinToString(", ") { "@" + it.name }
            val planPrompt = """
                Kamu mandor autopilot relay. Perintah Master: $userPrompt

                Tim yang siap (pilih hanya dari daftar ini, jangan pilih dirimu): $teamList

                Susun rencana tahap berurutan MAKS 8 tahap. Bila Master minta 1 agen saja, buat tepat 1 tahap. Jangan kerjakan tugasnya sendiri, jangan pakai format DELEGASI.
                Balas HANYA daftar tahap, satu baris per tahap, format persis:
                [[TAHAP 1 | @NamaAgen | tugas singkat konkret | selesai bila: kriteria]]
                [[TAHAP 2 | @NamaAgen | tugas singkat konkret | selesai bila: kriteria]]
                Hasil tiap tahap akan balik kepadamu untuk putusan LANJUT/REVISI/GAGAL sebelum tahap berikut jalan.
            """.trimIndent()
            var planOutcome = dispatchRelayAgent(channelId, mandor, planPrompt, null)
            var stages = outcomeText(planOutcome)?.let { parseRelayStages(it, mandor) }.orEmpty()
            if (stages.isEmpty() && !relayStopRequested) {
                postSystemMessage(
                    channelId,
                    "Relay: rencana mandor belum bisa di-parse (${outcomeError(planOutcome).take(120)}), " +
                        "mandor diminta ulang sekali dengan format contoh.",
                )
                planOutcome = dispatchRelayAgent(
                    channelId, mandor,
                    "Format rencana tadi tidak valid. Balas HANYA baris persis seperti contoh ini, " +
                        "agen hanya dari tim: $teamList\n" +
                        "[[TAHAP 1 | @NamaAgen | tugas singkat | selesai bila: kriteria]]\n" +
                        "Maks 8 tahap, tanpa teks lain. Perintah Master: $userPrompt",
                    null,
                )
                stages = outcomeText(planOutcome)?.let { parseRelayStages(it, mandor) }.orEmpty()
            }
            // Konsultasi Carbon low 15 Des bug3: batas tahap dari
            // perintah Master ditegakkan parser, bukan cuma prompt.
            // Mandor pernah membuat 4 tahap padahal diminta tepat 1.
            val requestedStages = Regex(
                "tepat\\s+(\\d+)\\s+tahap", RegexOption.IGNORE_CASE,
            ).find(userPrompt)?.groupValues?.get(1)?.toIntOrNull()
            if (requestedStages != null && stages.size > requestedStages &&
                !relayStopRequested
            ) {
                postSystemMessage(
                    channelId,
                    "Relay: rencana mandor ${stages.size} tahap melebihi batas Master " +
                        "tepat $requestedStages tahap, mandor diminta ulang sekali.",
                )
                planOutcome = dispatchRelayAgent(
                    channelId, mandor,
                    "SYSTEM ERROR: kamu membuat ${stages.size} tahap, batas Master tepat " +
                        "$requestedStages tahap. Tulis ulang HANYA $requestedStages baris " +
                        "[[TAHAP n | @NamaAgen | tugas singkat | selesai bila: kriteria]], " +
                        "agen hanya dari tim: $teamList. Perintah Master: $userPrompt",
                    null,
                )
                val reparsed = outcomeText(planOutcome)
                    ?.let { parseRelayStages(it, mandor) }.orEmpty()
                if (reparsed.isNotEmpty()) stages = reparsed.take(requestedStages)
            }
            if (stages.isEmpty()) {
                transitionTicket(indukId, TicketState.BLOCKED, "rencana mandor gagal di-parse 2x")
                postSystemMessage(
                    channelId,
                    "Relay berhenti jujur: rencana mandor gagal di-parse sesudah diminta ulang sekali " +
                        "(${outcomeError(planOutcome).take(160)}). Tidak ada rencana karangan, " +
                        "tiket induk BLOCKED.",
                )
                setRelayProgress("Relay gagal: rencana mandor tidak ter-parse, induk BLOCKED.", running = false)
                return
            }
            // Tiket anak berurutan OPEN di board.
            val childIds = mutableListOf<String>()
            for ((idx, stage) in stages.withIndex()) {
                val childId = createChatTicket(
                    channelId = channelId,
                    agent = stage.agent,
                    prompt = stage.task,
                    note = "tiket anak relay tahap ${idx + 1}/${stages.size}, induk ${indukId.take(8)}",
                    titlePrefix = "Relay tahap ${idx + 1}/${stages.size} @${stage.agent.name}: ",
                    extraDescription = "[RELAY|run:$runId|parent:$indukId|step:${idx + 1}/${stages.size}|rev:0|retry:0]\n" +
                        "selesai bila: ${stage.doneWhen}",
                )
                childIds += childId
            }
            postSystemMessage(
                channelId,
                "Relay rencana mandor ter-parse: ${stages.size} tahap — " +
                    stages.mapIndexed { i, st -> "${i + 1}. @${st.agent.name} [${childIds[i].take(8)}]" }
                        .joinToString(", ") +
                    " (tiket anak OPEN berurutan di tab Tasks).",
            )
            val stageResults = mutableListOf<String>()
            var lastResult = ""
            for ((idx, stage) in stages.withIndex()) {
                val childId = childIds[idx]
                relayActiveChildId = childId
                var currentAgent = stage.agent
                var currentTask = stage.task
                var rev = 0
                var retry = 0
                var ganti = 0
                var stageDone = false
                while (!stageDone) {
                    if (relayStopRequested) {
                        transitionTicket(childId, TicketState.BLOCKED, "dihentikan Master (Stop relay)")
                        transitionTicket(indukId, TicketState.BLOCKED, "dihentikan Master (Stop relay)")
                        setRelayProgress("Relay dihentikan Master di tahap ${idx + 1}/${stages.size}.", running = false)
                        return
                    }
                    setRelayProgress(
                        "Relay tahap ${idx + 1}/${stages.size} — @${currentAgent.name} in_progress " +
                            "(revisi $rev/2, retry $retry/1)",
                    )
                    val workerPrompt = buildString {
                        append("Tugas relay tahap ${idx + 1}/${stages.size} dari mandor @${mandor.name}: $currentTask\n")
                        append("Selesai bila: ${stage.doneWhen}\n")
                        if (lastResult.isNotBlank()) {
                            append("Hasil tahap sebelumnya: ${capForPrompt(lastResult, 3500)}\n")
                        }
                        append("Perintah Master: $userPrompt\n")
                        append("Kerjakan sesuai peranmu, jawab substantif dan konkret. ")
                        append("Jangan pakai format DELEGASI/TAHAP/PUTUSAN. Hasilmu balik ke mandor untuk dinilai.")
                    }
                    val outcome = dispatchRelayAgent(channelId, currentAgent, workerPrompt, childId)
                    val resultText = outcomeText(outcome)
                    if (resultText == null) {
                        // Gagal/expired: BLOCKED jujur, mandor putuskan.
                        val err = outcomeError(outcome)
                        val cur = ticketDao.byId(childId)
                        if (cur != null && cur.state != TicketState.BLOCKED.name) {
                            transitionTicket(childId, TicketState.BLOCKED, "gagal/expired relay: ${err.take(160)}")
                        }
                        postSystemMessage(
                            channelId,
                            "Relay tahap ${idx + 1}/${stages.size} @${currentAgent.name} BLOCKED: " +
                                "${err.take(200)} — mandor memutuskan retry/ganti/berhenti.",
                        )
                        val recovery = askMandorRecovery(
                            channelId, mandor, idx + 1, stages.size, currentAgent, err, retry, ganti, teamList,
                        ) ?: run {
                            transitionTicket(indukId, TicketState.BLOCKED, "putusan recovery mandor gagal di-parse")
                            postSystemMessage(channelId, "Relay berhenti jujur: putusan recovery mandor gagal di-parse sesudah diminta ulang sekali, induk BLOCKED.")
                            setRelayProgress("Relay berhenti di tahap ${idx + 1}/${stages.size} (BLOCKED).", running = false)
                            return
                        }
                        when (recovery.kind) {
                            "RETRY" -> if (retry < 1) {
                                retry++
                                postSystemMessage(channelId, "Putusan mandor: RETRY tahap ${idx + 1} agen sama @${currentAgent.name} (retry $retry/1).")
                                continue
                            } else {
                                transitionTicket(indukId, TicketState.BLOCKED, "retry habis, mandor minta retry lagi")
                                postSystemMessage(channelId, "Relay berhenti: retry tahap ${idx + 1} sudah habis (maks 1), induk BLOCKED.")
                                setRelayProgress("Relay berhenti tahap ${idx + 1}/${stages.size} (retry habis).", running = false)
                                return
                            }
                            "GANTI" -> {
                                val newName = recovery.note.removePrefix("@").trim()
                                    .split(" ", "|").firstOrNull()?.trim().orEmpty()
                                val newAgent = _state.value.agents.firstOrNull {
                                    it.name.equals(newName, ignoreCase = true) && it.id != mandor.id
                                }
                                if (newAgent != null && ganti < 1) {
                                    ganti++; rev = 0; currentAgent = newAgent
                                    ticketDao.byId(childId)?.let { t ->
                                        ticketDao.update(t.copy(assigneeId = newAgent.id, updatedAtMillis = System.currentTimeMillis()))
                                    }
                                    postSystemMessage(channelId, "Putusan mandor: GANTI tahap ${idx + 1} ke @${newAgent.name}.")
                                    continue
                                }
                                transitionTicket(indukId, TicketState.BLOCKED, "ganti agen tidak valid/habis: ${recovery.note.take(80)}")
                                postSystemMessage(channelId, "Relay berhenti: ganti agen tidak valid atau sudah habis, induk BLOCKED.")
                                setRelayProgress("Relay berhenti tahap ${idx + 1}/${stages.size} (ganti gagal).", running = false)
                                return
                            }
                            else -> {
                                transitionTicket(indukId, TicketState.BLOCKED, "mandor BERHENTI: ${recovery.note.take(140)}")
                                postSystemMessage(channelId, "Putusan mandor: BERHENTI tahap ${idx + 1} — ${recovery.note}. Relay berhenti, induk BLOCKED, lapor ke Master.")
                                setRelayProgress("Relay berhenti tahap ${idx + 1}/${stages.size} atas putusan mandor.", running = false)
                                return
                            }
                        }
                    }
                    // Hasil REVIEW balik ke mandor untuk putusan.
                    setRelayProgress(
                        "Relay tahap ${idx + 1}/${stages.size} — hasil @${currentAgent.name} REVIEW, " +
                            "menunggu putusan mandor @${mandor.name}",
                    )
                    val decision = askMandorDecision(
                        channelId, mandor, idx + 1, stages.size, currentAgent,
                        stage.doneWhen, resultText, rev,
                    ) ?: run {
                        transitionTicket(childId, TicketState.BLOCKED, "putusan mandor gagal di-parse 2x")
                        transitionTicket(indukId, TicketState.BLOCKED, "putusan mandor gagal di-parse 2x")
                        postSystemMessage(channelId, "Relay berhenti jujur: putusan mandor gagal di-parse sesudah diminta ulang sekali, tahap + induk BLOCKED.")
                        setRelayProgress("Relay berhenti tahap ${idx + 1}/${stages.size} (putusan tidak ter-parse).", running = false)
                        return
                    }
                    postSystemMessage(
                        channelId,
                        "Putusan mandor tahap ${idx + 1}/${stages.size}: ${decision.kind}" +
                            if (decision.note.isNotBlank()) " | ${decision.note}" else "",
                    )
                    when (decision.kind) {
                        "LANJUT" -> {
                            transitionTicket(childId, TicketState.DONE, "putusan mandor LANJUT")
                            transitionTicket(childId, TicketState.STAMPED, "tahap relay selesai")
                            stageResults += "Tahap ${idx + 1} @${currentAgent.name}: ${capForPrompt(resultText, 2000)}"
                            lastResult = resultText
                            stageDone = true
                        }
                        "REVISI" -> if (rev < 2) {
                            rev++
                            currentTask = stage.task +
                                "\nCatatan revisi mandor ($rev/2): ${decision.note}" +
                                "\nHasil sebelumnya yang harus diperbaiki: ${capForPrompt(resultText, 2500)}"
                            postSystemMessage(channelId, "Relay revisi $rev/2 tahap ${idx + 1} ke agen sama @${currentAgent.name}, hasil balik ke mandor lagi.")
                            continue
                        } else {
                            transitionTicket(childId, TicketState.BLOCKED, "revisi maks 2 habis")
                            transitionTicket(indukId, TicketState.BLOCKED, "revisi maks 2 habis tahap ${idx + 1}")
                            postSystemMessage(channelId, "Relay berhenti: revisi tahap ${idx + 1} sudah maks 2, induk BLOCKED, lapor ke Master.")
                            setRelayProgress("Relay berhenti tahap ${idx + 1}/${stages.size} (revisi habis).", running = false)
                            return
                        }
                        else -> {
                            transitionTicket(childId, TicketState.BLOCKED, "putusan mandor GAGAL: ${decision.note.take(140)}")
                            transitionTicket(indukId, TicketState.BLOCKED, "putusan mandor GAGAL tahap ${idx + 1}")
                            postSystemMessage(channelId, "Relay berhenti atas putusan mandor GAGAL tahap ${idx + 1}: ${decision.note}. Induk BLOCKED, lapor ke Master.")
                            setRelayProgress("Relay berhenti tahap ${idx + 1}/${stages.size} (putusan GAGAL).", running = false)
                            return
                        }
                    }
                }
            }
            // Semua tahap stamped -> mandor FINAL ke Master.
            setRelayProgress("Relay ${stages.size}/${stages.size} tahap stamped — mandor menyusun FINAL…")
            val finalPrompt = """
                Semua tahap relay selesai dan stamped. Hasil tiap tahap:
                ${capForPrompt(stageResults.joinToString("\n"), 5000)}
                Perintah Master: $userPrompt
                Susun hasil final untuk Master. Balas dengan format persis:
                [[FINAL | hasil final lengkap dan konkret untuk Master]]
            """.trimIndent()
            var finalOutcome = dispatchRelayAgent(channelId, mandor, finalPrompt, null)
            var finalText = outcomeText(finalOutcome)?.let { parseRelayFinal(it) }
            if (finalText == null && !relayStopRequested) {
                finalOutcome = dispatchRelayAgent(
                    channelId, mandor,
                    "Format FINAL tadi tidak valid. Balas HANYA: [[FINAL | hasil final untuk Master]] " +
                        "berdasarkan hasil tahap: ${capForPrompt(stageResults.joinToString(" ; "), 5000)}",
                    null,
                )
                finalText = outcomeText(finalOutcome)?.let { parseRelayFinal(it) }
            }
            if (finalText == null) {
                transitionTicket(indukId, TicketState.BLOCKED, "FINAL mandor gagal di-parse 2x")
                postSystemMessage(
                    channelId,
                    "Relay berhenti jujur: semua tahap stamped tetapi FINAL mandor gagal di-parse " +
                        "sesudah diminta ulang sekali (${outcomeError(finalOutcome).take(140)}), induk BLOCKED.",
                )
                setRelayProgress("Relay tahap selesai, FINAL gagal di-parse, induk BLOCKED.", running = false)
                return
            }
            postSystemMessage(channelId, "FINAL relay untuk Master dari mandor @${mandor.name}: $finalText")
            transitionTicket(indukId, TicketState.REVIEW, "FINAL mandor terkirim ke Master")
            transitionTicket(indukId, TicketState.DONE, "relay selesai")
            transitionTicket(indukId, TicketState.STAMPED, "induk relay stamped")
            postSystemMessage(
                channelId,
                "Relay Mandor selesai: ${stages.size}/${stages.size} tahap stamped, " +
                    "tiket induk [${indukId.take(8)}] STAMPED, FINAL sudah dikirim ke Master.",
            )
            setRelayProgress(
                "Relay selesai ${stages.size}/${stages.size} — FINAL terkirim ke Master, induk STAMPED.",
                running = false,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            relayActiveChildId?.let {
                transitionTicket(it, TicketState.BLOCKED, "dihentikan Master (Stop relay)")
            }
            transitionTicket(indukId, TicketState.BLOCKED, "dihentikan Master (Stop relay)")
            setRelayProgress("Relay dihentikan Master — tahap jalan BLOCKED, sesi/API utuh.", running = false)
            throw e
        } catch (e: Exception) {
            transitionTicket(indukId, TicketState.BLOCKED, "relay error: ${e.message?.take(140)}")
            postSystemMessage(channelId, "Relay berhenti jujur karena error: ${e.message?.take(200)}, induk BLOCKED.")
            setRelayProgress("Relay berhenti karena error, induk BLOCKED.", running = false)
        } finally {
            relayActiveChildId = null
            if (_state.value.relayRunning) {
                _state.value = _state.value.copy(relayRunning = false)
            }
        }
    }

    // v1.7.24: cap hasil pekerja untuk prompt WebView; penanda potong wajib
    // supaya mandor tidak salah vonis REVISI karena hasil terpotong sistem
    // (konsultasi Gemini Carbon low 16 Des 2026, tahap DevOps).
    private fun capForPrompt(text: String, maxChars: Int, keepTailChars: Int = 0): String {
        if (text.length <= maxChars) return text
        if (keepTailChars > 0 && maxChars > keepTailChars + 100) {
            val headChars = maxChars - keepTailChars
            return text.take(headChars) +
                "\n...[dipotong sistem: menampilkan $headChars awal + $keepTailChars akhir " +
                "dari total ${text.length} karakter, bagian tengah tidak ditampilkan]...\n" +
                text.takeLast(keepTailChars)
        }
        return text.take(maxChars) +
            "\n...[hasil dipotong sistem di $maxChars dari ${text.length} karakter]"
    }

    private suspend fun askMandorDecision(
        channelId: String, mandor: Agent, step: Int, total: Int,
        worker: Agent, doneWhen: String, resultText: String, rev: Int,
    ): RelayDecision? {
        val prompt = """
            Hasil tahap $step/$total dari @${worker.name} (revisi $rev/2) balik kepadamu sebagai mandor.
            Selesai bila: $doneWhen
            Hasil: ${capForPrompt(resultText, 4500, keepTailChars = 800)}
            Nilai hasil itu. Balas satu tag persis di awal, lalu satu kalimat alasan singkat sesudahnya:
            [[PUTUSAN: LANJUT]] hasil memenuhi kriteria tahap ini, atau
            [[PUTUSAN: REVISI | catatan perbaikan konkret]] perlu diperbaiki agen sama, atau
            [[PUTUSAN: GAGAL | alasan]] tidak bisa dilanjutkan.
        """.trimIndent()
        var outcome = dispatchRelayAgent(channelId, mandor, prompt, null)
        var decision = outcomeText(outcome)?.let { parseRelayDecision(it) }
        if (decision == null && !relayStopRequested) {
            outcome = dispatchRelayAgent(
                channelId, mandor,
                "Putusanmu belum terbaca sistem. Balas lagi satu tag di awal plus satu kalimat alasan: " +
                    "[[PUTUSAN: LANJUT]] hasil memenuhi kriteria, atau [[PUTUSAN: REVISI | catatan]] " +
                    "perlu diperbaiki, atau [[PUTUSAN: GAGAL | alasan]] berhenti.",
                null,
            )
            decision = outcomeText(outcome)?.let { parseRelayDecision(it) }
        }
        return decision?.takeIf { it.kind in setOf("LANJUT", "REVISI", "GAGAL") }
    }

    private suspend fun askMandorRecovery(
        channelId: String, mandor: Agent, step: Int, total: Int,
        worker: Agent, error: String, retry: Int, ganti: Int, teamList: String,
    ): RelayDecision? {
        val prompt = """
            Tahap $step/$total @${worker.name} BLOCKED gagal/expired: ${error.take(300)}
            Kamu mandor, putuskan. Retry terpakai $retry/1, ganti agen terpakai $ganti/1. Tim: $teamList
            Balas satu tag persis di awal, lalu satu kalimat alasan singkat:
            [[PUTUSAN: RETRY]] coba lagi agen sama, atau
            [[PUTUSAN: GANTI | @NamaAgen]] ganti agen pekerja, atau
            [[PUTUSAN: BERHENTI | alasan]] berhenti dan lapor ke Master.
        """.trimIndent()
        var outcome = dispatchRelayAgent(channelId, mandor, prompt, null)
        var decision = outcomeText(outcome)?.let { parseRelayDecision(it) }
        if (decision == null && !relayStopRequested) {
            outcome = dispatchRelayAgent(
                channelId, mandor,
                "Putusanmu belum terbaca sistem. Balas lagi satu tag di awal plus satu kalimat alasan: " +
                    "[[PUTUSAN: RETRY]] coba lagi, atau [[PUTUSAN: GANTI | @NamaAgen]] ganti agen, " +
                    "atau [[PUTUSAN: BERHENTI | alasan]] berhenti.",
                null,
            )
            decision = outcomeText(outcome)?.let { parseRelayDecision(it) }
        }
        return decision?.takeIf { it.kind in setOf("RETRY", "GANTI", "BERHENTI") }
    }

    private fun dispatchToAgents(roomId: String, userMessage: String, agentIds: List<String>) {
        for (agentId in agentIds) {
            viewModelScope.launch {
                val agentEntity = agentDao.byId(agentId) ?: return@launch
                setAgentWaiting(agentEntity.name, true)
                try {
                    val adapter = adapterFactory.ensureAdapter(agentId)
                    if (adapter == null) {
                        messageDao.insert(
                            MessageEntity(
                                id = UUID.randomUUID().toString(),
                                roomId = roomId,
                                senderId = "system",
                                senderName = "System",
                                senderType = "system",
                                body = "⚠️ ${agentEntity.name} (${agentEntity.provider}) belum memiliki API key. Buka tab Dashboard → tombol 'Edit / Key' pada kartu ${agentEntity.name} untuk mengisi API key.",
                                createdAtMillis = System.currentTimeMillis(),
                            ),
                        )
                        return@launch
                    }

                    agentDao.updateStatus(agentId, AgentStatus.WORKING.name)
                    val recentHistory = messageDao.recentForRoomOnce(roomId, 6)
                        .reversed()
                        .joinToString("\n") { "${it.senderName}: ${it.body.take(220)}" }
                    val kb = knowledgeDao.readableForRoom(roomId)
                        .take(2)
                        .joinToString("\n") { "- ${it.title}: ${it.bodyMd.take(180)}" }

                    val fullPrompt = buildString {
                        if (kb.isNotBlank()) {
                            appendLine("Shared Workspace Knowledge:\n$kb\n")
                        }
                        if (recentHistory.isNotBlank()) {
                            appendLine("Recent Channel Context:\n$recentHistory\n")
                        }
                        append("Latest Message to reply to: $userMessage")
                    }

                    val result = adapter.sendMessage(fullPrompt)
                    val now = System.currentTimeMillis()
                    if (result.ok) {
                        agentDao.updateLastSeen(agentId, now)
                        agentDao.updateStatus(agentId, AgentStatus.IDLE.name)
                        val replyText = result.replyText?.trim().orEmpty().ifEmpty { "(Empty response)" }
                        messageDao.insert(
                            MessageEntity(
                                id = UUID.randomUUID().toString(),
                                roomId = roomId,
                                senderId = agentId,
                                senderName = agentEntity.name,
                                senderType = "agent",
                                body = replyText,
                                createdAtMillis = now,
                            ),
                        )
                        auditLogger.log("chat.reply", agentId, roomId, "room", "${agentEntity.name} membalas pesan di channel (${result.tokensIn + result.tokensOut} token)")
                    } else {
                        agentDao.updateStatus(agentId, AgentStatus.ERROR.name)
                        messageDao.insert(
                            MessageEntity(
                                id = UUID.randomUUID().toString(),
                                roomId = roomId,
                                senderId = "system",
                                senderName = "System",
                                senderType = "system",
                                body = "❌ ${agentEntity.name} gagal merespons (${result.error ?: "adapter_error"}). Periksa API key / koneksi.",
                                createdAtMillis = now,
                            ),
                        )
                        auditLogger.log("chat.error", agentId, roomId, "room", "${agentEntity.name} error saat membalas: ${result.error ?: "adapter_error"}")
                    }
                } finally {
                    setAgentWaiting(agentEntity.name, false)
                }
            }
        }
    }

    private fun setAgentWaiting(agentName: String, waiting: Boolean) {
        val current = _state.value.waitingAgentNames
        val updated = if (waiting) {
            (current + agentName).distinct()
        } else {
            current - agentName
        }
        _state.value = _state.value.copy(waitingAgentNames = updated)
    }

    fun sendBroadcast(body: String, recipientIds: List<String>) {
        val channelId = _state.value.selectedChannelId ?: run {
            _state.value = _state.value.copy(error = AppLanguage.t("Pilih atau buat channel terlebih dahulu", "Pick or create a channel first"))
            return
        }
        val channel = _state.value.channels.firstOrNull { it.id == channelId }
        if (channel?.isDm == true) {
            _state.value = _state.value.copy(error = AppLanguage.t("Broadcast dinonaktifkan di ruang DM", "Broadcast is disabled in DM rooms"))
            return
        }
        viewModelScope.launch {
            val waitingNames = _state.value.agents.filter { it.id in recipientIds }.map { it.name }
            waitingNames.forEach { setAgentWaiting(it, true) }
            try {
                messageDao.insert(
                    MessageEntity(
                        id = UUID.randomUUID().toString(),
                        roomId = channelId,
                        senderId = _state.value.currentUserId,
                        senderName = "You (Broadcast)",
                        senderType = "human",
                        body = "📢 $body",
                        createdAtMillis = System.currentTimeMillis(),
                    ),
                )
                val report = broadcastUseCase(
                    roomId = channelId,
                    senderId = _state.value.currentUserId,
                    senderRole = _state.value.currentRole,
                    body = body,
                    recipientAgentIds = recipientIds,
                )
                _state.value = _state.value.copy(broadcastReport = report, error = null)
            } catch (e: Exception) {
                _state.value = _state.value.copy(error = e.message ?: AppLanguage.t("Broadcast gagal", "Broadcast failed"))
            } finally {
                waitingNames.forEach { setAgentWaiting(it, false) }
            }
        }
    }

    fun ackMessage(messageId: String) {
        viewModelScope.launch {
            messageDao.insertAck(
                MessageAckEntity(
                    messageId = messageId,
                    ackerId = _state.value.currentUserId.ifBlank { SeedDataInitializer.OWNER_USER_ID },
                    ackedAtMillis = System.currentTimeMillis(),
                ),
            )
        }
    }

    /** Create a ticket directly from the Task Board. */
    fun createTicket(title: String, description: String, assigneeAgentId: String?) {
        val channelId = _state.value.selectedChannelId ?: run {
            _state.value = _state.value.copy(error = AppLanguage.t("Belum ada channel — buat channel dulu", "No channel yet — create a channel first"))
            return
        }
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val stateName = if (assigneeAgentId != null) TicketState.CLAIMED.name else TicketState.OPEN.name
            val ticketId = UUID.randomUUID().toString()
            ticketDao.insert(
                TicketEntity(
                    id = ticketId,
                    roomId = channelId,
                    title = cleanTitle,
                    description = description.trim(),
                    state = stateName,
                    assigneeId = assigneeAgentId,
                    assigneeType = if (assigneeAgentId != null) "agent" else null,
                    createdById = _state.value.currentUserId,
                    createdAtMillis = now,
                    updatedAtMillis = now,
                ),
            )
            auditLogger.log("ticket.created", _state.value.currentUserId, ticketId, "ticket", "Tiket baru dibuat di Task Board: '${cleanTitle.take(50)}'")
        }
    }

    /**
     * Task Board move (drag or button). The state machine is the guard:
     * illegal transitions are rejected here, never applied. Moving to
     * DONE stamps completedAtMillis (v1.2 item 7); every move is audited.
          * Task Board state transition (enforced strictly via TicketState.canTransition).
 */
    fun moveTicket(ticket: TicketEntity, to: TicketState) {
        val from = runCatching { TicketState.valueOf(ticket.state) }.getOrNull() ?: return
        if (!TicketState.canTransition(from, to)) {
            _state.value = _state.value.copy(error = AppLanguage.t("Tidak bisa memindahkan ${ticket.title}: $from -> $to tidak diizinkan", "Cannot move ${ticket.title}: $from -> $to is not allowed"))
            return
        }
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val updated = ticket.copy(
                state = to.name,
                completedAtMillis = if (to == TicketState.DONE) ticket.completedAtMillis ?: now else ticket.completedAtMillis,
                updatedAtMillis = now,
            )
            ticketDao.update(updated)
            auditLogger.log("ticket.transition", _state.value.currentUserId, ticket.id, "ticket", "$from->$to")
            _state.value = _state.value.copy(error = null)
        }
    }

    /** Enqueue an IN_PROGRESS or REVIEW ticket into the FIFO AI QueueWorker (delegates to [queueTicket] so SafetyRules always apply). */
    fun queueTicketToAi(@Suppress("UNUSED_PARAMETER") context: Context, ticketEntity: TicketEntity) {
        queueTicket(ticketEntity)
    }

    suspend fun isDelegatedApprover(ticketId: String, userId: String): Boolean =
        approverDao.forTicket(ticketId).any { it.approverId == userId } ||
            approverDao.forRoom(_state.value.selectedChannelId ?: "").any { it.userOrAgentId == userId }

    /** Approval policy for the current user (4-eyes, docs/04 §2.3). */
    private suspend fun approvalPolicy(): ApprovalPolicy {
        val room = _state.value.selectedChannelId?.let { roomDao.byId(it) }
        val self = agentDao.byId(_state.value.currentUserId)?.canSelfApprove ?: false
        return ApprovalPolicy(
            roomRequiresApproval = room?.requireApproval ?: true,
            roomAllowsSelfApprove = false,
            approverCanSelfApprove = self,
        )
    }

    /** May the current user approve tickets at all (role or delegation)? */
    private suspend fun mayApprove(ticketId: String): Boolean {
        val role = _state.value.currentRole
        if (role == Role.ADMIN || role == Role.MODERATOR || role == Role.REVIEWER) return true
        return isDelegatedApprover(ticketId, _state.value.currentUserId)
    }

    /**
     * Approve a REVIEW ticket -> DONE (v1.2 item 6). Gated by role /
     * delegation + the 4-eyes rule; the decision + note are audited and
     * the completion timestamp is stamped. Reject sends it back to
     * IN_PROGRESS for rework.
     */
    fun approveTicket(ticket: TicketEntity, note: String = "") {
        viewModelScope.launch {
            val from = runCatching { TicketState.valueOf(ticket.state) }.getOrNull()
            if (from != TicketState.REVIEW) {
                _state.value = _state.value.copy(error = AppLanguage.t("Hanya tiket REVIEW yang bisa disetujui", "Only REVIEW tickets can be approved"))
                return@launch
            }
            if (!mayApprove(ticket.id)) {
                _state.value = _state.value.copy(error = AppLanguage.t("Anda tidak bisa menyetujui tiket ini", "You cannot approve this ticket"))
                return@launch
            }
            if (!queueUseCase.canApproveTransition(ticket.toDomainTicket(), _state.value.currentUserId, approvalPolicy())) {
                _state.value = _state.value.copy(error = AppLanguage.t("Aturan 4 mata: tidak bisa menyetujui tiket sendiri (self-approve mati)", "4-eyes rule: cannot approve your own ticket (self-approve is off)"))
                return@launch
            }
            val now = System.currentTimeMillis()
            ticketDao.update(
                ticket.copy(
                    state = TicketState.DONE.name,
                    completedAtMillis = ticket.completedAtMillis ?: now,
                    isQueued = false,
                    updatedAtMillis = now,
                ),
            )
            auditLogger.log("ticket.approved", _state.value.currentUserId, ticket.id, "ticket", note.take(140))
            _state.value = _state.value.copy(error = null, notice = AppLanguage.t("Tiket disetujui: ${ticket.title}", "Ticket approved: ${ticket.title}"))
        }
    }

    fun rejectTicket(ticket: TicketEntity, note: String = "") {
        viewModelScope.launch {
            val from = runCatching { TicketState.valueOf(ticket.state) }.getOrNull()
            if (from != TicketState.REVIEW) {
                _state.value = _state.value.copy(error = AppLanguage.t("Hanya tiket REVIEW yang bisa ditolak", "Only REVIEW tickets can be rejected"))
                return@launch
            }
            if (!mayApprove(ticket.id)) {
                _state.value = _state.value.copy(error = AppLanguage.t("Anda tidak bisa menolak tiket ini", "You cannot reject this ticket"))
                return@launch
            }
            val now = System.currentTimeMillis()
            ticketDao.update(ticket.copy(state = TicketState.IN_PROGRESS.name, updatedAtMillis = now))
            auditLogger.log("ticket.rejected", _state.value.currentUserId, ticket.id, "ticket", note.take(140))
            _state.value = _state.value.copy(error = null, notice = AppLanguage.t("Tiket dikembalikan untuk diperbaiki: ${ticket.title}", "Ticket sent back for rework: ${ticket.title}"))
        }
    }

    /**
     * Queue a REVIEW / IN_PROGRESS ticket for the FIFO worker (v1.2
     * item 2). Approval-gated via TicketQueueUseCase.canQueue; Queued
     * is a flag on the ticket, never a new state.
     */
    fun queueTicket(ticket: TicketEntity) {
        viewModelScope.launch {
            // Enterprise safety: danger keywords ALWAYS need manual approval.
            val danger = SafetyRules.dangerHit(
                "${ticket.title} ${ticket.description}",
                EnterprisePrefs.dangerKeywords(dataStore),
            )
            if (danger != null && !mayApprove(ticket.id)) {
                auditLogger.log("auto_approve.blocked_danger", _state.value.currentUserId, ticket.id, "ticket", "keyword=$danger")
                _state.value = _state.value.copy(error = AppLanguage.t(
                    "Kata bahaya '$danger' — wajib approval manual manusia.",
                    "Danger keyword '$danger' — human manual approval required.",
                ))
                return@launch
            }
            val autoApprove = EnterprisePrefs.autoApprove(dataStore) && danger == null
            if (autoApprove) {
                auditLogger.log("auto_approve.approved", "system", ticket.id, "ticket", "low-risk auto-approved")
            }
            val domain = ticket.toDomainTicket()
            val isApproved = autoApprove || (domain.state == TicketState.REVIEW &&
                (mayApprove(ticket.id)))
            val isDelegated = isDelegatedApprover(ticket.id, _state.value.currentUserId)
            val result = queueUseCase.canQueue(
                domain, approvalPolicy(), isApproved, isDelegated, System.currentTimeMillis(),
            )
            when (result) {
                is TicketQueueUseCase.QueueResult.Rejected -> {
                    _state.value = _state.value.copy(error = AppLanguage.t("Tidak bisa antre: ${result.reason}", "Cannot queue: ${result.reason}"))
                }
                is TicketQueueUseCase.QueueResult.Queued -> {
                    ticketDao.update(
                        ticket.copy(
                            isQueued = true,
                            queuedAtMillis = result.ticket.queuedAtMillis,
                            updatedAtMillis = System.currentTimeMillis(),
                        ),
                    )
                    jobQueueDao.insert(
                        JobQueueEntity(
                            id = result.job.id,
                            ticketId = result.job.ticketId,
                            attempts = result.job.attempts,
                            maxAttempts = result.job.maxAttempts,
                            status = result.job.status.name,
                            nextRetryAtMillis = result.job.nextRetryAtMillis,
                            lastError = result.job.lastError,
                            createdAtMillis = result.job.createdAtMillis,
                            updatedAtMillis = result.job.updatedAtMillis,
                        ),
                    )
                    auditLogger.log("ticket.queued", _state.value.currentUserId, ticket.id, "ticket", "job=${result.job.id}")
                    _state.value = _state.value.copy(error = null, notice = AppLanguage.t("Tiket masuk antrean: ${ticket.title}", "Ticket queued: ${ticket.title}"))
                    QueueWorker.enqueueNow(appContext)
                }
            }
        }
    }

    /** Approver delegation (v1.2 item 2): Admin/Moderator only, audited. */
    fun loadApprovers(ticketId: String, roomId: String) {
        viewModelScope.launch {
            val freshTicket = approverDao.forTicket(ticketId)
            val freshRoom = approverDao.forRoom(roomId)
            // Merge, don't replace: the Task Board keeps approvers for
            // every ticket in the room (Approve-button visibility).
            val mergedTicket = (_state.value.ticketApprovers.filter { it.ticketId != ticketId } + freshTicket)
                .distinctBy { it.ticketId to it.approverId }
            _state.value = _state.value.copy(
                ticketApprovers = mergedTicket,
                roomApprovers = freshRoom,
            )
        }
    }

    fun grantApprover(ticketId: String, approverId: String) {
        if (_state.value.currentRole != Role.ADMIN && _state.value.currentRole != Role.MODERATOR) {
            _state.value = _state.value.copy(error = AppLanguage.t("Hanya Admin/Moderator yang bisa memberi approver", "Only Admin/Moderator can grant approvers"))
            return
        }
        viewModelScope.launch {
            approverDao.grant(
                TicketApproverEntity(
                    ticketId = ticketId,
                    approverId = approverId,
                    grantedById = _state.value.currentUserId,
                    grantedAtMillis = System.currentTimeMillis(),
                ),
            )
            auditLogger.log("approver.granted", _state.value.currentUserId, ticketId, "ticket", "approver=$approverId")
            loadApprovers(ticketId, _state.value.selectedChannelId ?: "")
        }
    }

    fun revokeApprover(ticketId: String, approverId: String) {
        if (_state.value.currentRole != Role.ADMIN && _state.value.currentRole != Role.MODERATOR) {
            _state.value = _state.value.copy(error = AppLanguage.t("Hanya Admin/Moderator yang bisa mencabut approver", "Only Admin/Moderator can revoke approvers"))
            return
        }
        viewModelScope.launch {
            approverDao.revoke(ticketId, approverId)
            auditLogger.log("approver.revoked", _state.value.currentUserId, ticketId, "ticket", "approver=$approverId")
            loadApprovers(ticketId, _state.value.selectedChannelId ?: "")
        }
    }

    fun grantRoomApprover(roomId: String, userOrAgentId: String, scope: String = "ticket") {
        if (_state.value.currentRole != Role.ADMIN && _state.value.currentRole != Role.MODERATOR) {
            _state.value = _state.value.copy(error = AppLanguage.t("Hanya Admin/Moderator yang bisa memberi approver", "Only Admin/Moderator can grant approvers"))
            return
        }
        viewModelScope.launch {
            approverDao.grantRoom(
                RoomApproverEntity(
                    roomId = roomId,
                    userOrAgentId = userOrAgentId,
                    scope = scope,
                    grantedById = _state.value.currentUserId,
                    grantedAtMillis = System.currentTimeMillis(),
                ),
            )
            auditLogger.log("approver.granted", _state.value.currentUserId, roomId, "room", "approver=$userOrAgentId scope=$scope")
            _state.value = _state.value.copy(roomApprovers = approverDao.forRoom(roomId))
        }
    }

    fun revokeRoomApprover(roomId: String, userOrAgentId: String) {
        if (_state.value.currentRole != Role.ADMIN && _state.value.currentRole != Role.MODERATOR) {
            _state.value = _state.value.copy(error = AppLanguage.t("Hanya Admin/Moderator yang bisa mencabut approver", "Only Admin/Moderator can revoke approvers"))
            return
        }
        viewModelScope.launch {
            approverDao.revokeRoom(roomId, userOrAgentId)
            auditLogger.log("approver.revoked", _state.value.currentUserId, roomId, "room", "approver=$userOrAgentId")
            _state.value = _state.value.copy(roomApprovers = approverDao.forRoom(roomId))
        }
    }

    fun clearNotice() {
        _state.value = _state.value.copy(notice = null)
    }

    /**
     * Smart Switch (v1.2 item 6): pick the agent with the most
     * remaining quota (SmartSwitchUseCase rule) and @-mention it in
     * the composer, so the next message is dispatched to that agent
     * via the normal @mention path. When no agent has quota data,
     * the notice says so instead of picking one at random.
     */
    fun smartSwitch() {
        when (val pick = SmartSwitchUseCase.pickBest(_state.value.agents)) {
            is SmartSwitchUseCase.Pick.AgentPick -> {
                val remaining = pick.remaining?.let { "$it quota left" } ?: "unlimited quota"
                _state.value = _state.value.copy(
                    smartSwitchMention = pick.agent.name,
                    notice = "Smart Switch: @${pick.agent.name} ($remaining)",
                )
            }
            is SmartSwitchUseCase.Pick.NoQuotaData -> {
                _state.value = _state.value.copy(
                    smartSwitchMention = null,
                    notice = AppLanguage.t("Smart Switch: tidak ada agen dengan data kuota — tidak bisa memilih", "Smart Switch: no agent has quota data — cannot pick"),
                )
            }
        }
    }

    /**
     * v1.6 Best-Quota Handoff / Continue (muse-switcher concept):
     * pick the best-quota agent and prefill the composer with the last
     * messages as context, so work continues there without retyping.
     */
    fun bestQuotaHandoff() {
        when (val pick = SmartSwitchUseCase.pickBest(_state.value.agents)) {
            is SmartSwitchUseCase.Pick.AgentPick -> {
                val recent = _state.value.messages.takeLast(8)
                val context = recent.joinToString("\n") { "- ${it.senderName}: ${it.body.take(300)}" }
                val prefill = "@${pick.agent.name} " + AppLanguage.t(
                    "lanjutkan konteks percakapan ini:\n$context\n\nLanjutkan dari sini:",
                    "continue this conversation context:\n$context\n\nContinue from here:",
                )
                _state.value = _state.value.copy(
                    handoffPrefill = prefill,
                    notice = AppLanguage.t(
                        "↪ Handoff ke @${pick.agent.name} (kuota terbaik) — konteks ${recent.size} pesan terakhir sudah diisi, tinggal kirim",
                        "↪ Handoff to @${pick.agent.name} (best quota) — last ${recent.size} messages prefilled, just send",
                    ),
                )
            }
            is SmartSwitchUseCase.Pick.NoQuotaData -> {
                _state.value = _state.value.copy(
                    notice = AppLanguage.t("Handoff: tidak ada agen dengan data kuota", "Handoff: no agent has quota data"),
                )
            }
        }
    }

    fun clearHandoffPrefill() {
        _state.value = _state.value.copy(handoffPrefill = null)
    }

    fun clearSmartSwitchMention() {
        _state.value = _state.value.copy(smartSwitchMention = null)
    }

    private fun TicketEntity.toDomainTicket(): Ticket = Ticket(
        id = id,
        roomId = roomId,
        title = title,
        description = description,
        state = runCatching { TicketState.valueOf(state) }.getOrDefault(TicketState.OPEN),
        assigneeId = assigneeId,
        assigneeType = assigneeType,
        createdById = createdById,
        isQueued = isQueued,
        queuedAtMillis = queuedAtMillis,
        completedAtMillis = completedAtMillis,
        createdAtMillis = createdAtMillis,
        updatedAtMillis = updatedAtMillis,
    )

    private fun MessageEntity.toChatMessage(): ChatMessage = ChatMessage(
        id = id,
        roomId = roomId,
        senderId = senderId,
        senderName = senderName,
        senderType = senderType,
        body = body,
        createdAtMillis = createdAtMillis,
    )
    private fun MessageEntity.toChatMessage(
        byId: Map<String, MessageEntity>,
        acks: List<String>,
        memberMap: Map<String, MentionParser.RoomMember>,
    ): ChatMessage {
        val quoted = replyToId?.let { qId ->
            byId[qId]?.let { parent ->
                QuotedMessage(
                    messageId = parent.id,
                    authorName = parent.senderName,
                    text = parent.body,
                )
            }
        }
        val mentions = mentionTargetIds
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { targetId ->
                val m = memberMap[targetId]
                if (m != null) {
                    MentionTarget(kind = m.kind, targetId = m.id, displayName = m.name, role = m.role)
                } else {
                    MentionTarget(kind = MentionKind.CHANNEL, targetId = targetId, displayName = targetId)
                }
            }
        return ChatMessage(
            id = id,
            roomId = roomId,
            senderId = senderId,
            senderName = senderName,
            senderType = senderType,
            body = body,
            replyTo = quoted,
            mentions = mentions,
            attachments = deserializeAttachments(attachmentsJson),
            createdAtMillis = createdAtMillis,
            acknowledgedBy = acks,
        )
    }

    private fun serializeAttachments(items: List<ComposerAttachment>): String {
        if (items.isEmpty()) return ""
        val arr = JSONArray()
        items.forEach { att ->
            arr.put(
                JSONObject()
                    .put("kind", att.kind.name)
                    .put("ref", att.ref ?: "")
                    .put("displayName", att.displayName ?: "")
                    .put("sizeBytes", att.sizeBytes ?: -1L),
            )
        }
        return arr.toString()
    }

    private fun deserializeAttachments(raw: String): List<ComposerAttachment> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val kind = runCatching { AttachmentKind.valueOf(obj.optString("kind")) }.getOrNull() ?: continue
                    val size = obj.optLong("sizeBytes", -1L).takeIf { it >= 0L }
                    add(
                        ComposerAttachment(
                            kind = kind,
                            ref = obj.optString("ref").ifBlank { null },
                            displayName = obj.optString("displayName").ifBlank { null },
                            sizeBytes = size,
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }
}
