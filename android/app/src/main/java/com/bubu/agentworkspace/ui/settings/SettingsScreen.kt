package com.bubu.agentworkspace.ui.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.bubu.agentworkspace.ui.wallpaper.WallpaperOption
import com.bubu.agentworkspace.ui.wallpaper.Wallpapers
import com.bubu.agentworkspace.ui.wallpaper.rememberWallpaperBitmap
import com.bubu.agentworkspace.ui.wallpaper.translucentCardColors
import java.text.DateFormat
import java.util.Date

/**
 * Settings screen (audit v1.1 priority #4):
 * - Language switcher (Bahasa Indonesia / English)
 * - Workspace Mode (Solo vs Remote via Tailscale + Room ID + 4-digit PIN + /health check)
 * - Network, per-agent Proxy summary, and VPN / Public IP verification
 * - Morning Briefing schedule (HH:mm WIB + Run Now)
 * - Sample workspace seed / reset + live Solo Audit Log stream
 */
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onOpenNotebook: () -> Unit,
    onOpenSkills: (() -> Unit)? = null,
    onOpenEnterprise: (() -> Unit)? = null,
    onOpenNetwork: (() -> Unit)? = null,
    onOpenSession: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val prefs by viewModel.prefs.collectAsState()
    val proxyCount by viewModel.proxyAgentCount.collectAsState()
    val auditLogs by viewModel.auditLogs.collectAsState()
    val statusMessage by viewModel.statusMessage.collectAsState()
    val networkReport by viewModel.networkReport.collectAsState()
    val state by viewModel.state.collectAsState()
    val powerReport by viewModel.powerReport.collectAsState()
    val powerBusy by viewModel.powerBusy.collectAsState()

    // "system" follows the phone locale (Indonesian on Jimmy's phone).
    val isId = LanguageSettings.isIndonesian(state.language)
    var mode by remember(prefs.workspaceMode) { mutableStateOf(prefs.workspaceMode) }
    var serverUrl by remember(prefs.remoteServerUrl) { mutableStateOf(prefs.remoteServerUrl) }
    var roomId by remember(prefs.remoteRoomId) { mutableStateOf(prefs.remoteRoomId) }
    var roomPin by remember { mutableStateOf("") }
    var briefingEnabled by remember(prefs.briefingEnabled) { mutableStateOf(prefs.briefingEnabled) }
    var briefingTime by remember(prefs.briefingTimeWib) { mutableStateOf(prefs.briefingTimeWib) }

    LaunchedEffect(prefs) {
        mode = prefs.workspaceMode
        serverUrl = prefs.remoteServerUrl
        roomId = prefs.remoteRoomId
        briefingEnabled = prefs.briefingEnabled
        briefingTime = prefs.briefingTimeWib
    }

    Box(modifier, contentAlignment = Alignment.TopCenter) {
    LazyColumn(
        modifier = Modifier.widthIn(max = 1024.dp).fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(
                if (isId) "Pengaturan" else "Settings",
                style = MaterialTheme.typography.headlineSmall,
            )
            statusMessage?.let {
                Spacer(Modifier.height(4.dp))
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
            state.notice?.let {
                Spacer(Modifier.height(4.dp))
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
        }

        // 1. Language (System / ID / EN)
        item {
            Card(Modifier.fillMaxWidth(), colors = translucentCardColors()) {
                Column(Modifier.padding(12.dp)) {
                    Text(if (isId) "Bahasa" else "Language", style = MaterialTheme.typography.titleMedium)
                    LanguageOption("system", if (isId) "Ikuti sistem" else "System default", state.language) { viewModel.setLanguage(it) }
                    LanguageOption("id", if (isId) "Bahasa Indonesia" else "Bahasa Indonesia", state.language) { viewModel.setLanguage(it) }
                    LanguageOption("en", if (isId) "English" else "English", state.language) { viewModel.setLanguage(it) }
                    Text(
                        if (isId) "Berlaku tanpa memulai ulang aplikasi, di semua layar." else "Applies without restarting the app, on every screen.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        // 1b. Wallpaper latar (v1.2.2): 20 pilihan + tanpa wallpaper +
        // slider opacity. Grid adaptif: jumlah kolom mengikuti lebar
        // layar (HP kecil 3 kolom, tablet lebih banyak).
        item {
            Card(Modifier.fillMaxWidth(), colors = translucentCardColors()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (isId) "Wallpaper Latar" else "Background Wallpaper",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        if (isId) "Gambar samar tipis-tipis di belakang semua layar. Ketuk untuk memilih."
                        else "A faint image behind every screen. Tap to choose.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        val columns = (maxWidth / 104.dp).toInt().coerceIn(3, 8)
                        val cells: List<WallpaperOption?> = listOf(null) + Wallpapers.ALL
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            cells.chunked(columns).forEach { rowCells ->
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    rowCells.forEach { option ->
                                        WallpaperCell(
                                            option = option,
                                            selected = prefs.wallpaperId == (option?.id ?: Wallpapers.NONE_ID),
                                            isId = isId,
                                            modifier = Modifier.weight(1f),
                                            onClick = { viewModel.setWallpaper(option?.id ?: Wallpapers.NONE_ID) },
                                        )
                                    }
                                    repeat(columns - rowCells.size) { Spacer(Modifier.weight(1f)) }
                                }
                            }
                        }
                    }
                    var opacityLocal by remember(prefs.wallpaperOpacity) {
                        mutableStateOf(prefs.wallpaperOpacity)
                    }
                    Text(
                        (if (isId) "Kejelasan wallpaper: " else "Wallpaper opacity: ") +
                            "${(opacityLocal * 100).toInt()}%",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Slider(
                        value = opacityLocal,
                        onValueChange = {
                            opacityLocal = it
                            viewModel.setWallpaperOpacity(it)
                        },
                        valueRange = 0f..Wallpapers.MAX_OPACITY,
                        steps = 15,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        if (isId) "0% = tidak terlihat, 55% = jelas tapi tetap samar (bawaan), 80% = paling jelas."
                        else "0% = invisible, 55% = clear yet faint (default), 80% = clearest.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        // 2. Solo / Remote (Tailscale) / Custom Server Mode (spec 1.txt §2)
        item {
            Card(Modifier.fillMaxWidth(), colors = translucentCardColors()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (isId) "Mode Ruang Kerja (Solo / Remote / Custom)" else "Workspace Mode (Solo / Remote / Custom)",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = mode == "SOLO",
                            onClick = { mode = "SOLO" },
                            label = { Text("Solo", maxLines = 1) },
                            modifier = Modifier.weight(1f),
                        )
                        FilterChip(
                            selected = mode == "REMOTE",
                            onClick = { mode = "REMOTE" },
                            label = { Text("Tailscale", maxLines = 1) },
                            modifier = Modifier.weight(1f),
                        )
                        FilterChip(
                            selected = mode == "CUSTOM",
                            onClick = { mode = "CUSTOM" },
                            label = { Text(if (isId) "URL Kustom" else "Custom URL", maxLines = 1) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (mode == "REMOTE" || mode == "CUSTOM") {
                        OutlinedTextField(
                            value = serverUrl,
                            onValueChange = { serverUrl = it },
                            label = {
                                Text(
                                    if (mode == "CUSTOM") {
                                        if (isId) "URL Dasar Server Kustom (https://...)" else "Custom Server Base URL (https://...)"
                                    } else {
                                        if (isId) "URL Server FastAPI (Tailscale)" else "FastAPI Server URL (Tailscale)"
                                    },
                                )
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = roomId,
                            onValueChange = { roomId = it },
                            label = { Text(if (isId) "ID Ruangan" else "Room ID") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = roomPin,
                            onValueChange = { if (it.length <= 4) roomPin = it },
                            label = {
                                Text(
                                    when {
                                        viewModel.hasRemotePin() && isId -> "PIN Room 4 Digit (tersimpan di Keystore)"
                                        viewModel.hasRemotePin() -> "4-Digit Room PIN (saved in Keystore)"
                                        isId -> "PIN Room 4 Digit"
                                        else -> "4-Digit Room PIN"
                                    },
                                )
                            },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    viewModel.saveWorkspaceMode(mode, serverUrl, roomId, roomPin)
                                    roomPin = ""
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(if (isId) "Simpan" else "Save", maxLines = 1)
                            }
                            OutlinedButton(
                                onClick = { viewModel.testRemoteConnection(serverUrl) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(if (isId) "Tes /health" else "Test /health", maxLines = 1)
                            }
                        }
                        OutlinedButton(
                            onClick = {
                                viewModel.joinRemoteRoom(serverUrl, roomId, roomPin)
                                roomPin = ""
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                if (isId) "Gabung Ruangan dengan PIN (Argon2)" else "Join Room with PIN (Argon2)",
                                maxLines = 1,
                            )
                        }
                    } else {
                        Text(
                            if (isId) "Mode Solo menyimpan seluruh data di perangkat (SQLite/Room) dan kunci API di Android Keystore."
                            else "Solo Mode keeps all data locally in Room and API keys in Android Keystore.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Button(onClick = { viewModel.saveWorkspaceMode("SOLO", serverUrl, roomId, "") }) {
                            Text(if (isId) "Aktifkan Mode Solo" else "Use Solo Mode")
                        }
                    }
                }
            }
        }

        // 2b. Notebook (v1.2) — AI-append default + open the Notebook screen
        item {
            Card(Modifier.fillMaxWidth(), colors = translucentCardColors()) {
                Column(Modifier.padding(12.dp)) {
                    Text(if (isId) "Buku Catatan Global" else "Global Notebook", style = MaterialTheme.typography.titleMedium)
                    Text(if (isId) "Catatan Markdown bersama untuk semua ruangan. AI hanya boleh menambah bila \"tambah oleh AI\" menyala; menulis ulang dan menghapus butuh konfirmasi Master." else "Shared Markdown notes for all rooms. AI may append only when \"AI append\" is on; rewrite and delete need your confirmation.", style = MaterialTheme.typography.bodySmall)
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                        Text(if (isId) "Tambah oleh AI diizinkan secara bawaan untuk catatan baru" else "AI append allowed by default for new notes", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        Switch(checked = state.notebookAiAppendDefault, onCheckedChange = { viewModel.setNotebookAiAppendDefault(it) })
                    }
                    Button(onClick = onOpenNotebook, modifier = Modifier.padding(top = 8.dp)) {
                        Text(if (isId) "Buka Buku Catatan" else "Open Notebook")
                    }
                }
            }
        }

        if (onOpenSkills != null) {
            item {
                Card(Modifier.fillMaxWidth(), colors = translucentCardColors()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(if (isId) "Keahlian & Prompt Peran" else "Skills & Role Prompts", style = MaterialTheme.typography.titleMedium)
                        Text(if (isId) "Template prompt bersama (tidak pernah kode, tidak pernah kredensial) dan prompt peran per agen." else "Shared prompt templates (never code, never credentials) and per-agent role prompts.", style = MaterialTheme.typography.bodySmall)
                        Button(onClick = onOpenSkills, modifier = Modifier.padding(top = 8.dp)) {
                            Text(if (isId) "Buka Keahlian" else "Open Skills")
                        }
                    }
                }
            }
        }

        if (onOpenEnterprise != null) {
            item {
                Card(Modifier.fillMaxWidth(), colors = translucentCardColors()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(if (isId) "Fitur Enterprise" else "Enterprise Features", style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (isId) "Cadangan terenkripsi & sinkron LAN, kumpulan proxy, cookie sesi, notifikasi terjadwal, persetujuan otomatis & keamanan, Agen API Eksternal."
                            else "Encrypted backup & LAN sync, proxy pool, session cookies, scheduled notifications, auto-approve & safety, External API Agents.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Button(onClick = onOpenEnterprise, modifier = Modifier.padding(top = 8.dp)) {
                            Text(if (isId) "Buka Enterprise" else "Open Enterprise")
                        }
                    }
                }
            }
        }

        if (onOpenNetwork != null) {
            item {
                Card(Modifier.fillMaxWidth(), colors = translucentCardColors()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(if (isId) "Jaringan" else "Network", style = MaterialTheme.typography.titleMedium)
                        Text(if (isId) "Cek IP publik (lewat proxy agen bila diatur) dan status VPN. VPN masih penanda tempat — tidak ada terowongan yang dibuat." else "Check the public IP (through an agent proxy when one is set) and VPN status. VPN is a placeholder — no tunnel is created.", style = MaterialTheme.typography.bodySmall)
                        Button(onClick = onOpenNetwork, modifier = Modifier.padding(top = 8.dp)) {
                            Text(if (isId) "Buka Jaringan" else "Open Network")
                        }
                    }
                }
            }
        }

        // 3. Proxy, VPN & IP Check
        item {
            Card(Modifier.fillMaxWidth(), colors = translucentCardColors()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        if (isId) "Jaringan, Proxy & Cek VPN/IP" else "Network, Proxy & VPN/IP Check",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        if (isId) "Agen dengan proxy kustom: $proxyCount akun (atur proxy per akun lewat Dashboard → Edit / Kunci)."
                        else "Agents with custom proxy: $proxyCount (configure per-account proxy in Dashboard → Edit / Key).",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    networkReport?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                    OutlinedButton(onClick = { viewModel.checkVpnAndPublicIp(context) }) {
                        Text(if (isId) "Cek Status VPN & IP Publik" else "Check VPN & Public IP")
                    }
                }
            }
        }

        // 4. Morning Briefing Schedule (WIB)
        item {
            Card(Modifier.fillMaxWidth(), colors = translucentCardColors()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (isId) "Ringkasan Pagi (WIB)" else "Morning Briefing (WIB)", style = MaterialTheme.typography.titleMedium)
                        Switch(checked = briefingEnabled, onCheckedChange = { briefingEnabled = it })
                    }
                    OutlinedTextField(
                        value = briefingTime,
                        onValueChange = { briefingTime = it },
                        label = { Text(if (isId) "Jam ringkasan (HH:mm WIB)" else "Briefing time (HH:mm WIB)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { viewModel.saveBriefingSchedule(context, briefingEnabled, briefingTime) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(if (isId) "Simpan Jadwal" else "Save Schedule")
                        }
                        OutlinedButton(
                            onClick = { viewModel.runBriefingNow(context) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(if (isId) "Kirim Sekarang" else "Post Now")
                        }
                    }
                }
            }
        }

        // 4b. Per-room briefing times (v1.2)
        item {
            Card(Modifier.fillMaxWidth(), colors = translucentCardColors()) {
                Column(Modifier.padding(12.dp)) {
                    Text(if (isId) "Ringkasan pagi per ruangan" else "Morning briefing", style = MaterialTheme.typography.titleMedium)
                    Text(if (isId) "Satu jadwal per ruangan (HH:mm WIB). Ringkasannya sendiri dibuat oleh fitur ringkasan yang sudah ada." else "One schedule per room (HH:mm WIB). The briefing itself is built by the existing BriefingUseCase.", style = MaterialTheme.typography.bodySmall)
                    if (state.briefingRows.isEmpty()) {
                        Text(if (isId) "Belum ada ruangan — buat kanal dulu di Office." else "No rooms yet — create a channel in Office first.", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        items(state.briefingRows, key = { it.roomId }) { row ->
            BriefingRowCard(row, isId = isId, onSave = { enabled, time -> viewModel.setBriefing(row.roomId, enabled, time) })
        }

        // 5. Seed / Reset Workspace Data
        item {
            Card(Modifier.fillMaxWidth(), colors = translucentCardColors()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (isId) "Data Contoh Ruang Kerja" else "Sample Workspace Data",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { viewModel.reseedSampleData() },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(if (isId) "Muat Data Contoh" else "Load Sample Data")
                        }
                        OutlinedButton(
                            onClick = { viewModel.clearAllAgents() },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(if (isId) "Kosongkan Agen" else "Clear Agents")
                        }
                    }
                }
            }
        }

        // 6. Solo Audit Log Stream
        item {
            Text(
                if (isId) "Catatan Audit Terbaru (${auditLogs.size})" else "Recent Audit Log (${auditLogs.size})",
                style = MaterialTheme.typography.titleMedium,
            )
        }
        items(auditLogs, key = { it.id }) { log ->
            Card(Modifier.fillMaxWidth(), colors = translucentCardColors()) {
                Column(Modifier.padding(10.dp)) {
                    Text(
                        "${log.action} • ${log.actorId} • ${DateFormat.getTimeInstance().format(Date(log.createdAtMillis))}",
                        style = MaterialTheme.typography.labelSmall,
                    )
                    Text(log.detail, style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        // 7. App Lock shortcut (v1.2) — the toggle itself lives on Session
        item {
            Card(Modifier.fillMaxWidth(), colors = translucentCardColors()) {
                Column(Modifier.padding(12.dp)) {
                    Text(if (isId) "Kunci Aplikasi" else "App Lock", style = MaterialTheme.typography.titleMedium)
                    Text(if (isId) "Sakelar Kunci Aplikasi ada di layar Session — tidak diduplikasi di sini." else "The App Lock toggle lives on the Session screen — it is not duplicated here.", style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = onOpenSession, modifier = Modifier.padding(top = 8.dp)) {
                        Text(if (isId) "Buka Session" else "Open Session")
                    }
                }
            }
        }

        // 7b. v1.6 Power: update check + diagnostics
        item {
            Card(Modifier.fillMaxWidth(), colors = translucentCardColors()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (isId) "Update & Diagnostik" else "Update & Diagnostics", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (isId) "Cek versi baru di GitHub Releases (unduh manual, tidak auto-install) dan periksa jaringan, penyimpanan, serta kesiapan API key tiap agen."
                        else "Check GitHub Releases for a new version (manual download, never auto-install) and self-check network, storage, and each agent's API-key readiness.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { viewModel.checkForUpdate() },
                            enabled = !powerBusy,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) { Text(if (isId) "Cek Update" else "Check Update", maxLines = 1) }
                        OutlinedButton(
                            onClick = { viewModel.runDiagnostics(context) },
                            enabled = !powerBusy,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) { Text(if (isId) "Diagnostik" else "Diagnostics", maxLines = 1) }
                    }
                    powerReport?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }

        // 8. About (v1.2)
        item {
            Card(Modifier.fillMaxWidth(), colors = translucentCardColors()) {
                Column(Modifier.padding(12.dp)) {
                    Text(if (isId) "Tentang" else "About", style = MaterialTheme.typography.titleMedium)
                    Text(if (isId) "Agent Workspace v1.6.0" else "Agent Workspace v1.6.0", style = MaterialTheme.typography.bodyMedium)
                    Text(if (isId) "Design by Jimmy x Muse" else "Design by Jimmy x Muse", style = MaterialTheme.typography.bodySmall)
                    Text("https://github.com/switchchange/Agent-Workspace", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
    }
}

@Composable
private fun LanguageOption(value: String, label: String, selected: String, onSelect: (String) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        RadioButton(selected = selected == value, onClick = { onSelect(value) })
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}


@Composable
private fun WallpaperCell(
    option: WallpaperOption?,
    selected: Boolean,
    isId: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val borderColor = if (selected) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.outlineVariant
    Column(
        modifier
            .clip(RoundedCornerShape(10.dp))
            .border(if (selected) 3.dp else 1.dp, borderColor, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(0.62f)
                .clip(RoundedCornerShape(7.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            if (option == null) {
                Text("—", style = MaterialTheme.typography.headlineMedium)
            } else {
                val bitmap = rememberWallpaperBitmap(option.assetPath, maxWidthPx = 256)
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = if (isId) option.nameId else option.nameEn,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                    )
                }
            }
            if (selected) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(4.dp)
                        .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(50))
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    Text(
                        "✓",
                        color = MaterialTheme.colorScheme.onPrimary,
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
        Text(
            when {
                option == null -> if (isId) "Tanpa wallpaper" else "No wallpaper"
                isId -> "${option.id}. ${option.nameId}"
                else -> "${option.id}. ${option.nameEn}"
            },
            style = MaterialTheme.typography.labelSmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun BriefingRowCard(row: BriefingRow, isId: Boolean, onSave: (Boolean, String) -> Unit) {
    var enabled by remember(row.roomId, row.enabled) { mutableStateOf(row.enabled) }
    var time by remember(row.roomId, row.timeWib) { mutableStateOf(row.timeWib) }
    Card(Modifier.fillMaxWidth().padding(bottom = 8.dp), colors = translucentCardColors()) {
        Column(Modifier.padding(12.dp)) {
            Text(row.roomName, style = MaterialTheme.typography.titleSmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (isId) "Ringkasan pagi" else "Briefing", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                Switch(checked = enabled, onCheckedChange = { enabled = it })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = time,
                    onValueChange = { time = it },
                    label = { Text(if (isId) "Jam (HH:mm WIB)" else "Time (HH:mm WIB)") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = { onSave(enabled, time) }, modifier = Modifier.padding(start = 8.dp)) { Text(if (isId) "Simpan" else "Save") }
            }
        }
    }
}
