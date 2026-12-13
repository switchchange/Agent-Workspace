package com.bubu.agentworkspace.ui.session

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bubu.agentworkspace.domain.model.Agent
import com.bubu.agentworkspace.domain.model.KeepAlive
import com.bubu.agentworkspace.domain.model.WebSessionStatus
import com.bubu.agentworkspace.ui.wallpaper.translucentCardColors

/**
 * Session screen (doc 03 §3 + §6): per-agent keep-alive toggles and
 * the global toggle, with the mandatory battery warning.
 * This screen never displays API keys. Logout is handled by the
 * caller (clears the adapter session + Keystore entry).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionScreen(
    agents: List<Agent>,
    globalEnabled: Boolean,
    globalIntervalMinutes: Int,
    onGlobalChange: (enabled: Boolean, intervalMinutes: Int) -> Unit,
    onPerAgentChange: (agentId: String, enabled: Boolean, intervalMinutes: Int) -> Unit,
    onLogout: (agentId: String) -> Unit,
    /** v1.7.1: open the interactive WebView session dialog for an agent. */
    onOpenWebSession: ((agentId: String) -> Unit)? = null,
    // App lock (docs/11). Defaults keep the old call sites compiling;
    // MainActivity wires the real lock state. Turning the lock OFF
    // requires re-authentication — the caller enforces that.
    lockEnabled: Boolean = false,
    lockMethodLabel: String? = null,
    biometricAvailable: Boolean = false,
    onLockToggle: ((Boolean) -> Unit)? = null,
    onChangePin: (() -> Unit)? = null,
    onSwitchToBiometric: (() -> Unit)? = null,
    onSwitchToPin: (() -> Unit)? = null,
    isIndonesian: Boolean = true,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
    Column(Modifier.widthIn(max = 1024.dp).fillMaxWidth().fillMaxHeight().padding(16.dp)) {
        Text("Session", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(8.dp))
        Card(Modifier.fillMaxWidth(), colors = translucentCardColors()) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    Text(if (isIndonesian) "Kunci aplikasi" else "App lock", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    Switch(
                        checked = lockEnabled,
                        onCheckedChange = { onLockToggle?.invoke(it) },
                        enabled = onLockToggle != null,
                    )
                }
                // lockMethodLabel arrives from the caller as "PIN" or
                // "Fingerprint / face"; only the display text is localized,
                // the comparisons below keep using the caller values.
                val lockMethodDisplay = if (isIndonesian && lockMethodLabel == "Fingerprint / face") {
                    "Sidik jari / wajah"
                } else {
                    lockMethodLabel
                }
                Text(
                    if (lockEnabled) {
                        if (isIndonesian) {
                            "Terkunci setiap aplikasi dibuka (dan setelah 60 dtk di latar belakang). " +
                                "Metode: ${lockMethodDisplay ?: "—"}."
                        } else {
                            "Locked on every app start (and after 60 s in background). " +
                                "Method: ${lockMethodDisplay ?: "—"}."
                        }
                    } else if (isIndonesian) {
                        "Kunci aplikasi mati. Siapa pun yang membuka aplikasi dapat melihat agen dan API key Anda. " +
                            "Aktifkan untuk mewajibkan sidik jari, wajah, atau PIN."
                    } else {
                        "App lock is off. Anyone opening the app sees your agents and API keys. " +
                            "Turn it on to require fingerprint, face, or a PIN."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                if (lockEnabled) {
                    Spacer(Modifier.height(8.dp))
                    Column {
                        if (lockMethodLabel == "PIN") {
                            androidx.compose.material3.TextButton(onClick = { onChangePin?.invoke() }) { Text(if (isIndonesian) "Ganti PIN" else "Change PIN") }
                            if (biometricAvailable) {
                                androidx.compose.material3.TextButton(onClick = { onSwitchToBiometric?.invoke() }) { Text(if (isIndonesian) "Gunakan sidik jari / wajah" else "Use fingerprint / face") }
                            }
                        }
                        if (lockMethodLabel == "Fingerprint / face") {
                            androidx.compose.material3.TextButton(onClick = { onSwitchToPin?.invoke() }) { Text(if (isIndonesian) "Gunakan PIN saja" else "Use PIN instead") }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Card(Modifier.fillMaxWidth(), colors = translucentCardColors()) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    Text("Keep-alive (global)", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    Switch(checked = globalEnabled, onCheckedChange = { onGlobalChange(it, if (it) 15 else 0) })
                }
                if (globalEnabled) {
                    Text(
                        if (isIndonesian) {
                            "Peringatan baterai: keep-alive menjalankan layanan foreground dan " +
                                "memakai baterai serta data. Layanan tetap terlihat di notifikasi."
                        } else {
                            "Battery warning: keep-alive keeps a foreground service running and " +
                                "uses battery and data. The service stays visible in notifications."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Spacer(Modifier.height(8.dp))
                    IntervalPicker(
                        label = if (isIndonesian) "Interval heartbeat" else "Heartbeat interval",
                        isIndonesian = isIndonesian,
                        selectedMinutes = globalIntervalMinutes,
                        onSelect = { onGlobalChange(true, it) },
                    )
                } else {
                    Text(if (isIndonesian) "Keep-alive mati (bawaan). Sesi dapat berakhir saat tidak aktif." else "Keep-alive is off (default). Sessions may time out when idle.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
            items(agents) { agent ->
                Card(Modifier.fillMaxWidth(), colors = translucentCardColors()) {
                    Column(Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                            Text("${agent.name} — ${agent.status}", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Switch(
                                checked = agent.keepAliveEnabled,
                                enabled = globalEnabled,
                                onCheckedChange = { onPerAgentChange(agent.id, it, if (it) globalIntervalMinutes else 0) },
                            )
                        }
                        Text(
                            (if (isIndonesian) "Terakhir terlihat: " else "Last seen: ") +
                                "${agent.lastSeenAtMillis?.let { java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it)) } ?: if (isIndonesian) "tidak pernah" else "never"}" +
                                if (agent.isAway()) {
                                    if (isIndonesian) " • sedang pergi (tidak aktif > 30 menit)" else " • away (idle > 30 min)"
                                } else "",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (agent.provider.isWebBased) {
                            Text(
                                when (agent.webSessionStatus) {
                                    WebSessionStatus.LOGGED_IN -> if (isIndonesian) "🟢 Sesi WebView: Logged In" else "🟢 WebView session: Logged In"
                                    WebSessionStatus.NEEDS_LOGIN -> if (isIndonesian) "🔴 Sesi WebView: Perlu Login" else "🔴 WebView session: Needs Login"
                                    WebSessionStatus.SESSION_EXPIRED -> if (isIndonesian) "🔴 Sesi WebView: Kedaluwarsa" else "🔴 WebView session: Expired"
                                    WebSessionStatus.PAUSED -> if (isIndonesian) "⏸ Sesi WebView: Dijeda" else "⏸ WebView session: Paused"
                                    WebSessionStatus.LOGIN_REQUIRED -> if (isIndonesian) "⚪ Sesi WebView: Belum Login" else "⚪ WebView session: Login Required"
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Spacer(Modifier.height(4.dp))
                            androidx.compose.material3.Button(
                                onClick = { onOpenWebSession?.invoke(agent.id) },
                                enabled = onOpenWebSession != null,
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text(if (isIndonesian) "Buka Sesi Agen" else "Open Agent Session")
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(onClick = { onLogout(agent.id) }) { Text(if (isIndonesian) "Keluar dari sesi" else "Logout session") }
                    }
                }
            }
        }
    }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun IntervalPicker(label: String, selectedMinutes: Int, onSelect: (Int) -> Unit, isIndonesian: Boolean = true) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = if (selectedMinutes == 0) { if (isIndonesian) "Mati" else "Off" } else if (isIndonesian) "Setiap $selectedMinutes menit" else "Every $selectedMinutes min",
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier.menuAnchor().fillMaxWidth(),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            for (minutes in KeepAlive.INTERVALS_MINUTES.filter { it > 0 }) {
                DropdownMenuItem(
                    text = { Text(if (isIndonesian) "Setiap $minutes menit" else "Every $minutes min") },
                    onClick = { onSelect(minutes); expanded = false },
                )
            }
        }
    }
}
