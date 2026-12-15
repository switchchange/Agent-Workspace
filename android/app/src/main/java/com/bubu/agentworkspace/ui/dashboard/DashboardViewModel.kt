package com.bubu.agentworkspace.ui.dashboard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bubu.agentworkspace.ai.adapter.AdapterFactory
import com.bubu.agentworkspace.ai.adapter.UsageRecorder
import com.bubu.agentworkspace.ai.webview.WebViewSessionManager
import com.bubu.agentworkspace.data.local.SeedDataInitializer
import com.bubu.agentworkspace.data.local.dao.AgentDao
import com.bubu.agentworkspace.data.local.dao.AuditLogDao
import com.bubu.agentworkspace.data.local.dao.TicketDao
import com.bubu.agentworkspace.data.local.entity.AgentEntity
import com.bubu.agentworkspace.data.local.entity.AuditLogEntity
import com.bubu.agentworkspace.di.AdapterRegistry
import com.bubu.agentworkspace.domain.model.Agent
import com.bubu.agentworkspace.domain.model.AgentStatus
import com.bubu.agentworkspace.domain.model.BroadcastDeliveryReport
import com.bubu.agentworkspace.domain.model.Provider
import com.bubu.agentworkspace.domain.model.Role
import com.bubu.agentworkspace.domain.model.WebSessionStatus
import com.bubu.agentworkspace.domain.usecase.BroadcastUseCase
import com.bubu.agentworkspace.domain.usecase.SmartSwitchUseCase
import com.bubu.agentworkspace.domain.usecase.WorkingTracker
import com.bubu.agentworkspace.security.ApiKeyStore
import com.bubu.agentworkspace.ui.settings.AppLanguage
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Agent Management Dashboard (spec §4A). Max 20 agent slots (v1.2.1, Master 11 Des 2026). */
@HiltViewModel
class DashboardViewModel @Inject constructor(
    private val agentDao: AgentDao,
    private val ticketDao: TicketDao,
    private val auditLogDao: AuditLogDao,
    private val apiKeyStore: ApiKeyStore,
    private val adapterRegistry: AdapterRegistry,
    private val usageRecorder: UsageRecorder,
    workingTracker: WorkingTracker,
    private val adapterFactory: AdapterFactory,
    private val broadcastUseCase: BroadcastUseCase,
    private val seedDataInitializer: SeedDataInitializer,
    val webViewSessionManager: WebViewSessionManager,
) : ViewModel() {

    companion object {
        const val MAX_AGENTS = 20
    }

    /** Agents from Room, mapped to domain model with live Keystore key & WebView session state. */
    val agents: StateFlow<List<Agent>> = combine(
        agentDao.allAgents(),
        webViewSessionManager.sessions,
    ) { entities, webSessions ->
        entities.map { entity ->
            val session = webSessions[entity.id] ?: webViewSessionManager.sessionFor(entity.id, entity.webhookUrl)
            entity.toDomainAgent(
                hasKey = apiKeyStore.hasApiKey(entity.id),
                webStatus = session.effectiveStatus,
                webPaused = session.isPaused,
            )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Agent ids currently inside an adapter call (v1.2 item 8: Working badge). */
    val workingAgentIds: StateFlow<Set<String>> = workingTracker.working

    private val _pendingCount = MutableStateFlow(0)
    val pendingCount: StateFlow<Int> = _pendingCount.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()
    // v1.7.6: ping result in its own dialog state so it is visible
    // even when the dashboard is scrolled to a bottom agent card
    // (the old top-of-list message was invisible there).
    private val _pingMessage = MutableStateFlow<String?>(null)
    val pingMessage: StateFlow<String?> = _pingMessage.asStateFlow()
    fun clearPingMessage() { _pingMessage.value = null }
    private val pingInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private val _webLoginTarget = MutableStateFlow<Agent?>(null)
    val webLoginTarget: StateFlow<Agent?> = _webLoginTarget.asStateFlow()

    private val _smartPickId = MutableStateFlow<String?>(null)
    val smartPickId: StateFlow<String?> = _smartPickId.asStateFlow()

    fun smartSwitch() {
        when (val pick = SmartSwitchUseCase.pickBest(agents.value)) {
            is SmartSwitchUseCase.Pick.AgentPick -> {
                _smartPickId.value = pick.agent.id
                _message.value = if (pick.remaining == null) {
                    AppLanguage.t("Smart Switch: ${pick.agent.name} (kuota tak terbatas)", "Smart Switch: ${pick.agent.name} (unlimited quota)")
                } else {
                    AppLanguage.t("Smart Switch: ${pick.agent.name} (sisa kuota ${pick.remaining})", "Smart Switch: ${pick.agent.name} (${pick.remaining} quota left)")
                }
            }
            is SmartSwitchUseCase.Pick.NoQuotaData -> {
                _smartPickId.value = null
                _message.value = AppLanguage.t("Smart Switch: tidak ada agen dengan data kuota — tidak bisa memilih", "Smart Switch: no agent has quota data — cannot pick")
            }
        }
    }

    private val _broadcastReport = MutableStateFlow<BroadcastDeliveryReport?>(null)
    val broadcastReport: StateFlow<BroadcastDeliveryReport?> = _broadcastReport.asStateFlow()

    init {
        viewModelScope.launch {
            seedDataInitializer.ensureSeededOnce()
            adapterFactory.restoreAll()
            _pendingCount.value = ticketDao.pendingCount()
        }
    }

    /** Global refresh: re-read pending tasks and re-sync adapters. */
    fun refresh() {
        viewModelScope.launch {
            adapterFactory.restoreAll()
            _pendingCount.value = ticketDao.pendingCount()
            _message.value = AppLanguage.t("Disegarkan", "Refreshed")
        }
    }

    fun togglePin(agent: Agent) {
        viewModelScope.launch {
            agentDao.updatePinTags(agent.id, !agent.isPinned, agent.tagsCsv)
            _message.value = AppLanguage.t(
                if (!agent.isPinned) "📌 ${agent.name} disematkan di atas" else "📌 Sematan ${agent.name} dilepas",
                if (!agent.isPinned) "📌 ${agent.name} pinned to top" else "📌 ${agent.name} unpinned",
            )
        }
    }

    fun setTags(agent: Agent, tagsCsv: String) {
        viewModelScope.launch {
            val clean = tagsCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(", ")
            agentDao.updatePinTags(agent.id, agent.isPinned, clean)
            _message.value = AppLanguage.t("Tag ${agent.name}: ${clean.ifBlank { "—" }}", "Tags for ${agent.name}: ${clean.ifBlank { "—" }}")
        }
    }

    fun clearMessage() {
        _message.value = null
    }

    fun clearBroadcastReport() {
        _broadcastReport.value = null
    }

    fun openWebLogin(agent: Agent) {
        _webLoginTarget.value = agent
    }

    fun dismissWebLogin() {
        _webLoginTarget.value = null
    }

    fun saveWebLogin(agent: Agent, currentLoadedUrl: String?) {
        viewModelScope.launch {
            val targetUrl = webViewSessionManager.normalizeUrl(agent.webhookUrl)
            val hadCookies = webViewSessionManager.completeInteractiveLogin(
                agentId = agent.id,
                targetUrl = targetUrl,
                currentLoadedUrl = currentLoadedUrl,
            )
            val now = System.currentTimeMillis()
            agentDao.updateStatus(agent.id, AgentStatus.IDLE.name)
            agentDao.updateLastSeen(agent.id, now)
            agentDao.byId(agent.id)?.let { adapterFactory.registerForEntity(it) }
            recordAudit(
                agent.id,
                agent.name,
                "agent.web_login",
                "Sesi WebView terisolasi ${agent.name} disimpan (cookies=${if (hadCookies) "yes" else "storage"})",
            )
            _webLoginTarget.value = null
            _message.value = AppLanguage.t(
                "✅ Sesi Web ${agent.name} aktif & terisolasi (Logged In)",
                "✅ Web session for ${agent.name} saved & isolated (Logged In)",
            )
        }
    }

    fun toggleWebPause(agent: Agent) {
        viewModelScope.launch {
            val nextPaused = !agent.isWebPaused
            webViewSessionManager.setPaused(agent.id, nextPaused)
            recordAudit(
                agent.id,
                agent.name,
                if (nextPaused) "agent.web_paused" else "agent.web_resumed",
                if (nextPaused) "Adapter WebView ${agent.name} dijeda" else "Adapter WebView ${agent.name} dilanjutkan",
            )
            _message.value = if (nextPaused) {
                AppLanguage.t("⏸ Adapter Web ${agent.name} dijeda", "⏸ Web adapter for ${agent.name} paused")
            } else {
                AppLanguage.t("▶️ Adapter Web ${agent.name} dilanjutkan", "▶️ Web adapter for ${agent.name} resumed")
            }
        }
    }

    fun defaultModelFor(provider: Provider): String = adapterFactory.defaultModelFor(provider)

    /** Register a new AI agent across Text LLM, WebView Automation, or Media AI providers. */
    fun addAgent(
        name: String,
        emailOrId: String,
        provider: Provider,
        apiKey: String = "",
        rolePrompt: String = "",
        modelName: String = "",
        proxyUrl: String = "",
        webhookUrl: String = "",
        isModerator: Boolean = false,
        canSelfApprove: Boolean = false,
        openLoginNow: Boolean = false,
    ) {
        val trimmedName = name.trim()
        val trimmedId = emailOrId.trim()
        if (trimmedName.isEmpty() || trimmedId.isEmpty()) {
            _message.value = AppLanguage.t("Nama dan email / ID wajib diisi", "Name and email / ID are required")
            return
        }
        viewModelScope.launch {
            if (agentDao.allAgentsOnce().size >= MAX_AGENTS) {
                _message.value = AppLanguage.t("Batas agen tercapai ($MAX_AGENTS/$MAX_AGENTS) — edit atau hapus agen yang ada", "Agent limit reached ($MAX_AGENTS/$MAX_AGENTS) — edit or delete an existing agent")
                return@launch
            }
            val agentId = UUID.randomUUID().toString()
            val cleanKey = apiKey.trim()
            val isWeb = provider.isWebBased
            val hasValidKey = !isWeb && cleanKey.isNotEmpty() && apiKeyStore.saveApiKey(agentId, cleanKey)
            val effectiveWebhook = when {
                isWeb -> webViewSessionManager.normalizeUrl(webhookUrl)
                else -> webhookUrl.trim().ifEmpty { null }
            }
            val entity = AgentEntity(
                id = agentId,
                name = trimmedName,
                emailOrId = trimmedId,
                provider = provider.name,
                status = if (hasValidKey) AgentStatus.IDLE.name else AgentStatus.OFFLINE.name,
                lastSeenAtMillis = if (hasValidKey) System.currentTimeMillis() else null,
                canSelfApprove = canSelfApprove,
                webhookUrl = effectiveWebhook,
                rolePrompt = rolePrompt.trim(),
                modelName = modelName.trim(),
                proxyUrl = proxyUrl.trim().ifEmpty { null },
                isModerator = isModerator,
            )
            agentDao.insert(entity)
            if (isWeb) {
                adapterFactory.registerForEntity(entity)
                recordAudit(agentId, trimmedName, "agent.added", "Agen Web $trimmedName ($provider) ditambahkan")
                _message.value = AppLanguage.t(
                    "Agen Web $trimmedName ditambahkan — silakan Login / Authenticate untuk menyimpan sesi terisolasi",
                    "Web agent $trimmedName added — tap Login / Authenticate to save its isolated session",
                )
                if (openLoginNow) {
                    _webLoginTarget.value = entity.toDomainAgent(hasKey = false)
                }
            } else {
                if (hasValidKey) {
                    adapterFactory.registerForEntity(entity, cleanKey)
                }
                recordAudit(agentId, trimmedName, "agent.added", "Agen $trimmedName ($provider) ditambahkan${if (hasValidKey) " + API key aktif" else ""}")
                _message.value = when {
                    cleanKey.isEmpty() -> AppLanguage.t("Agen $trimmedName ditambahkan (API key belum diisi — isi lewat tombol Edit)", "Agent $trimmedName added (no API key yet — add it via Edit)")
                    hasValidKey -> AppLanguage.t("Agen $trimmedName siap digunakan ($provider adapter aktif)", "Agent $trimmedName is ready ($provider adapter active)")
                    else -> AppLanguage.t("Agen $trimmedName ditambahkan, tetapi API key gagal disimpan ke Keystore", "Agent $trimmedName added, but the API key could not be saved to the Keystore")
                }
            }
        }
    }

    /** Update an existing agent's config and optionally set/replace its Keystore API key. */
    fun updateAgent(
        existingId: String,
        name: String,
        emailOrId: String,
        provider: Provider,
        newApiKey: String,
        rolePrompt: String,
        modelName: String,
        proxyUrl: String,
        webhookUrl: String,
        isModerator: Boolean,
        canSelfApprove: Boolean,
        openLoginNow: Boolean = false,
        rotateThreadOnce: Boolean = false,
    ) {
        val trimmedName = name.trim()
        val trimmedId = emailOrId.trim()
        if (trimmedName.isEmpty() || trimmedId.isEmpty()) {
            _message.value = AppLanguage.t("Nama dan email / ID wajib diisi", "Name and email / ID are required")
            return
        }
        viewModelScope.launch {
            val old = agentDao.byId(existingId) ?: return@launch
            // v1.7.13: arm one-shot rotation for this agent only.
            if (rotateThreadOnce && provider.isWebBased) {
                webViewSessionManager.setRotateThreadOnce(existingId, true)
            }
            val isWeb = provider.isWebBased
            val cleanNewKey = newApiKey.trim()
            if (!isWeb && cleanNewKey.isNotEmpty()) {
                apiKeyStore.saveApiKey(existingId, cleanNewKey)
            }
            val effectiveKey = if (isWeb) null else apiKeyStore.loadApiKey(existingId)
            val webSession = webViewSessionManager.sessionFor(existingId, webhookUrl)
            val isReady = if (isWeb) webSession.status == WebSessionStatus.LOGGED_IN else effectiveKey != null
            val effectiveWebhook = if (isWeb) {
                webViewSessionManager.normalizeUrl(webhookUrl)
            } else {
                webhookUrl.trim().ifEmpty { null }
            }
            val updated = old.copy(
                name = trimmedName,
                emailOrId = trimmedId,
                provider = provider.name,
                status = if (isReady) AgentStatus.IDLE.name else AgentStatus.OFFLINE.name,
                lastSeenAtMillis = if (isReady) System.currentTimeMillis() else old.lastSeenAtMillis,
                rolePrompt = rolePrompt.trim(),
                modelName = modelName.trim(),
                proxyUrl = proxyUrl.trim().ifEmpty { null },
                webhookUrl = effectiveWebhook,
                isModerator = isModerator,
                canSelfApprove = canSelfApprove,
            )
            agentDao.insert(updated)
            if (isWeb) {
                adapterFactory.registerForEntity(updated)
                if (openLoginNow) {
                    _webLoginTarget.value = updated.toDomainAgent(
                        hasKey = false,
                        webStatus = webSession.effectiveStatus,
                        webPaused = webSession.isPaused,
                    )
                }
            } else if (effectiveKey != null) {
                adapterFactory.registerForEntity(updated, effectiveKey)
            } else {
                adapterRegistry.unregister(existingId)
            }
            recordAudit(existingId, trimmedName, "agent.updated", "Konfigurasi agen $trimmedName ($provider) diperbarui")
            _message.value = when {
                isWeb && isReady -> AppLanguage.t("Agen Web $trimmedName diperbarui (Logged In)", "Web agent $trimmedName updated (Logged In)")
                isWeb -> AppLanguage.t("Agen Web $trimmedName diperbarui — tap Login Web untuk autentikasi", "Web agent $trimmedName updated — tap Web Login to authenticate")
                effectiveKey != null -> AppLanguage.t("Agen $trimmedName diperbarui ($provider adapter aktif)", "Agent $trimmedName updated ($provider adapter active)")
                else -> AppLanguage.t("Agen $trimmedName diperbarui (API key belum diisi)", "Agent $trimmedName updated (no API key yet)")
            }
        }
    }

    /** Lightweight API key / WebView session liveness check without consuming chat tokens. */
    fun pingAgent(agent: Agent) {
        if (!pingInFlight.add(agent.id)) {
            _pingMessage.value = AppLanguage.t(
                "Ping ${agent.name} masih berjalan…",
                "Ping ${agent.name} is still running…",
            )
            return
        }
        _pingMessage.value = AppLanguage.t(
            "Mengecek koneksi ${agent.name} (${agent.provider})…",
            "Checking connection ${agent.name} (${agent.provider})…",
        )
        viewModelScope.launch {
          try {
            val adapter = adapterFactory.ensureAdapter(agent.id)
            if (adapter == null) {
                _pingMessage.value = if (agent.provider.isWebBased) {
                    AppLanguage.t("${agent.name}: belum login sesi web — tap Login Web", "${agent.name}: web session not logged in — tap Web Login")
                } else {
                    AppLanguage.t("${agent.name}: belum ada API key — tap Edit untuk mengisi", "${agent.name}: no API key yet — tap Edit to add one")
                }
                return@launch
            }
            _pingMessage.value = AppLanguage.t("Mengecek koneksi ${agent.name} (${agent.provider})…", "Checking connection ${agent.name} (${agent.provider})…")
            val ok = adapter.ping()
            val now = System.currentTimeMillis()
            if (ok) {
                agentDao.updateLastSeen(agent.id, now)
                agentDao.updateStatus(agent.id, AgentStatus.IDLE.name)
                recordAudit(agent.id, agent.name, "agent.ping_ok", "Ping koneksi ${agent.name} sukses")
                _pingMessage.value = if (agent.provider.isWebBased) {
                    AppLanguage.t("✅ ${agent.name} (Muse Web) sesi aktif, composer siap", "✅ ${agent.name} (Muse Web) session active, composer ready")
                } else {
                    "✅ ${agent.name} (${agent.provider}) online & API key valid"
                }
            } else {
                val detail = adapter.pingErrorDetail()
                val busy = detail?.startsWith("sibuk") == true
                if (!busy) agentDao.updateStatus(agent.id, AgentStatus.ERROR.name)
                recordAudit(agent.id, agent.name, "agent.ping_failed", "Ping koneksi ${agent.name} gagal${detail?.let { ": $it" } ?: ""}")
                _pingMessage.value = if (detail != null) {
                    "⚠️ ${agent.name}: $detail"
                } else if (agent.provider.isWebBased) {
                    AppLanguage.t("⚠️ ${agent.name}: sesi web belum login / berakhir / dijeda", "⚠️ ${agent.name}: web session not logged in, expired, or paused")
                } else if (detail != null) {
                    "❌ ${agent.name}: $detail"
                } else {
                    "❌ ${agent.name}: koneksi gagal atau API key ditolak"
                }
            }
          } finally {
            pingInFlight.remove(agent.id)
          }
        }
    }

    /** Logout session: clear in-memory adapter + delete Keystore API key & WebView cookies, keep agent row. */
    fun logoutAgent(agent: Agent) {
        viewModelScope.launch {
            adapterRegistry.unregister(agent.id)
            apiKeyStore.deleteApiKey(agent.id)
            webViewSessionManager.clearAccountSession(agent.id, removeMetadata = false)
            agentDao.updateStatus(agent.id, AgentStatus.OFFLINE.name)
            recordAudit(agent.id, agent.name, "agent.logout", "Sesi, cookie WebView & API key ${agent.name} dihapus")
            _message.value = AppLanguage.t("Sesi ${agent.name} di-logout (kredensial & cookie dibersihkan)", "Session for ${agent.name} logged out (credentials & cookies cleared)")
        }
    }

    /** Delete the agent row AND its live adapter + stored API key + isolated WebView profile. */
    fun deleteAgent(agent: Agent) {
        viewModelScope.launch {
            adapterRegistry.unregister(agent.id)
            apiKeyStore.deleteApiKey(agent.id)
            webViewSessionManager.clearAccountSession(agent.id, removeMetadata = true)
            agentDao.byId(agent.id)?.let { agentDao.delete(it) }
            recordAudit(agent.id, agent.name, "agent.deleted", "Agen ${agent.name} dihapus")
            _message.value = AppLanguage.t("Agen ${agent.name} dihapus beserta profil sesinya", "Agent ${agent.name} and its isolated session profile deleted")
        }
    }

    fun sendBroadcast(body: String, recipientIds: List<String>) {
        viewModelScope.launch {
            try {
                _message.value = AppLanguage.t("Mengirim broadcast ke ${recipientIds.size} agen…", "Sending broadcast to ${recipientIds.size} agents…")
                val report = broadcastUseCase(
                    roomId = SeedDataInitializer.ROOM_GENERAL_ID,
                    senderId = SeedDataInitializer.OWNER_USER_ID,
                    senderRole = Role.ADMIN,
                    body = body,
                    recipientAgentIds = recipientIds,
                )
                _broadcastReport.value = report
                _message.value = AppLanguage.t("Broadcast selesai: ${report.sentCount}/${report.total} terkirim", "Broadcast done: ${report.sentCount}/${report.total} sent")
            } catch (e: Exception) {
                _message.value = e.message ?: AppLanguage.t("Broadcast gagal", "Broadcast failed")
            }
        }
    }

    private suspend fun recordAudit(agentId: String?, actorName: String, action: String, summary: String) {
        auditLogDao.insert(
            AuditLogEntity(
                id = UUID.randomUUID().toString(),
                action = action,
                actorId = agentId ?: actorName,
                targetId = agentId ?: "",
                targetType = "agent",
                detail = summary,
                createdAtMillis = System.currentTimeMillis(),
            ),
        )
    }

    private fun AgentEntity.toDomainAgent(
        hasKey: Boolean,
        webStatus: WebSessionStatus = WebSessionStatus.LOGIN_REQUIRED,
        webPaused: Boolean = false,
    ): Agent =
        Agent(
            id = id,
            name = name,
            emailOrId = emailOrId,
            provider = runCatching { Provider.valueOf(provider) }.getOrDefault(Provider.CUSTOM),
            status = runCatching { AgentStatus.valueOf(status) }.getOrDefault(AgentStatus.OFFLINE),
            avatarUri = avatarUri,
            rolePrompt = rolePrompt,
            proxyHost = proxyHost,
            proxyPort = proxyPort,
            proxyUsername = proxyUsername,
            quotaLimit = quotaLimit,
            quotaUsed = quotaUsed,
            quotaResetsAtMillis = quotaResetsAtMillis,
            lastSeenAtMillis = lastSeenAtMillis,
            modelName = modelName,
            proxyUrl = proxyUrl,
            isModerator = isModerator,
            canSelfApprove = canSelfApprove,
            webhookUrl = webhookUrl,
            hasApiKey = hasKey,
            webSessionStatus = webStatus,
            isWebPaused = webPaused,
            isPinned = isPinned,
            tagsCsv = tagsCsv,
        )
}
