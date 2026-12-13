package com.bubu.agentworkspace.ui.enterprise

import android.Manifest
import android.graphics.Bitmap
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.bubu.agentworkspace.data.local.entity.AgentEntity
import com.bubu.agentworkspace.ui.wallpaper.translucentCardColors
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.text.DateFormat
import java.util.Date

/**
 * Enterprise v1.5 screen (Settings -> Enterprise): encrypted backup &
 * LAN sync, proxy pool, cookie import/export, scheduled notifications,
 * auto-approve & safety rules, external API agent test. Skills library
 * lives in Settings -> Skills (duplicate/assign there).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EnterpriseScreen(viewModel: EnterpriseViewModel, isIndonesian: Boolean = true, modifier: Modifier = Modifier) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    fun t(id: String, en: String) = if (isIndonesian) id else en

    // v1.5.1 poin 2: Enterprise dibagi per bagian lewat chip yang
    // bisa digeser mendatar — satu bagian tampil sekali waktu,
    // jadi di HP tidak scroll sangat jauh. Semua fungsi tetap sama.
    var section by remember { mutableStateOf(0) }
    var passphrase by remember { mutableStateOf("") }
    var lanCodeInput by remember { mutableStateOf("") }
    var pendingExport by remember { mutableStateOf<ByteArray?>(null) }
    var pendingImportPass by remember { mutableStateOf("") }

    // v1.5.2 poin 1: SEMUA isian form tiap bagian diangkat ke tingkat
    // layar (bukan di dalam if(section==...)), jadi pindah chip lalu
    // kembali tidak menghilangkan isian yang belum disimpan. Nilai
    // sensitif (passphrase, kata sandi proxy, cookie) hanya hidup di
    // memori layar ini: tidak di-log, tidak disimpan permanen tanpa
    // aksi simpan Master, dan hilang saat layar ditutup.
    var pName by remember { mutableStateOf("") }
    var pType by remember { mutableStateOf("HTTP") }
    var pHost by remember { mutableStateOf("") }
    var pPort by remember { mutableStateOf("") }
    var pUser by remember { mutableStateOf("") }
    var pPass by remember { mutableStateOf("") }
    // Pilihan agen per kartu proxy (proxyId -> agentId).
    var proxyAssignAgentId by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var cookieInput by remember { mutableStateOf("") }
    var cookiePicked by remember { mutableStateOf<AgentEntity?>(null) }
    var confirmCopy by remember { mutableStateOf(false) }
    var showCookie by remember { mutableStateOf(false) }
    var nTitle by remember { mutableStateOf("") }
    var nBody by remember { mutableStateOf("") }
    var nDelay by remember { mutableStateOf("60") }
    var nDaily by remember { mutableStateOf(false) }
    // null = belum diedit Master, pakai nilai tersimpan dari state.
    var keywordsEdit by remember { mutableStateOf<String?>(null) }
    val keywords = keywordsEdit ?: state.dangerKeywordsCsv

    val createDoc = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val bytes = pendingExport
        if (uri != null && bytes != null) {
            runCatching { context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } }
        }
        pendingExport = null
    }
    val openDoc = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val bytes = runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
            if (bytes != null) viewModel.importBackup(bytes, pendingImportPass)
        }
    }
    val scanQr = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.let { lanCodeInput = it }
    }
    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            Modifier.widthIn(max = 1024.dp).fillMaxWidth().fillMaxHeight().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(t("Fitur Enterprise", "Enterprise Features"), style = MaterialTheme.typography.headlineSmall)
                state.notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
                state.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                if (state.busy) Text(t("Memproses…", "Working…"), style = MaterialTheme.typography.bodySmall)
            }

            item {
                val sections = listOf(
                    t("Cadangan & Sinkron", "Backup & Sync"),
                    t("Proxy", "Proxy"),
                    t("Cookie", "Cookie"),
                    t("Notifikasi", "Notifications"),
                    t("Persetujuan Otomatis", "Auto-Approve"),
                    t("Agen Eksternal", "External Agent"),
                    t("Keahlian", "Skills"),
                )
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    sections.forEachIndexed { index, label ->
                        FilterChip(
                            selected = section == index,
                            onClick = { section = index },
                            label = { Text(label, maxLines = 1) },
                            modifier = Modifier.heightIn(min = 48.dp),
                        )
                    }
                }
                Text(
                    t("Geser chip untuk bagian lain ›", "Swipe chips for other sections ›"),
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            // 1. Backup & LAN sync
            if (section == 0) item {
                SectionCard(t("1. Cadangan Terenkripsi & Sinkron LAN", "1. Encrypted Backup & LAN Sync")) {
                    Text(
                        t(
                            "Seluruh database + akun + sesi + kunci API/cookie diekspor jadi satu berkas AES-256-GCM yang dilindungi kata sandi cadangan Master (min. 8 karakter). Tanpa kata sandi itu berkas tidak bisa dibuka, termasuk oleh kami. Simpan kata sandinya terpisah!",
                            "Whole database + accounts + sessions + API keys/cookies exported as one AES-256-GCM file protected by your passphrase (min. 8 characters). Without it the file cannot be opened, by anyone. Store the passphrase separately!",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = passphrase, onValueChange = { passphrase = it },
                        label = { Text(t("Kata sandi cadangan (passphrase)", "Passphrase")) },
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            viewModel.exportBackup(passphrase) { bytes ->
                                pendingExport = bytes
                                createDoc.launch("agent-workspace-backup.awbk")
                            }
                        }) { Text(t("Ekspor cadangan", "Export backup")) }
                        OutlinedButton(onClick = {
                            pendingImportPass = passphrase
                            openDoc.launch(arrayOf("*/*"))
                        }) { Text(t("Impor cadangan", "Import backup")) }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        t("Sinkron LAN: perangkat pengirim menekan Host, penerima pindai QR atau ketik kode manual (Wi-Fi sama, berlaku 5 menit, paket tetap terenkripsi kata sandi cadangan).",
                          "LAN sync: sender taps Host, receiver scans the QR or types the code manually (same Wi-Fi, valid 5 minutes, bundle stays passphrase-encrypted)."),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { viewModel.startLanHost(passphrase) }) { Text(t("Jadi pengirim (Host)", "Host (send)")) }
                        OutlinedButton(onClick = {
                            scanQr.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt(t("Pindai QR sinkron LAN", "Scan LAN sync QR")))
                        }) { Text(t("Pindai QR", "Scan QR")) }
                    }
                    state.lanCode?.let { code ->
                        Text(t("Kode manual: $code", "Manual code: $code"), style = MaterialTheme.typography.bodySmall)
                        remember(code) { qrBitmap(code) }?.let { bmp ->
                            Image(bmp.asImageBitmap(), contentDescription = "QR", modifier = Modifier.size(220.dp))
                        }
                    }
                    OutlinedTextField(
                        value = lanCodeInput, onValueChange = { lanCodeInput = it },
                        label = { Text(t("Kode LAN (host:port:token)", "LAN code (host:port:token)")) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(onClick = { viewModel.fetchLan(lanCodeInput, passphrase) }) {
                        Text(t("Ambil & pulihkan dari LAN", "Fetch & restore from LAN"))
                    }
                    OutlinedButton(onClick = { viewModel.selfTestBackup() }) {
                        Text(t("Verifikasi integritas backup (dummy, aman)", "Verify backup integrity (dummy, safe)"))
                    }
                }
            }

            // 2. Proxy pool
            if (section == 1) item {
                SectionCard(t("2. Kumpulan Proxy", "2. Proxy Pool")) {
                    Text(
                        t("Proxy HTTP/SOCKS5 bersama. Kata sandi tersimpan terenkripsi di Keystore, tidak tampil. Pasang ke agen tertentu; panggilan API agen itu lewat proxy ini. Proxy WebView bersifat global selama agen aktif (batasan AndroidX).",
                          "Shared HTTP/SOCKS5 proxies. Passwords are Keystore-encrypted, never shown. Assign per agent; that agent's API calls use it. WebView proxy is global while the agent is active (AndroidX limitation)."),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(pName, { pName = it }, label = { Text(t("Nama", "Name")) }, modifier = Modifier.weight(1f))
                        OutlinedTextField(pType, { pType = it }, label = { Text("HTTP/SOCKS5") }, modifier = Modifier.weight(1f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(pHost, { pHost = it }, label = { Text(t("Host (alamat server)", "Host")) }, modifier = Modifier.weight(2f))
                        OutlinedTextField(pPort, { pPort = it }, label = { Text(t("Port", "Port")) }, modifier = Modifier.weight(1f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(pUser, { pUser = it }, label = { Text(t("Nama pengguna", "Username")) }, modifier = Modifier.weight(1f))
                        OutlinedTextField(pPass, { pPass = it }, label = { Text(t("Kata sandi", "Password")) },
                            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.weight(1f))
                    }
                    Button(onClick = {
                        viewModel.addProxy(pName, pType, pHost, pPort, pUser, pPass)
                        pPass = ""
                    }) { Text(t("Tambah proxy", "Add proxy")) }
                }
            }
            if (section == 1) items(state.proxies, key = { it.id }) { proxy ->
                SectionCard("${proxy.name} • ${proxy.type} ${proxy.host}:${proxy.port}") {
                    Text(
                        t("Kesehatan: ${if (proxy.lastHealthOk == true) "sehat" else if (proxy.lastHealthOk == false) "tidak sehat" else "belum dites"} • Exit IP ${proxy.lastExitIp ?: "-"} • ${proxy.lastLatencyMs ?: "-"} ms",
                          "Health: ${if (proxy.lastHealthOk == true) "healthy" else if (proxy.lastHealthOk == false) "unhealthy" else "untested"} • Exit IP ${proxy.lastExitIp ?: "-"} • ${proxy.lastLatencyMs ?: "-"} ms"),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { viewModel.testProxy(proxy) }) { Text(t("Tes proxy", "Test proxy")) }
                        OutlinedButton(onClick = { viewModel.applyWebViewProxy(proxy) }) { Text(t("Pakai di WebView", "Use in WebView")) }
                        OutlinedButton(onClick = { viewModel.deleteProxy(proxy) }) { Text(t("Hapus", "Delete")) }
                    }
                    AgentPicker(state.agents, isIndonesian, t("Pasang ke agen", "Assign to agent"),
                        selectedId = proxyAssignAgentId[proxy.id],
                        onSelectedChange = { agent ->
                            proxyAssignAgentId = proxyAssignAgentId + (proxy.id to agent.id)
                        }) { agent ->
                        viewModel.assignProxy(agent, proxy)
                    }
                }
            }
            if (section == 1) item {
                OutlinedButton(onClick = { viewModel.applyWebViewProxy(null) }) {
                    Text(t("Matikan proxy WebView", "Clear WebView proxy"))
                }
            }

            // 3. Cookie import/export
            if (section == 2) item {
                SectionCard(t("3. Impor/Ekspor Cookie Sesi", "3. Session Cookie Import/Export")) {
                    Text(
                        t("⚠️ Cookie = kunci masuk akun tanpa password. Sangat sensitif: jangan bagikan, jangan tempel di chat. Tersimpan terenkripsi.",
                          "⚠️ A cookie is a login key without a password. Highly sensitive: never share it, never paste it in chat. Stored encrypted."),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                    )
                    AgentPicker(state.agents.filter { it.provider == "MUSE_WEB" }, isIndonesian,
                        t("Agen WebView", "WebView agent"),
                        selectedId = cookiePicked?.id,
                        onSelectedChange = { cookiePicked = it }) { cookiePicked = it }
                    cookiePicked?.let { agent ->
                        Text(agent.name, style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { showCookie = false; viewModel.exportCookie(agent) }) {
                                Text(t("Ekspor cookie", "Export cookie"))
                            }
                        }
                        state.cookieExport?.let { cookie ->
                            Text(
                                if (showCookie) cookie else "•••••••••••••••• (${cookie.count { it == '=' }} ${t("pasang", "pairs")})",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { showCookie = !showCookie }) {
                                    Text(if (showCookie) t("Sembunyikan", "Hide") else t("Tampilkan", "Show"))
                                }
                                OutlinedButton(onClick = { confirmCopy = true }) { Text(t("Salin", "Copy")) }
                                OutlinedButton(onClick = { viewModel.clearCookieExport(); showCookie = false }) {
                                    Text(t("Bersihkan", "Clear"))
                                }
                            }
                            if (confirmCopy) {
                                AlertDialog(
                                    onDismissRequest = { confirmCopy = false },
                                    title = { Text(t("Salin cookie?", "Copy cookie?")) },
                                    text = { Text(t("Siapa pun yang memegang string ini bisa masuk akun tersebut. Lanjutkan?", "Anyone holding this string can enter that account. Continue?")) },
                                    confirmButton = {
                                        TextButton(onClick = {
                                            clipboard.setText(AnnotatedString(cookie)); confirmCopy = false
                                        }) { Text(t("Ya, salin", "Yes, copy")) }
                                    },
                                    dismissButton = {
                                        TextButton(onClick = { confirmCopy = false }) { Text(t("Batal", "Cancel")) }
                                    },
                                )
                            }
                        }
                        OutlinedTextField(
                            value = cookieInput, onValueChange = { cookieInput = it },
                            label = { Text(t("Tempel cookie (nama=nilai; ...)", "Paste cookie (name=value; ...)")) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(onClick = { viewModel.importCookie(agent, cookieInput); cookieInput = "" }) {
                            Text(t("Impor cookie (masuk instan)", "Import cookie (instant login)"))
                        }
                    }
                }
            }

            // 4. Scheduled notifications
            if (section == 3) item {
                SectionCard(t("4. Notifikasi Terjadwal", "4. Scheduled Notifications")) {
                    Text(
                        t("Pengingat tugas/balasan agen lewat WorkManager, selamat dari mulai ulang perangkat. Aplikasi akan meminta izin notifikasi.",
                          "Task/agent-reply reminders via WorkManager, survive reboot. The app will ask for notification permission."),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(nTitle, { nTitle = it }, label = { Text(t("Judul", "Title")) }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(nBody, { nBody = it }, label = { Text(t("Isi", "Body")) }, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(nDelay, { nDelay = it }, label = { Text(t("Jeda (menit)", "Delay (minutes)")) }, modifier = Modifier.weight(1f))
                        Text(t("Harian", "Daily"), style = MaterialTheme.typography.bodySmall)
                        Switch(checked = nDaily, onCheckedChange = { nDaily = it })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
                            viewModel.addNotification(nTitle, nBody, nDelay, nDaily)
                        }) { Text(t("Jadwalkan", "Schedule")) }
                        OutlinedButton(onClick = {
                            if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
                            viewModel.testNotification10s()
                        }) { Text(t("Tes 10 detik", "Test in 10s")) }
                    }
                }
            }
            if (section == 3) items(state.notifications, key = { it.id }) { item ->
                SectionCard(item.title) {
                    Text(
                        "${DateFormat.getDateTimeInstance().format(Date(item.triggerAtMillis))}" +
                            if (item.repeatDaily) t(" • harian", " • daily") else "",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (item.body.isNotBlank()) Text(item.body, style = MaterialTheme.typography.bodySmall)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Switch(checked = item.enabled, onCheckedChange = { viewModel.toggleNotification(item, it) })
                        OutlinedButton(onClick = { viewModel.deleteNotification(item) }) { Text(t("Hapus", "Delete")) }
                    }
                }
            }

            // 5. Auto-approve & safety
            if (section == 4) item {
                SectionCard(t("5. Persetujuan Otomatis & Aturan Keamanan", "5. Auto-Approve & Safety Rules")) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(t("Persetujuan Otomatis (Auto-Approve)", "Auto-Approve"), style = MaterialTheme.typography.titleSmall)
                            Text(
                                t("Bawaan mati. Nyala = tugas risiko rendah otomatis disetujui. Kata bahaya SELALU wajib persetujuan manual manusia. Semua keputusan tercatat di catatan audit.",
                                  "Default off. On = low-risk tasks auto-approved. Danger keywords ALWAYS need human approval. Every decision is audit-logged."),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Switch(checked = state.autoApprove, onCheckedChange = { viewModel.setAutoApprove(it) })
                    }
                    OutlinedTextField(
                        value = keywords, onValueChange = { keywordsEdit = it },
                        label = { Text(t("Kata bahaya (pisah koma)", "Danger keywords (comma separated)")) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(onClick = { viewModel.saveDangerKeywords(keywords) }) {
                        Text(t("Simpan kata bahaya", "Save danger keywords"))
                    }
                }
            }

            // 6. External API agents
            if (section == 5) item {
                SectionCard(t("6. Agen API Eksternal", "6. External API Agents")) {
                    Text(
                        t("Tambah lewat Dashboard → Tambah Akun → Agen API Eksternal: isi URL dasar yang kompatibel OpenAI + model + kunci API (tersimpan di Keystore). Agen ikut obrolan grup, @mention, tiket, dan siaran. Tes koneksi di sini:",
                          "Add via Dashboard → Add Account → External API Agent: Base URL (OpenAI-compatible) + model + API key (Keystore). The agent joins group chat, @mentions, tickets, and broadcast. Test connections here:"),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    val externals = state.agents.filter { it.provider == "CUSTOM" }
                    if (externals.isEmpty()) {
                        Text(t("Belum ada Agen API Eksternal.", "No External API Agent yet."), style = MaterialTheme.typography.bodySmall)
                    }
                    externals.forEach { agent ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(agent.name, style = MaterialTheme.typography.titleSmall)
                                Text("${agent.webhookUrl ?: "-"} • ${agent.modelName}", style = MaterialTheme.typography.bodySmall)
                            }
                            OutlinedButton(onClick = { viewModel.testExternalAgent(agent) }) {
                                Text(t("Tes koneksi", "Test connection"))
                            }
                        }
                    }
                }
            }

            // 7. Skills pointer
            if (section == 6) item {
                SectionCard(t("7. Perpustakaan Keahlian & Template Peran", "7. Skills Library & Role Templates")) {
                    Text(
                        t("Sudah ada di Pengaturan → Keahlian & Prompt Peran: buat/edit template, tugaskan ke banyak agen, transfer antar-agen, dan tombol Duplikat. Template yang berisi kunci API ditolak otomatis.",
                          "Already in Settings → Skills & Role Prompts: create/edit templates, assign to many agents, transfer between agents, and Duplicate. Templates containing API keys are rejected automatically."),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = translucentCardColors()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AgentPicker(
    agents: List<AgentEntity>,
    isIndonesian: Boolean,
    label: String,
    selectedId: String? = null,
    onSelectedChange: (AgentEntity) -> Unit = {},
    onPick: (AgentEntity) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    // v1.5.2: pilihan dikendalikan pemanggil (state tingkat layar)
    // supaya tidak ter-reset saat pindah chip bagian.
    val picked = agents.firstOrNull { it.id == selectedId } ?: agents.firstOrNull()
    if (agents.isEmpty()) {
        Text(if (isIndonesian) "Tidak ada agen." else "No agents.", style = MaterialTheme.typography.bodySmall)
        return
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }, modifier = Modifier.weight(1f)) {
            OutlinedTextField(
                value = picked?.name ?: "", onValueChange = {}, readOnly = true,
                label = { Text(label) },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
                modifier = Modifier.menuAnchor().fillMaxWidth(),
            )
            ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                agents.forEach { agent ->
                    DropdownMenuItem(text = { Text(agent.name) }, onClick = { onSelectedChange(agent); expanded = false })
                }
            }
        }
        Button(onClick = { picked?.let(onPick) }) { Text(if (isIndonesian) "Pilih" else "Select") }
    }
}

private fun qrBitmap(content: String): Bitmap? = runCatching {
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 512, 512)
    val bmp = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
    for (x in 0 until 512) for (y in 0 until 512) {
        bmp.setPixel(x, y, if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
    }
    bmp
}.getOrNull()
