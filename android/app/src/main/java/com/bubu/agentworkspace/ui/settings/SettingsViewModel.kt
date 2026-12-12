package com.bubu.agentworkspace.ui.settings

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.bubu.agentworkspace.ai.adapter.ProxyClientBuilder
import com.bubu.agentworkspace.data.local.SeedDataInitializer
import com.bubu.agentworkspace.data.local.dao.AgentDao
import com.bubu.agentworkspace.data.local.dao.AuditLogDao
import com.bubu.agentworkspace.data.local.dao.BriefingScheduleDao
import com.bubu.agentworkspace.data.local.dao.RoomDao
import com.bubu.agentworkspace.data.local.entity.AuditLogEntity
import com.bubu.agentworkspace.data.local.entity.BriefingScheduleEntity
import com.bubu.agentworkspace.data.local.entity.RoomEntity
import com.bubu.agentworkspace.di.AdapterRegistry
import com.bubu.agentworkspace.security.ApiKeyStore
import com.bubu.agentworkspace.service.BriefingWorker
import com.bubu.agentworkspace.ui.wallpaper.WallpaperSettings
import com.bubu.agentworkspace.ui.wallpaper.Wallpapers
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import com.bubu.agentworkspace.ai.webview.WebViewSessionManager
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

data class SettingsPrefs(
    val language: String = "id", // "id" | "en"
    val workspaceMode: String = "SOLO", // "SOLO" | "REMOTE" | "CUSTOM"
    val remoteServerUrl: String = "http://100.64.0.1:8000",
    val remoteRoomId: String = "",
    val briefingEnabled: Boolean = true,
    val briefingTimeWib: String = "08:00",
    val wallpaperId: Int = Wallpapers.DEFAULT_ID,
    val wallpaperOpacity: Float = Wallpapers.DEFAULT_OPACITY,
)
data class BriefingRow(
    val roomId: String,
    val roomName: String,
    val enabled: Boolean,
    val timeWib: String,
)

data class SettingsUiState(
    val language: String = LanguageSettings.SYSTEM,
    val notebookAiAppendDefault: Boolean = false,
    val rooms: List<RoomEntity> = emptyList(),
    val briefingRows: List<BriefingRow> = emptyList(),
    val notice: String? = null,
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val dataStore: DataStore<Preferences>,
    private val agentDao: AgentDao,
    private val roomDao: RoomDao,
    private val briefingScheduleDao: BriefingScheduleDao,
    private val auditLogDao: AuditLogDao,
    private val apiKeyStore: ApiKeyStore,
    private val adapterRegistry: AdapterRegistry,
    private val seedDataInitializer: SeedDataInitializer,
    private val webViewSessionManager: WebViewSessionManager,
) : ViewModel() {

    companion object {
        const val APP_VERSION = "1.6.0"
        val KEY_LANGUAGE = LanguageSettings.LEGACY_LANGUAGE_KEY
        val KEY_MODE = stringPreferencesKey("workspace_mode")
        val KEY_REMOTE_URL = stringPreferencesKey("remote_server_url")
        val KEY_REMOTE_ROOM = stringPreferencesKey("remote_room_id")
        val KEY_BRIEFING_TIME = stringPreferencesKey("briefing_time_wib")
        val KEY_BRIEFING_ENABLED = stringPreferencesKey("briefing_enabled_flag")
        private const val ROOM_PIN_KEYSTORE_ID = "__remote_room_pin__"
        private const val REMOTE_TOKEN_KEYSTORE_ID = "__remote_bearer_token__"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }

    val prefs: StateFlow<SettingsPrefs> = dataStore.data
        .map { p ->
            SettingsPrefs(
                language = p[LanguageSettings.LANGUAGE_KEY] ?: p[KEY_LANGUAGE] ?: "id",
                workspaceMode = p[KEY_MODE] ?: "SOLO",
                remoteServerUrl = p[KEY_REMOTE_URL] ?: "http://100.64.0.1:8000",
                remoteRoomId = p[KEY_REMOTE_ROOM] ?: "",
                briefingEnabled = (p[KEY_BRIEFING_ENABLED] ?: "true") == "true",
                briefingTimeWib = p[KEY_BRIEFING_TIME] ?: "08:00",
                wallpaperId = p[WallpaperSettings.KEY_WALLPAPER_ID] ?: Wallpapers.DEFAULT_ID,
                wallpaperOpacity = WallpaperSettings.effectiveOpacity(p),
            )
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsPrefs())

    val proxyAgentCount: StateFlow<Int> = agentDao.allAgents()
        .map { list -> list.count { !it.proxyUrl.isNullOrBlank() } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    val auditLogs: StateFlow<List<AuditLogEntity>> = auditLogDao.recentAll(25)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    private val _networkReport = MutableStateFlow<String?>(null)
    val networkReport: StateFlow<String?> = _networkReport.asStateFlow()

    // v1.2 Settings state (Group C item 16): language + notebook default +
    // per-room briefing rows, driven by LanguageSettings + Room/Briefing DAOs.
    private val _state = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            combine(
                LanguageSettings.languageFlow(dataStore),
                LanguageSettings.notebookAiAppendDefaultFlow(dataStore),
                roomDao.allRooms(),
            ) { language, aiAppendDefault, rooms ->
                Triple(language, aiAppendDefault, rooms)
            }.collect { (language, aiAppendDefault, rooms) ->
                val schedules = rooms.mapNotNull { room ->
                    briefingScheduleDao.forRoom(room.id)?.let { room to it }
                }.toMap()
                _state.value = _state.value.copy(
                    language = language,
                    notebookAiAppendDefault = aiAppendDefault,
                    rooms = rooms,
                    briefingRows = rooms.map { room ->
                        val s = schedules[room]
                        BriefingRow(
                            roomId = room.id,
                            roomName = room.name,
                            enabled = s?.enabled ?: room.briefingEnabled,
                            timeWib = s?.timeWib ?: room.briefingTimeWib,
                        )
                    },
                )
            }
        }
    }

    fun hasRemotePin(): Boolean = apiKeyStore.hasApiKey(ROOM_PIN_KEYSTORE_ID)

    // ---- v1.6: update check + diagnostics (muse-switcher concepts) ----
    private val _powerReport = MutableStateFlow<String?>(null)
    val powerReport: StateFlow<String?> = _powerReport.asStateFlow()
    private val _powerBusy = MutableStateFlow(false)
    val powerBusy: StateFlow<Boolean> = _powerBusy.asStateFlow()

    private fun compareVersions(a: String, b: String): Int {
        val pa = a.trim().trimStart('v').split(".").map { it.filter { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        val pb = b.trim().trimStart('v').split(".").map { it.filter { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val d = (pa.getOrElse(i) { 0 }).compareTo(pb.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return 0
    }

    /** Check GitHub Releases for a newer version. Never auto-installs. */
    fun checkForUpdate() {
        if (_powerBusy.value) return
        _powerBusy.value = true
        _powerReport.value = AppLanguage.t("Memeriksa GitHub Releases…", "Checking GitHub Releases…")
        viewModelScope.launch {
            val report = withContext(Dispatchers.IO) {
                runCatching {
                    val client = okhttp3.OkHttpClient()
                    val req = Request.Builder()
                        .url("https://api.github.com/repos/switchchange/Agent-Workspace/releases/latest")
                        .header("Accept", "application/vnd.github+json")
                        .build()
                    client.newCall(req).execute().use { resp ->
                        when {
                            resp.code == 404 -> AppLanguage.t(
                                "Belum ada Release di GitHub. Versi terpasang v$APP_VERSION adalah yang terbaru dari build saat ini.",
                                "No GitHub Release yet. Installed v$APP_VERSION is the current build.",
                            )
                            !resp.isSuccessful -> AppLanguage.t(
                                "Cek update gagal: HTTP ${resp.code}",
                                "Update check failed: HTTP ${resp.code}",
                            )
                            else -> {
                                val json = JSONObject(resp.body?.string() ?: "{}")
                                val tag = json.optString("tag_name").ifBlank { "?" }
                                val url = json.optString("html_url")
                                if (compareVersions(tag, APP_VERSION) > 0) {
                                    AppLanguage.t(
                                        "🆕 Versi baru $tag tersedia (terpasang v$APP_VERSION). Unduh manual di: $url",
                                        "🆕 New version $tag available (installed v$APP_VERSION). Download manually at: $url",
                                    )
                                } else {
                                    AppLanguage.t(
                                        "✅ Sudah versi terbaru (v$APP_VERSION, release terakhir $tag).",
                                        "✅ Already up to date (v$APP_VERSION, latest release $tag).",
                                    )
                                }
                            }
                        }
                    }
                }.getOrElse { e ->
                    AppLanguage.t("Cek update gagal: ${e.message}", "Update check failed: ${e.message}")
                }
            }
            _powerReport.value = report
            _powerBusy.value = false
        }
    }

    /** Self-check: network, storage, API-key presence (never values), version. */
    fun runDiagnostics(context: Context) {
        if (_powerBusy.value) return
        _powerBusy.value = true
        viewModelScope.launch {
            val lines = mutableListOf<String>()
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
            val online = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            lines += (if (online) "✅ " else "❌ ") + AppLanguage.t("Jaringan: ", "Network: ") +
                if (online) AppLanguage.t("terhubung internet", "internet connected") else AppLanguage.t("tidak ada internet", "no internet")
            val stat = android.os.StatFs(context.filesDir.absolutePath)
            val freeMb = stat.availableBytes / (1024 * 1024)
            lines += (if (freeMb > 200) "✅ " else "⚠️ ") + AppLanguage.t("Penyimpanan bebas: $freeMb MB", "Free storage: $freeMb MB")
            val agents = agentDao.allAgentsOnce()
            val withKey = agents.count { apiKeyStore.hasApiKey(it.id) }
            val web = agents.count { it.provider == "MUSE_WEB" }
            lines += (if (agents.isNotEmpty()) "✅ " else "⚠️ ") + AppLanguage.t(
                "Agen: ${agents.size} total, $withKey dengan API key, $web WebView (key tidak ditampilkan)",
                "Agents: ${agents.size} total, $withKey with API key, $web WebView (keys never shown)",
            )
            agents.forEach { a ->
                val ready = apiKeyStore.hasApiKey(a.id) || a.provider == "MUSE_WEB"
                lines += (if (ready) "  ✅ " else "  ⚠️ ") + a.name + " (${a.provider}) — " +
                    if (ready) AppLanguage.t("siap", "ready") else AppLanguage.t("belum ada API key", "no API key yet")
            }
            lines += "✅ " + AppLanguage.t("Versi aplikasi: v$APP_VERSION", "App version: v$APP_VERSION")
            _powerReport.value = lines.joinToString("\n")
            _powerBusy.value = false
        }
    }

    /**
     * Language (merged): writes the LanguageSettings key (`system | id | en`,
     * applied via AppCompatDelegate) AND the v1.1 KEY_LANGUAGE key that
     * MainActivity reads for its ID/EN switch ("system" maps to "id" there,
     * matching an Indonesian system locale).
     */
    fun setLanguage(lang: String) {
        viewModelScope.launch {
            // v1.2.3 poin 5: satu edit atomik menulis kunci utama +
            // kunci lama; radio Settings tidak reset lagi.
            LanguageSettings.setLanguage(dataStore, lang)
            LanguageSettings.apply(lang)
            _state.value = _state.value.copy(
                notice = AppLanguage.t("Bahasa diatur ke $lang", "Language set to $lang"),
            )
            _statusMessage.value = when (lang) {
                "en" -> "Language switched to English"
                "system" -> AppLanguage.t(
                    "Bahasa mengikuti sistem",
                    "Language follows the system",
                )
                else -> "Bahasa diubah ke Indonesia"
            }
        }
    }

    /** Wallpaper latar (v1.2.2): id 0 = tanpa wallpaper, 1..20 pilihan. */
    fun setWallpaper(id: Int) {
        viewModelScope.launch { WallpaperSettings.setId(dataStore, id) }
    }

    fun setWallpaperOpacity(opacity: Float) {
        viewModelScope.launch { WallpaperSettings.setOpacity(dataStore, opacity) }
    }

    fun setNotebookAiAppendDefault(allowed: Boolean) {
        viewModelScope.launch {
            LanguageSettings.setNotebookAiAppendDefault(dataStore, allowed)
            _state.value = _state.value.copy(notice = AppLanguage.t("Default AI-append Notebook: ${if (allowed) "diizinkan" else "mati"}", "Notebook AI-append default: ${if (allowed) "allowed" else "off"}"))
        }
    }

    /** HH:mm WIB, 00:00–23:59 (per-room briefing row). Invalid input is rejected, never stored. */
    fun setBriefing(roomId: String, enabled: Boolean, timeWib: String) {
        val time = timeWib.trim()
        if (!Regex("^([01]\\d|2[0-3]):[0-5]\\d$").matches(time)) {
            _state.value = _state.value.copy(notice = AppLanguage.t("Jam briefing harus HH:mm (00:00–23:59)", "Briefing time must be HH:mm (00:00–23:59)"))
            return
        }
        viewModelScope.launch {
            briefingScheduleDao.upsert(
                BriefingScheduleEntity(roomId = roomId, enabled = enabled, timeWib = time),
            )
            _state.value = _state.value.copy(notice = AppLanguage.t("Briefing ruangan ini diperbarui", "Briefing updated for this room"))
        }
    }

    fun clearNotice() {
        _state.value = _state.value.copy(notice = null)
    }

    fun saveWorkspaceMode(mode: String, serverUrl: String, roomId: String, pin: String) {
        val cleanPin = pin.trim()
        if (cleanPin.isNotEmpty() && (cleanPin.length != 4 || !cleanPin.all { it.isDigit() })) {
            _statusMessage.value = AppLanguage.t("Room PIN harus 4 digit angka", "Room PIN must be 4 digits")
            return
        }
        viewModelScope.launch {
            dataStore.edit {
                it[KEY_MODE] = mode
                it[KEY_REMOTE_URL] = serverUrl.trim().ifEmpty { "http://100.64.0.1:8000" }
                it[KEY_REMOTE_ROOM] = roomId.trim()
            }
            if (cleanPin.isNotEmpty()) {
                apiKeyStore.saveApiKey(ROOM_PIN_KEYSTORE_ID, cleanPin)
            }
            auditLogDao.insert(
                AuditLogEntity(
                    id = UUID.randomUUID().toString(),
                    action = "settings.mode_updated",
                    actorId = "Owner",
                    targetId = "",
                    targetType = "room",
                    detail = AppLanguage.t("Mode workspace disimpan: $mode", "Workspace mode saved: $mode"),
                    createdAtMillis = System.currentTimeMillis(),
                ),
            )
            _statusMessage.value = AppLanguage.t("Konfigurasi $mode tersimpan", "$mode configuration saved")
        }
    }

    fun testRemoteConnection(serverUrl: String) {
        val base = serverUrl.trim().trimEnd('/')
        if (!base.startsWith("http://") && !base.startsWith("https://")) {
            _statusMessage.value = AppLanguage.t("URL server harus diawali http:// atau https://", "Server URL must start with http:// or https://")
            return
        }
        viewModelScope.launch {
            _statusMessage.value = AppLanguage.t("Menghubungi $base/health …", "Contacting $base/health …")
            val started = System.currentTimeMillis()
            val client = ProxyClientBuilder.build()
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val req = Request.Builder().url("$base/health").get().build()
                    client.newCall(req).execute().use { resp ->
                        resp.code to resp.body?.string().orEmpty()
                    }
                }
            }
            val elapsed = System.currentTimeMillis() - started
            result.fold(
                onSuccess = { (code, body) ->
                    if (code in 200..299) {
                        _statusMessage.value = AppLanguage.t("✅ Server FastAPI Remote aktif ($code, ${elapsed} ms): ${body.take(60)}", "✅ Remote FastAPI server is up ($code, ${elapsed} ms): ${body.take(60)}")
                    } else {
                        _statusMessage.value = AppLanguage.t("⚠️ Server merespons HTTP $code (${elapsed} ms)", "⚠️ Server responded HTTP $code (${elapsed} ms)")
                    }
                },
                onFailure = {
                    _statusMessage.value = AppLanguage.t("❌ Tidak dapat terhubung ke $base (pastikan Tailscale & backend aktif)", "❌ Could not connect to $base (make sure Tailscale & the backend are running)")
                },
            )
        }
    }

    fun checkVpnAndPublicIp(context: Context) {
        viewModelScope.launch {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val activeNetwork = cm?.activeNetwork
            val caps = activeNetwork?.let { cm.getNetworkCapabilities(it) }
            val vpnActive = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            val wifiActive = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            val cellActive = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
            val transport = buildList {
                if (vpnActive) add(AppLanguage.t("VPN/Tailscale AKTIF", "VPN/Tailscale ACTIVE"))
                if (wifiActive) add("Wi-Fi")
                if (cellActive) add(AppLanguage.t("Seluler", "Cellular"))
            }.ifEmpty { listOf(AppLanguage.t("Offline / Tidak diketahui", "Offline / Unknown")) }.joinToString(" + ")

            _networkReport.value = AppLanguage.t("Transport: $transport — mengecek IP publik…", "Transport: $transport — checking public IP…")
            val client = ProxyClientBuilder.build()
            val ip = withContext(Dispatchers.IO) {
                runCatching {
                    val req = Request.Builder().url("https://api.ipify.org?format=json").get().build()
                    client.newCall(req).execute().use { resp ->
                        if (resp.code in 200..299) {
                            JSONObject(resp.body?.string().orEmpty()).optString("ip", "")
                        } else ""
                    }
                }.getOrDefault("")
            }
            _networkReport.value = buildString {
                append("Transport: $transport")
                append(" • VPN: ${if (vpnActive) "ON" else "OFF"}")
                if (ip.isNotBlank()) append(" • Public IP: $ip")
            }
        }
    }

    fun saveBriefingSchedule(context: Context, enabled: Boolean, timeWib: String) {
        val cleanTime = timeWib.trim()
        val parts = cleanTime.split(":")
        val h = parts.getOrNull(0)?.toIntOrNull()
        val m = parts.getOrNull(1)?.toIntOrNull()
        if (parts.size != 2 || h == null || m == null || h !in 0..23 || m !in 0..59) {
            _statusMessage.value = AppLanguage.t("Format jam briefing harus HH:mm (contoh 08:00)", "Briefing time format must be HH:mm (e.g. 08:00)")
            return
        }
        val normalized = String.format(java.util.Locale.US, "%02d:%02d", h, m)
        viewModelScope.launch {
            dataStore.edit {
                it[KEY_BRIEFING_ENABLED] = enabled.toString()
                it[KEY_BRIEFING_TIME] = normalized
            }
            val rooms = roomDao.allRoomsOnce()
            val targetRoomId = rooms.firstOrNull { it.name == "general" }?.id
                ?: rooms.firstOrNull()?.id
                ?: SeedDataInitializer.ROOM_GENERAL_ID
            briefingScheduleDao.upsert(
                BriefingScheduleEntity(
                    roomId = targetRoomId,
                    enabled = enabled,
                    timeWib = normalized,
                ),
            )
            if (enabled) {
                BriefingWorker.enqueue(context, targetRoomId, normalized)
            }
            _statusMessage.value = AppLanguage.t("Jadwal Morning Briefing disimpan: ${if (enabled) "$normalized WIB" else "MATI"}", "Morning Briefing schedule saved: ${if (enabled) "$normalized WIB" else "OFF"}")
        }
    }

    fun runBriefingNow(context: Context) {
        viewModelScope.launch {
            val rooms = roomDao.allRoomsOnce()
            val targetRoomId = rooms.firstOrNull { it.name == "general" }?.id
                ?: rooms.firstOrNull()?.id
                ?: run {
                    _statusMessage.value = AppLanguage.t("Belum ada channel untuk memposting briefing", "No channel yet to post the briefing to")
                    return@launch
                }
            val req = OneTimeWorkRequestBuilder<BriefingWorker>()
                .setInputData(
                    workDataOf(
                        BriefingWorker.KEY_ROOM_ID to targetRoomId,
                        BriefingWorker.KEY_FORCE_NOW to true,
                    ),
                )
                .build()
            WorkManager.getInstance(context).enqueue(req)
            _statusMessage.value = AppLanguage.t("Morning Briefing dikirim ke channel #${rooms.firstOrNull { it.id == targetRoomId }?.name ?: "general"}", "Morning Briefing sent to channel #${rooms.firstOrNull { it.id == targetRoomId }?.name ?: "general"}")
        }
    }

    fun joinRemoteRoom(serverUrl: String, roomId: String, pinInput: String) {
        val base = serverUrl.trim().trimEnd('/')
        if (!base.startsWith("http://") && !base.startsWith("https://")) {
            _statusMessage.value = AppLanguage.t("URL server harus diawali http:// atau https://", "Server URL must start with http:// or https://")
            return
        }
        val cleanRoom = roomId.trim()
        if (cleanRoom.isEmpty()) {
            _statusMessage.value = AppLanguage.t("Room ID wajib diisi untuk bergabung", "Room ID is required to join")
            return
        }
        val effectivePin = pinInput.trim().ifEmpty { apiKeyStore.loadApiKey(ROOM_PIN_KEYSTORE_ID).orEmpty() }
        if (effectivePin.length != 4 || !effectivePin.all { it.isDigit() }) {
            _statusMessage.value = AppLanguage.t("Masukkan PIN Room 4 digit", "Enter a 4-digit Room PIN")
            return
        }
        viewModelScope.launch {
            _statusMessage.value = AppLanguage.t("Memverifikasi PIN Room (Argon2)…", "Verifying Room PIN (Argon2)…")
            val client = ProxyClientBuilder.build()
            val payload = JSONObject()
                .put("room_id", cleanRoom)
                .put("pin", effectivePin)
                .put("display_name", "Mobile Operator")
                .toString()
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val req = Request.Builder()
                        .url("$base/api/v1/auth/room/join")
                        .addHeader("Content-Type", "application/json")
                        .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                        .build()
                    client.newCall(req).execute().use { resp ->
                        resp.code to resp.body?.string().orEmpty()
                    }
                }
            }
            outcome.fold(
                onSuccess = { (code, body) ->
                    when (code) {
                        in 200..299 -> {
                            val token = runCatching { JSONObject(body).optString("access_token") }.getOrDefault("")
                            if (token.isNotBlank()) {
                                apiKeyStore.saveApiKey(REMOTE_TOKEN_KEYSTORE_ID, token)
                            }
                            apiKeyStore.saveApiKey(ROOM_PIN_KEYSTORE_ID, effectivePin)
                            _statusMessage.value = AppLanguage.t(
                                "✅ Berhasil join Room $cleanRoom (token sesi disimpan di Keystore)",
                                "✅ Joined Room $cleanRoom (session token stored in Keystore)",
                            )
                        }
                        429 -> _statusMessage.value = AppLanguage.t(
                            "🔒 Terkunci sementara (5x gagal PIN dalam 15 menit). Coba lagi nanti.",
                            "🔒 Locked out (5 failed PIN attempts in 15 min). Try again later.",
                        )
                        401, 403 -> _statusMessage.value = AppLanguage.t(
                            "❌ PIN Room salah",
                            "❌ Invalid Room PIN",
                        )
                        404 -> _statusMessage.value = AppLanguage.t(
                            "⚠️ Room tidak ditemukan atau belum ada PIN di server",
                            "⚠️ Room not found or PIN not configured on server",
                        )
                        else -> _statusMessage.value = AppLanguage.t(
                            "⚠️ Server merespons HTTP $code",
                            "⚠️ Server responded HTTP $code",
                        )
                    }
                },
                onFailure = {
                    _statusMessage.value = AppLanguage.t(
                        "❌ Gagal menghubungi $base/api/v1/auth/room/join",
                        "❌ Could not reach $base/api/v1/auth/room/join",
                    )
                },
            )
        }
    }

    fun reseedSampleData() {
        viewModelScope.launch {
            seedDataInitializer.seedSampleWorkspace()
            _statusMessage.value = AppLanguage.t("Data contoh (3 manusia, 10 agen, channel, tiket) berhasil dimuat", "Sample data (3 humans, 10 agents, channels, tickets) loaded")
        }
    }

    fun clearAllAgents() {
        viewModelScope.launch {
            agentDao.allAgentsOnce().forEach {
                adapterRegistry.unregister(it.id)
                apiKeyStore.deleteApiKey(it.id)
                webViewSessionManager.clearAccountSession(it.id, removeMetadata = true)
            }
            agentDao.deleteAll()
            auditLogDao.insert(
                AuditLogEntity(
                    id = UUID.randomUUID().toString(),
                    action = "workspace.agents_cleared",
                    actorId = "Owner",
                    targetId = "",
                    targetType = "room",
                    detail = AppLanguage.t("Semua slot agen dikosongkan (0/20)", "All agent slots cleared (0/20)"),
                    createdAtMillis = System.currentTimeMillis(),
                ),
            )
            _statusMessage.value = AppLanguage.t("Semua slot agen dikosongkan (0/20)", "All agent slots cleared (0/20)")
        }
    }
}
