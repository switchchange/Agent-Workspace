package com.bubu.agentworkspace.ui.enterprise

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.bubu.agentworkspace.ai.adapter.ProxyClientBuilder
import com.bubu.agentworkspace.ai.webview.WebViewSessionManager
import com.bubu.agentworkspace.data.local.dao.AgentDao
import com.bubu.agentworkspace.data.local.dao.ProxyPoolDao
import com.bubu.agentworkspace.data.local.dao.ScheduledNotificationDao
import com.bubu.agentworkspace.data.local.entity.AgentEntity
import com.bubu.agentworkspace.data.local.entity.ProxyPoolEntity
import com.bubu.agentworkspace.data.local.entity.ScheduledNotificationEntity
import com.bubu.agentworkspace.di.AdapterRegistry
import com.bubu.agentworkspace.domain.usecase.AuditLogger
import com.bubu.agentworkspace.domain.usecase.SafetyRules
import com.bubu.agentworkspace.security.ApiKeyStore
import com.bubu.agentworkspace.security.BackupManager
import com.bubu.agentworkspace.service.NotificationScheduler
import com.bubu.agentworkspace.ui.settings.AppLanguage
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import java.util.concurrent.Executor
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request

/** Enterprise prefs keys (auto-approve default OFF). */
object EnterprisePrefs {
    val AUTO_APPROVE = booleanPreferencesKey("auto_approve_enabled")
    val DANGER_KEYWORDS = stringPreferencesKey("danger_keywords_csv")
    suspend fun autoApprove(dataStore: DataStore<Preferences>): Boolean =
        dataStore.data.first()[AUTO_APPROVE] ?: false
    suspend fun dangerKeywords(dataStore: DataStore<Preferences>): List<String> =
        dataStore.data.first()[DANGER_KEYWORDS]?.let { SafetyRules.parseKeywords(it) }
            ?: SafetyRules.DEFAULT_DANGER_KEYWORDS
}

data class EnterpriseUiState(
    val agents: List<AgentEntity> = emptyList(),
    val proxies: List<ProxyPoolEntity> = emptyList(),
    val notifications: List<ScheduledNotificationEntity> = emptyList(),
    val autoApprove: Boolean = false,
    val dangerKeywordsCsv: String = SafetyRules.DEFAULT_DANGER_KEYWORDS.joinToString(", "),
    val notice: String? = null,
    val error: String? = null,
    val lanCode: String? = null,
    val cookieExport: String? = null,
    val busy: Boolean = false,
)

@HiltViewModel
class EnterpriseViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val agentDao: AgentDao,
    private val proxyPoolDao: ProxyPoolDao,
    private val notificationDao: ScheduledNotificationDao,
    private val apiKeyStore: ApiKeyStore,
    private val backupManager: BackupManager,
    private val webViewSessionManager: WebViewSessionManager,
    private val adapterRegistry: AdapterRegistry,
    private val auditLogger: AuditLogger,
    private val dataStore: DataStore<Preferences>,
) : ViewModel() {

    private val _state = MutableStateFlow(EnterpriseUiState())
    val state: StateFlow<EnterpriseUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            combine(agentDao.allAgents(), proxyPoolDao.all(), notificationDao.all(), dataStore.data) { a, p, n, prefs ->
                Triple(a, p, n) to prefs
            }.collect { (triple, prefs) ->
                val (a, p, n) = triple
                _state.update { cur ->
                    cur.copy(
                        agents = a,
                        proxies = p,
                        notifications = n,
                        autoApprove = prefs[EnterprisePrefs.AUTO_APPROVE] ?: false,
                        dangerKeywordsCsv = prefs[EnterprisePrefs.DANGER_KEYWORDS]
                            ?: SafetyRules.DEFAULT_DANGER_KEYWORDS.joinToString(", "),
                    )
                }
            }
        }
    }

    private fun notice(msg: String) { _state.update { it.copy(notice = msg, error = null, busy = false) } }
    private fun error(msg: String) { _state.update { it.copy(error = msg, notice = null, busy = false) } }
    private fun busy() { _state.update { it.copy(busy = true, error = null) } }

    // ---- 1. Encrypted backup & LAN sync ----
    fun exportBackup(passphrase: String, write: (ByteArray) -> Unit) {
        busy()
        viewModelScope.launch {
            runCatching { backupManager.exportEncrypted(passphrase) }
                .onSuccess { bytes ->
                    write(bytes)
                    auditLogger.log("backup.exported", "owner", "", "backup", "bytes=${bytes.size}")
                    notice(AppLanguage.t("Backup terenkripsi tersimpan. Jaga passphrase-nya!", "Encrypted backup saved. Guard the passphrase!"))
                }
                .onFailure { error(AppLanguage.t("Export gagal: passphrase minimal 8 karakter.", "Export failed: passphrase must be at least 8 characters.")) }
        }
    }

    /** v1.7.1 P2: dummy backup round-trip in cacheDir; DB untouched. */
    fun selfTestBackup() {
        busy()
        viewModelScope.launch {
            runCatching { backupManager.selfTestRoundTrip() }
                .onSuccess { (bytes, ms) ->
                    auditLogger.log("backup.selftest", "owner", "", "backup", "bytes=$bytes ms=$ms")
                    notice(AppLanguage.t(
                        "Verifikasi integritas backup LULUS: round-trip dummy $bytes byte dalam $ms ms (database asli tidak disentuh).",
                        "Backup integrity self-test PASSED: dummy round-trip $bytes bytes in $ms ms (live database untouched).",
                    ))
                }
                .onFailure { error(AppLanguage.t("Verifikasi backup GAGAL.", "Backup self-test FAILED.")) }
        }
    }

    /** v1.7.1 P2: one-shot scheduled notification in ~10 seconds. */
    fun testNotification10s() {
        viewModelScope.launch {
            val item = ScheduledNotificationEntity(
                id = UUID.randomUUID().toString(),
                title = AppLanguage.t("Tes notifikasi Agent Workspace", "Agent Workspace notification test"),
                body = AppLanguage.t("Notifikasi terjadwal 10 detik bekerja.", "10-second scheduled notification works."),
                triggerAtMillis = System.currentTimeMillis() + 10_000L,
                repeatDaily = false, enabled = true,
                createdAtMillis = System.currentTimeMillis(),
            )
            notificationDao.insert(item)
            NotificationScheduler.schedule(context, item)
            auditLogger.log("notification.selftest", "owner", item.id, "notification", "delay=10s")
            notice(AppLanguage.t(
                "Tes notifikasi dijadwalkan — muncul dalam ~10 detik (izin notifikasi harus nyala).",
                "Test notification scheduled — appears in ~10 seconds (notification permission must be on).",
            ))
        }
    }

    fun importBackup(data: ByteArray, passphrase: String) {
        busy()
        viewModelScope.launch {
            runCatching { backupManager.importEncrypted(data, passphrase) }
                .onSuccess { count ->
                    // Do NOT write to Room (auditLogger) here: AppDatabase was closed and
                    // replaced on disk; writing would reopen/corrupt before process restart.
                    notice(AppLanguage.t("Backup dipulihkan ($count secret). Tutup & buka lagi aplikasi sekarang.", "Backup restored ($count secrets). Restart the app now."))
                }
                .onFailure { error(AppLanguage.t("Import gagal: passphrase salah atau file bukan backup.", "Import failed: wrong passphrase or not a backup file.")) }
        }
    }

    fun startLanHost(passphrase: String) {
        busy()
        viewModelScope.launch {
            runCatching {
                val bundle = backupManager.exportEncrypted(passphrase)
                backupManager.serveLanOnce(bundle) { offer ->
                    _state.update { it.copy(lanCode = offer.code(), busy = false) }
                }
            }.onSuccess { ok ->
                _state.update { it.copy(lanCode = null) }
                auditLogger.log("backup.lan_host", "owner", "", "backup", if (ok) "sent" else "timeout")
                if (ok) notice(AppLanguage.t("Bundle terkirim ke perangkat lain.", "Bundle sent to the other device."))
                else error(AppLanguage.t("LAN sync berakhir (timeout/tidak ada Wi-Fi).", "LAN sync ended (timeout/no Wi-Fi)."))
            }.onFailure { error(AppLanguage.t("LAN host gagal: passphrase minimal 8 karakter.", "LAN host failed: passphrase must be at least 8 characters.")) }
        }
    }

    fun fetchLan(code: String, passphrase: String) {
        val offer = BackupManager.LanOffer.parse(code)
        if (offer == null) { error(AppLanguage.t("Kode LAN tidak valid (host:port:token).", "Invalid LAN code (host:port:token).")); return }
        busy()
        viewModelScope.launch {
            runCatching { backupManager.fetchLan(offer) }
                .onSuccess { bytes -> importBackup(bytes, passphrase) }
                .onFailure { error(AppLanguage.t("Gagal mengambil dari LAN. Cek Wi-Fi yang sama.", "LAN fetch failed. Check same Wi-Fi.")) }
        }
    }

    // ---- 2. Proxy pool ----
    fun addProxy(name: String, type: String, host: String, port: String, username: String, password: String) {
        val portNum = port.toIntOrNull()
        if (name.isBlank() || host.isBlank() || portNum == null || portNum !in 1..65535) {
            error(AppLanguage.t("Proxy tidak valid: isi nama, host, port 1-65535.", "Invalid proxy: fill name, host, port 1-65535.")); return
        }
        viewModelScope.launch {
            val id = UUID.randomUUID().toString()
            proxyPoolDao.insert(
                ProxyPoolEntity(id, name.trim(), if (type.uppercase().startsWith("SOCKS")) "SOCKS5" else "HTTP",
                    host.trim(), portNum, username.trim().ifEmpty { null }, createdAtMillis = System.currentTimeMillis()),
            )
            if (password.isNotEmpty()) apiKeyStore.saveSecret("proxypool_$id", password)
            auditLogger.log("proxy.added", "owner", id, "proxy", name.trim().take(60))
            notice(AppLanguage.t("Proxy ditambahkan.", "Proxy added."))
        }
    }

    fun testProxy(proxy: ProxyPoolEntity) {
        busy()
        viewModelScope.launch {
            val start = System.currentTimeMillis()
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val url = proxyUrl(proxy)
                    val client = ProxyClientBuilder.build(url, proxy.username, apiKeyStore.loadSecret("proxypool_${proxy.id}"), 20)
                    val req = Request.Builder().url("https://api.ipify.org?format=json").build()
                    client.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        val ip = Regex("\"ip\"\\s*:\\s*\"([^\"]+)\"").find(body)?.groupValues?.get(1)
                        Triple(resp.isSuccessful, ip, System.currentTimeMillis() - start)
                    }
                }.getOrElse { Triple(false, null, System.currentTimeMillis() - start) }
            }
            proxyPoolDao.updateHealth(proxy.id, result.second, result.third, result.first)
            auditLogger.log("proxy.tested", "owner", proxy.id, "proxy", "ok=${result.first} ms=${result.third}")
            if (result.first) notice(AppLanguage.t("Proxy sehat. Exit IP ${result.second ?: "?"} • ${result.third} ms", "Proxy healthy. Exit IP ${result.second ?: "?"} • ${result.third} ms"))
            else error(AppLanguage.t("Proxy tidak sehat / tidak terjangkau (${result.third} ms).", "Proxy unhealthy / unreachable (${result.third} ms)."))
        }
    }

    private fun proxyUrl(proxy: ProxyPoolEntity): String =
        (if (proxy.type == "SOCKS5") "socks5" else "http") + "://${proxy.host}:${proxy.port}"

    /** Assign pool proxy to an agent: copies fields + password slot and invalidates cached adapter. */
    fun assignProxy(agent: AgentEntity, proxy: ProxyPoolEntity?) {
        viewModelScope.launch {
            if (proxy == null) {
                agentDao.clearAgentProxy(agent.id)
                apiKeyStore.deleteSecret("proxypass_${agent.id}")
                adapterRegistry.unregister(agent.id)
                auditLogger.log("proxy.unassigned", "owner", agent.id, "agent", "direct")
                notice(AppLanguage.t("Proxy ${agent.name} dilepas (langsung).", "Proxy removed for ${agent.name} (direct)."))
            } else {
                agentDao.insert(
                    agent.copy(
                        proxyId = proxy.id,
                        proxyHost = proxy.host,
                        proxyPort = proxy.port,
                        proxyUsername = proxy.username,
                        proxyUrl = proxyUrl(proxy),
                    ),
                )
                val poolPass = apiKeyStore.loadSecret("proxypool_${proxy.id}")
                if (poolPass != null) apiKeyStore.saveSecret("proxypass_${agent.id}", poolPass)
                else apiKeyStore.deleteSecret("proxypass_${agent.id}")
                adapterRegistry.unregister(agent.id)
                auditLogger.log("proxy.assigned", "owner", agent.id, "agent", proxy.name.take(60))
                notice(AppLanguage.t("Proxy ${proxy.name} dipasang ke ${agent.name}.", "Proxy ${proxy.name} assigned to ${agent.name}."))
            }
        }
    }

    fun deleteProxy(proxy: ProxyPoolEntity) {
        viewModelScope.launch {
            val affected = agentDao.allAgentsOnce().filter { it.proxyId == proxy.id }
            agentDao.clearAgentsForProxy(proxy.id)
            affected.forEach { a ->
                apiKeyStore.deleteSecret("proxypass_${a.id}")
                adapterRegistry.unregister(a.id)
            }
            proxyPoolDao.delete(proxy)
            apiKeyStore.deleteSecret("proxypool_${proxy.id}")
            auditLogger.log("proxy.deleted", "owner", proxy.id, "proxy", proxy.name.take(60))
            notice(AppLanguage.t("Proxy dihapus.", "Proxy deleted."))
        }
    }

    /**
     * WebView proxy: AndroidX ProxyController is process-global, so this
     * applies while the chosen agent is active (documented limitation).
     */
    fun applyWebViewProxy(proxy: ProxyPoolEntity?) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            error(AppLanguage.t("WebView di perangkat ini tidak mendukung ProxyController.", "This device's WebView does not support ProxyController.")); return
        }
        val controller = ProxyController.getInstance()
        val directExecutor = Executor { it.run() }
        if (proxy == null) {
            controller.clearProxyOverride(directExecutor) {
                notice(AppLanguage.t("Proxy WebView dimatikan.", "WebView proxy cleared."))
            }
        } else {
            val rule = "${if (proxy.type == "SOCKS5") "socks" else "http"}://${proxy.host}:${proxy.port}"
            val config = ProxyConfig.Builder().addProxyRule(rule).build()
            controller.setProxyOverride(config, directExecutor) {
                viewModelScope.launch { auditLogger.log("proxy.webview_applied", "owner", proxy.id, "proxy", proxy.name.take(60)) }
                notice(AppLanguage.t("Proxy WebView aktif: ${proxy.name} (global selama agen aktif).", "WebView proxy active: ${proxy.name} (global while agent is active)."))
            }
        }
    }

    // ---- 3. Cookie import/export ----
    fun exportCookie(agent: AgentEntity) {
        busy()
        viewModelScope.launch {
            val header = webViewSessionManager.exportCookieHeader(agent.id, agent.webhookUrl)
            if (header.isNullOrBlank()) {
                error(AppLanguage.t("Tidak ada cookie aktif untuk ${agent.name}. Login dulu.", "No active cookies for ${agent.name}. Log in first."))
            } else {
                auditLogger.log("cookie.exported", "owner", agent.id, "agent", "pairs=${header.count { it == '=' }}")
                _state.update { it.copy(cookieExport = header, busy = false) }
                notice(AppLanguage.t("Cookie siap — sangat sensitif, jangan bagikan!", "Cookie ready — highly sensitive, do not share!"))
            }
        }
    }

    fun clearCookieExport() { _state.update { it.copy(cookieExport = null) } }

    fun importCookie(agent: AgentEntity, header: String) {
        busy()
        viewModelScope.launch {
            val count = webViewSessionManager.importCookieHeader(agent.id, agent.webhookUrl, header)
            if (count > 0) {
                auditLogger.log("cookie.imported", "owner", agent.id, "agent", "pairs=$count")
                notice(AppLanguage.t("$count cookie diimpor ke ${agent.name}.", "$count cookies imported to ${agent.name}."))
            } else {
                error(AppLanguage.t("Cookie tidak valid (format nama=nilai; ...).", "Invalid cookie (format name=value; ...)."))
            }
        }
    }

    // ---- 4. Scheduled notifications ----
    fun addNotification(title: String, body: String, delayMinutes: String, repeatDaily: Boolean) {
        val delay = delayMinutes.toLongOrNull()
        if (title.isBlank() || delay == null || delay < 0) {
            error(AppLanguage.t("Isi judul dan jeda menit yang valid.", "Fill a title and a valid delay in minutes.")); return
        }
        viewModelScope.launch {
            val item = ScheduledNotificationEntity(
                id = UUID.randomUUID().toString(), title = title.trim(), body = body.trim(),
                triggerAtMillis = System.currentTimeMillis() + delay * 60_000L,
                repeatDaily = repeatDaily, enabled = true, createdAtMillis = System.currentTimeMillis(),
            )
            notificationDao.insert(item)
            NotificationScheduler.schedule(context, item)
            auditLogger.log("notification.scheduled", "owner", item.id, "notification", "daily=$repeatDaily")
            notice(AppLanguage.t("Notifikasi terjadwal.", "Notification scheduled."))
        }
    }

    fun toggleNotification(item: ScheduledNotificationEntity, enabled: Boolean) {
        viewModelScope.launch {
            notificationDao.setEnabled(item.id, enabled)
            if (enabled) NotificationScheduler.schedule(context, item.copy(enabled = true))
            else NotificationScheduler.cancel(context, item.id)
        }
    }

    fun deleteNotification(item: ScheduledNotificationEntity) {
        viewModelScope.launch {
            NotificationScheduler.cancel(context, item.id)
            notificationDao.delete(item)
            notice(AppLanguage.t("Notifikasi dihapus.", "Notification deleted."))
        }
    }

    // ---- 5. Auto-approve & safety ----
    fun setAutoApprove(enabled: Boolean) {
        viewModelScope.launch {
            dataStore.edit { it[EnterprisePrefs.AUTO_APPROVE] = enabled }
            auditLogger.log("auto_approve.changed", "owner", "", "settings", if (enabled) "enabled" else "disabled")
            notice(
                if (enabled) AppLanguage.t("Auto-Approve NYALA untuk tugas risiko rendah. Kata bahaya tetap wajib approval manual.", "Auto-Approve ON for low-risk tasks. Danger keywords still need manual approval.")
                else AppLanguage.t("Auto-Approve mati.", "Auto-Approve off."),
            )
        }
    }

    fun saveDangerKeywords(csv: String) {
        viewModelScope.launch {
            val parsed = SafetyRules.parseKeywords(csv)
            dataStore.edit { it[EnterprisePrefs.DANGER_KEYWORDS] = parsed.joinToString(", ") }
            auditLogger.log("danger_keywords.changed", "owner", "", "settings", "count=${parsed.size}")
            notice(AppLanguage.t("${parsed.size} kata bahaya tersimpan.", "${parsed.size} danger keywords saved."))
        }
    }

    // ---- 6. External API agent test connection ----
    fun testExternalAgent(agent: AgentEntity) {
        busy()
        viewModelScope.launch {
            val base = agent.webhookUrl?.trim()?.trimEnd('/').orEmpty()
            val key = apiKeyStore.loadApiKey(agent.id)
            if (base.isBlank() || key.isNullOrBlank()) {
                error(AppLanguage.t("${agent.name}: Base URL / API key belum diisi.", "${agent.name}: Base URL / API key missing.")); return@launch
            }
            val start = System.currentTimeMillis()
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val client = ProxyClientBuilder.build(agent.proxyUrl, agent.proxyUsername,
                        apiKeyStore.loadSecret("proxypass_${agent.id}"), 20)
                    val req = Request.Builder().url("$base/models")
                        .header("Authorization", "Bearer $key").build()
                    client.newCall(req).execute().use { it.code }
                }.getOrElse { -1 }
            }
            val ms = System.currentTimeMillis() - start
            auditLogger.log("external_agent.tested", "owner", agent.id, "agent", "http=$result ms=$ms")
            if (result in 200..299) notice(AppLanguage.t("${agent.name} terhubung (HTTP $result, $ms ms).", "${agent.name} connected (HTTP $result, $ms ms)."))
            else error(AppLanguage.t("${agent.name} gagal terhubung (HTTP $result, $ms ms).", "${agent.name} connection failed (HTTP $result, $ms ms)."))
        }
    }
}
