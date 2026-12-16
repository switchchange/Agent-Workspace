package com.bubu.agentworkspace.ui.office

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.bubu.agentworkspace.domain.model.AttachmentKind
import com.bubu.agentworkspace.domain.model.ComposerAttachment
import com.bubu.agentworkspace.domain.model.Role
import com.bubu.agentworkspace.domain.usecase.MentionParser
import com.bubu.agentworkspace.ui.broadcast.BroadcastDeliveryReportDialog
import com.bubu.agentworkspace.ui.broadcast.BroadcastDialog
import com.bubu.agentworkspace.ui.wallpaper.LocalDialogAlpha
import com.bubu.agentworkspace.ui.wallpaper.translucentCardColors

/**
 * Office screen (docs/04 §1 + audit v1.1 fixes):
 * - Responsive layout: on narrow phone screens (< 600.dp), the channel sidebar
 *   collapses into a toggleable channel picker sheet so Chat & Tasks use 100%
 *   of the screen width. On wide screens (>= 600.dp), sidebar sits on the left.
 * - Moderator banner (`Moderator: <Agent> (@ai)`) with admin switcher.
 * - Live `"Waiting: <Agent>"` banner while AI adapters are generating replies.
 * - Direct Broadcast trigger button (disabled in DM channels).
 * - v1.2 tabs: Queue, Knowledge, Collab next to Chat / Tasks.
 */
@Composable
fun OfficeScreen(
    viewModel: OfficeViewModel,
    members: List<MentionParser.RoomMember> = emptyList(),
    onCreateChannel: () -> Unit,
    onAttachFile: () -> Unit,
    onAttachTicket: () -> Unit,
    onOpenAgentDetail: (String) -> Unit,
    pendingAttachment: ComposerAttachment? = null,
    onPendingAttachmentConsumed: () -> Unit = {},
    isIndonesian: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val state by viewModel.state.collectAsState()
    var tab by remember { mutableIntStateOf(0) }
    var showChannelDrawer by remember { mutableStateOf(false) }
    var showTicketPicker by remember { mutableStateOf(false) }
    var showBroadcast by remember { mutableStateOf(false) }
    var showModeratorPicker by remember { mutableStateOf(false) }
    var ticketAttachment by remember { mutableStateOf<ComposerAttachment?>(null) }
    var showExportDialog by remember { mutableStateOf(false) }
    // v1.6 Quick Prompt Bar storage (local only).
    val powerPrefs = remember { context.getSharedPreferences("power_features", android.content.Context.MODE_PRIVATE) }
    var quickPrompts by remember {
        mutableStateOf(
            powerPrefs.getString("quick_prompts", null)?.lines()?.filter { it.isNotBlank() }
                ?: listOf(
                    "Ringkas | Ringkas percakapan ini jadi poin-poin penting.",
                    "Lanjutkan | Lanjutkan pekerjaan terakhir dan laporkan progresnya.",
                    "Cek | Periksa hasil terakhir, cari kesalahan, lalu perbaiki.",
                    "Rencana | Buat rencana langkah demi langkah untuk tugas ini.",
                ),
        )
    }
    fun buildMarkdown(): String {
        val channelName = state.channels.firstOrNull { it.id == state.selectedChannelId }?.name ?: "channel"
        val sb = StringBuilder()
        sb.append("# Agent Workspace — #").append(channelName).append("\n\n")
        sb.append("Export: ").append(java.text.DateFormat.getDateTimeInstance().format(java.util.Date())).append("\n\n")
        state.messages.forEach { m ->
            sb.append("## ").append(m.senderName).append(" (").append(m.senderType).append(") — ")
                .append(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(m.createdAtMillis))).append("\n\n")
            sb.append(m.body).append("\n\n")
            m.attachments.forEach { a ->
                sb.append("- Lampiran: ").append(a.displayName ?: a.kind.name).append("\n")
            }
            if (m.attachments.isNotEmpty()) sb.append("\n")
        }
        sb.append("---\nDesign by Jimmy x Muse\n")
        return sb.toString()
    }
    val exportDocLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/markdown"),
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(buildMarkdown().toByteArray(Charsets.UTF_8))
                }
            }
        }
    }

    val selected = state.channels.firstOrNull { it.id == state.selectedChannelId }
    val moderatorAgent = state.agents.firstOrNull { it.id == selected?.coManagerAgentId }
        ?: state.agents.firstOrNull { it.isModerator }
    val effectiveMembers = if (members.isNotEmpty()) members else state.members
    val quickMentions = remember(state.agents, selected?.isDm) {
        buildList {
            add("@ai")
            if (selected?.isDm != true) add("@all")
            state.agents.take(6).forEach { add("@${it.name}") }
        }
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val isCompactPhone = maxWidth < 600.dp
        // v1.7.19 fix Kirim landscape+keyboard (konsultasi Carbon low 16 Des):
        // adjustResize menyusutkan window di atas keyboard dan mengonsumsi
        // WindowInsets.ime (terbaca 0), jadi deteksi keyboard lewat insets
        // tidak jalan. Tinggi bersih BoxWithConstraints ini yang andal:
        // landscape+keyboard sisa ~258dp, landscape normal ~607dp,
        // portrait+keyboard ~707dp. Di bawah 420dp masuk mode compact:
        // banner moderator + tab row + baris sekunder composer disembunyikan
        // sementara supaya textfield+Kirim selalu muat utuh dan bisa ditap.
        val isTightHeight = maxHeight < 420.dp

        Row(Modifier.fillMaxSize()) {
            if (!isCompactPhone) {
                ChannelSidebar(
                    channels = state.channels,
                    selectedChannelId = state.selectedChannelId,
                    canCreateChannel = viewModel.canCreateChannel(),
                    onSelectChannel = { viewModel.selectChannel(it) },
                    onCreateChannel = onCreateChannel,
                    isIndonesian = isIndonesian,
                    modifier = Modifier.width(210.dp).fillMaxHeight(),
                )
            }

            Column(Modifier.weight(1f).padding(8.dp)) {
                // Top action bar: Channel switcher (compact phones) + Broadcast button
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (isCompactPhone) {
                        OutlinedButton(
                            onClick = { showChannelDrawer = true },
                            modifier = Modifier.weight(1f),
                        ) {
                            val label = selected?.let { (if (it.isDm) "DM " else "# ") + it.name } ?: if (isIndonesian) "Pilih Channel" else "Pick a channel"
                            Text("☰ $label", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (viewModel.canCreateChannel()) {
                            TextButton(onClick = onCreateChannel) { Text("+ Channel") }
                        }
                    } else {
                        Text(
                            selected?.let { (if (it.isDm) "DM " else "# ") + it.name } ?: if (isIndonesian) "Belum ada channel" else "No channel",
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                    if (!isCompactPhone) Spacer(Modifier.weight(1f))
                    if (viewModel.canCreateChannel() && selected?.isDm != true) {
                        Button(
                            onClick = { showBroadcast = true },
                            enabled = state.agents.isNotEmpty() && selected != null,
                        ) {
                            Text("Broadcast")
                        }
                    }
                }

                // Moderator banner (audit v1.1 priority #6)
                // v1.7.19: sembunyi saat tinggi sempit (landscape+keyboard).
                if (selected != null && !isTightHeight) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = LocalDialogAlpha.current),
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = "Moderator (@ai): " +
                                    (moderatorAgent?.let { "${it.name} (${it.provider})" }
                                        ?: if (isIndonesian) "Belum dipilih" else "Not selected yet"),
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.weight(1f),
                            )
                            if (viewModel.canCreateChannel()) {
                                TextButton(onClick = { showModeratorPicker = true }) {
                                    Text(if (isIndonesian) "Ubah" else "Change")
                                }
                            }
                        }
                    }
                }

                // v1.7.6-fix: waiting banner with per-agent duration,
                // stale cleanup button, and circuit-breaker countdown
                // with "Coba lagi sekarang" (mandor never blocked
                // silently). Ticks once a second while visible.
                var bannerNow by remember { mutableStateOf(System.currentTimeMillis()) }
                val breakerActive = state.breakerUntil.filterValues { it > bannerNow }
                if (state.waitingAgentNames.isNotEmpty() || breakerActive.isNotEmpty()) {
                    LaunchedEffect(Unit) {
                        while (true) {
                            kotlinx.coroutines.delay(1_000L)
                            bannerNow = System.currentTimeMillis()
                        }
                    }
                }
                if (state.waitingAgentNames.isNotEmpty()) {
                    Card(
                        colors = translucentCardColors(MaterialTheme.colorScheme.primaryContainer),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                    ) {
                        Column(Modifier.padding(8.dp)) {
                            val waitingLabel = state.waitingSince.entries.joinToString(", ") { (id, since) ->
                                val name = state.agents.firstOrNull { it.id == id }?.name ?: id.take(8)
                                val secs = ((bannerNow - since) / 1000L).coerceAtLeast(0L)
                                "$name (${secs / 60}m ${secs % 60}s)"
                            }.ifBlank { state.waitingAgentNames.joinToString(", ") }
                            Text(
                                text = (if (isIndonesian) "Menunggu: " else "Waiting: ") + waitingLabel,
                                style = MaterialTheme.typography.labelMedium,
                            )
                            Spacer(Modifier.height(4.dp))
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            TextButton(onClick = { viewModel.clearStaleWaiting() }) {
                                Text(if (isIndonesian) "Bersihkan daftar Menunggu (stale)" else "Clear stale waiting list")
                            }
                        }
                    }
                }
                breakerActive.forEach { (agentId, until) ->
                    val agentName = state.agents.firstOrNull { it.id == agentId }?.name ?: agentId.take(8)
                    val remainSecs = ((until - bannerNow) / 1000L).coerceAtLeast(0L)
                    Card(
                        colors = translucentCardColors(MaterialTheme.colorScheme.errorContainer),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = "Circuit breaker: $agentName dijeda sisa " +
                                    "${remainSecs / 60}m ${remainSecs % 60}s " +
                                    "(2 kegagalan beruntun)",
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Button(onClick = { viewModel.resetBreaker(agentId) }) {
                                Text(if (isIndonesian) "Coba lagi sekarang" else "Retry now")
                            }
                        }
                    }
                }

                // v1.7.7 kartu progres Relay Mandor + tombol Stop.
                state.relayProgress?.let { progress ->
                    Card(
                        colors = translucentCardColors(MaterialTheme.colorScheme.secondaryContainer),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = progress,
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.weight(1f),
                            )
                            if (state.relayRunning) {
                                Button(onClick = { viewModel.stopRelay() }) {
                                    Text("Stop relay")
                                }
                            }
                        }
                    }
                }

                state.notice?.let { Text(it) }

                state.error?.let { err ->
                    Card(
                        colors = translucentCardColors(MaterialTheme.colorScheme.errorContainer),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text(
                                err,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { viewModel.clearError() }) { Text("OK") }
                        }
                    }
                }

                // v1.7.19: tab row sembunyi saat tinggi sempit.
                if (!isTightHeight) ScrollableTabRow(selectedTabIndex = tab, edgePadding = 0.dp, containerColor = Color.Transparent) {
                    Tab(selected = tab == 0, onClick = { tab = 0 }, modifier = Modifier.height(56.dp), text = { Text("Chat") })
                    Tab(selected = tab == 1, onClick = { tab = 1 }, modifier = Modifier.height(56.dp), text = { Text("Tasks") })
                    Tab(selected = tab == 2, onClick = { tab = 2 }, modifier = Modifier.height(56.dp), text = { Text(if (isIndonesian) "Antrean" else "Queue") })
                    Tab(selected = tab == 3, onClick = { tab = 3 }, modifier = Modifier.height(56.dp), text = { Text(if (isIndonesian) "Pengetahuan" else "Knowledge") })
                    Tab(selected = tab == 4, onClick = { tab = 4 }, modifier = Modifier.height(56.dp), text = { Text(if (isIndonesian) "Kolaborasi" else "Collab") })
                    Tab(selected = tab == 5, onClick = { tab = 5 }, modifier = Modifier.height(56.dp), text = { Text(if (isIndonesian) "Polling" else "Polls") })
                }
                when (tab) {
                    0 -> Column(Modifier.weight(1f)) {
                        ChatMessageList(
                            messages = state.messages,
                            onReply = { viewModel.startReply(it) },
                            onJumpToQuoted = { /* scroll-to is handled by the caller in the full app */ },
                            onAck = { viewModel.ackMessage(it) },
                            isIndonesian = isIndonesian,
                            modifier = Modifier.weight(1f),
                        )
                        StickyComposer(
                            compact = isTightHeight,
                            replyingTo = state.replyToId,
                            onCancelReply = { viewModel.cancelReply() },
                            onSend = { body, attachments ->
                                viewModel.sendMessage(body, effectiveMembers, selected?.coManagerAgentId, attachments)
                            },
                            onAttachFile = onAttachFile,
                            onAttachTicket = {
                                if (state.tickets.isEmpty()) onAttachTicket()
                                else showTicketPicker = true
                            },
                            // Smart Switch (v1.2 item 6): @-mention the agent
                            // with the most remaining quota into the composer.
                            onSmartSwitch = { viewModel.smartSwitch() },
                            insertMention = state.smartSwitchMention,
                            onInsertMentionConsumed = { viewModel.clearSmartSwitchMention() },
                            quickMentions = quickMentions,
                            isIndonesian = isIndonesian,
                            quickPrompts = quickPrompts,
                            onQuickPromptsChange = { updated ->
                                quickPrompts = updated
                                powerPrefs.edit().putString("quick_prompts", updated.joinToString("\n")).apply()
                            },
                            insertText = state.handoffPrefill,
                            onInsertTextConsumed = { viewModel.clearHandoffPrefill() },
                            onBestQuotaHandoff = { viewModel.bestQuotaHandoff() },
                            onExportMarkdown = { showExportDialog = true },
                            pendingAttachment = pendingAttachment ?: ticketAttachment,
                            onPendingAttachmentConsumed = {
                                onPendingAttachmentConsumed()
                                ticketAttachment = null
                            },
                        )
                    }
                    1 -> TaskBoardScreen(
                        tickets = state.tickets,
                        onMoveTicket = { ticket, to -> viewModel.moveTicket(ticket, to) },
                        onOpenAgent = onOpenAgentDetail,
                        onCreateTicket = { title, desc, assigneeId ->
                            viewModel.createTicket(title, desc, assigneeId)
                        },
                        onApproveTicket = { ticket, note -> viewModel.approveTicket(ticket, note) },
                        onRejectTicket = { ticket, note -> viewModel.rejectTicket(ticket, note) },
                        onQueueTicket = { ticket -> viewModel.queueTicket(ticket) },
                        // Approve/Reject buttons show for role/delegated approvers
                        // on someone else's ticket (4-eyes strict default; the
                        // ViewModel re-checks the full policy on click).
                        canApproveTicket = { ticket ->
                            (state.currentRole == Role.ADMIN || state.currentRole == Role.MODERATOR ||
                                state.currentRole == Role.REVIEWER ||
                                state.ticketApprovers.any { it.ticketId == ticket.id } ||
                                state.roomApprovers.any { it.roomId == ticket.roomId }) &&
                                ticket.assigneeId != state.currentUserId
                        },
                        canManageApprovers = state.currentRole == Role.ADMIN || state.currentRole == Role.MODERATOR,
                        agents = state.agents,
                        ticketApprovers = state.ticketApprovers,
                        roomApprovers = state.roomApprovers,
                        onLoadApprovers = { ticket -> viewModel.loadApprovers(ticket.id, ticket.roomId) },
                        onGrantApprover = { ticket, agentId -> viewModel.grantApprover(ticket.id, agentId) },
                        onRevokeApprover = { ticket, agentId -> viewModel.revokeApprover(ticket.id, agentId) },
                        onGrantRoomApprover = { roomId, agentId -> viewModel.grantRoomApprover(roomId, agentId) },
                        onRevokeRoomApprover = { roomId, agentId -> viewModel.revokeRoomApprover(roomId, agentId) },
                        currentRole = state.currentRole,
                        isIndonesian = isIndonesian,
                        modifier = Modifier.weight(1f),
                    )
                    2 -> QueueScreen(
                        queueItems = state.queueItems,
                        isIndonesian = isIndonesian,
                        modifier = Modifier.weight(1f),
                    )
                    3 -> {
                        val knowledgeViewModel: KnowledgeViewModel = hiltViewModel()
                        LaunchedEffect(selected?.id) {
                            knowledgeViewModel.load(selected?.id, state.currentUserId)
                        }
                        KnowledgeScreen(viewModel = knowledgeViewModel, isIndonesian = isIndonesian, modifier = Modifier.weight(1f))
                    }
                    4 -> {
                        // v1.2 item 5 (Group B): group-chat collaboration modes.
                        val collaborationViewModel: CollaborationViewModel = hiltViewModel()
                        LaunchedEffect(selected?.id) {
                            collaborationViewModel.load(selected?.id)
                        }
                        CollaborationScreen(viewModel = collaborationViewModel, isIndonesian = isIndonesian, modifier = Modifier.weight(1f))
                    }
                    5 -> {
                        // v1.2 item 11 (Group B): polls.
                        val pollViewModel: PollViewModel = hiltViewModel()
                        LaunchedEffect(selected?.id) {
                            pollViewModel.load(selected?.id, state.currentUserId)
                        }
                        PollScreen(
                            viewModel = pollViewModel,
                            canClose = state.currentRole == Role.ADMIN || state.currentRole == Role.MODERATOR,
                            isIndonesian = isIndonesian,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }

    if (showExportDialog) {
        AlertDialog(
            onDismissRequest = { showExportDialog = false },
            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = LocalDialogAlpha.current),
            title = { Text(if (isIndonesian) "Export Chat Markdown" else "Export Chat as Markdown") },
            text = {
                Text(
                    if (isIndonesian) "Export ${state.messages.size} pesan channel ini ke file .md. API key dan cookie tidak ikut."
                    else "Export ${state.messages.size} messages from this channel to a .md file. API keys and cookies are never included.",
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showExportDialog = false
                    exportDocLauncher.launch("agent-workspace-${selected?.name ?: "channel"}.md")
                }) { Text(if (isIndonesian) "Simpan File" else "Save File") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        showExportDialog = false
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "Agent Workspace #${selected?.name ?: "channel"}")
                            putExtra(Intent.EXTRA_TEXT, buildMarkdown())
                        }
                        context.startActivity(Intent.createChooser(send, if (isIndonesian) "Bagikan Markdown" else "Share Markdown"))
                    }) { Text(if (isIndonesian) "Bagikan" else "Share") }
                    TextButton(onClick = { showExportDialog = false }) { Text(if (isIndonesian) "Batal" else "Cancel") }
                }
            },
        )
    }

    // Compact-phone Channel switcher dialog/drawer
    if (showChannelDrawer) {
        AlertDialog(
            onDismissRequest = { showChannelDrawer = false },
            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = LocalDialogAlpha.current),
            title = { Text("Channels") },
            text = {
                Column {
                    LazyColumn(Modifier.height(260.dp)) {
                        items(state.channels, key = { it.id }) { ch ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        viewModel.selectChannel(ch.id)
                                        showChannelDrawer = false
                                    }
                                    .padding(vertical = 10.dp, horizontal = 4.dp),
                            ) {
                                Text(
                                    text = (if (ch.isDm) "DM " else "# ") + ch.name,
                                    style = if (ch.id == state.selectedChannelId) {
                                        MaterialTheme.typography.titleMedium
                                    } else {
                                        MaterialTheme.typography.bodyLarge
                                    },
                                )
                            }
                        }
                    }
                    if (viewModel.canCreateChannel()) {
                        Spacer(Modifier.height(8.dp))
                        Button(
                            onClick = {
                                showChannelDrawer = false
                                onCreateChannel()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(if (isIndonesian) "+ Buat Channel Baru" else "+ Create New Channel")
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { showChannelDrawer = false }) { Text(if (isIndonesian) "Tutup" else "Close") } },
        )
    }

    if (showModeratorPicker) {
        AlertDialog(
            onDismissRequest = { showModeratorPicker = false },
            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = LocalDialogAlpha.current),
            title = { Text(if (isIndonesian) "Pilih Moderator (@ai)" else "Pick Moderator (@ai)") },
            text = {
                LazyColumn(Modifier.height(260.dp)) {
                    items(state.agents, key = { it.id }) { agent ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    viewModel.setChannelModerator(agent.id)
                                    showModeratorPicker = false
                                }
                                .padding(vertical = 8.dp),
                        ) {
                            Text("${agent.name} (${agent.provider}) ${if (agent.hasApiKey) "🔑" else ""}")
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { showModeratorPicker = false }) { Text(if (isIndonesian) "Batal" else "Cancel") } },
        )
    }

    if (showBroadcast) {
        BroadcastDialog(
            agents = state.agents,
            onSend = { body, ids ->
                viewModel.sendBroadcast(body, ids)
                showBroadcast = false
            },
            onDismiss = { showBroadcast = false },
            isIndonesian = isIndonesian,
        )
    }

    state.broadcastReport?.let { report ->
        BroadcastDeliveryReportDialog(
            report = report,
            agentNames = state.agents.associate { it.id to it.name },
            onDismiss = { viewModel.clearBroadcastReport() },
            isIndonesian = isIndonesian,
        )
    }

    if (showTicketPicker) {
        AlertDialog(
            onDismissRequest = { showTicketPicker = false },
            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = LocalDialogAlpha.current),
            title = { Text(if (isIndonesian) "Lampirkan tiket" else "Attach ticket") },
            text = {
                LazyColumn {
                    items(state.tickets, key = { it.id }) { ticket ->
                        Column(
                            Modifier.fillMaxWidth().padding(vertical = 6.dp)
                                .clickable {
                                    ticketAttachment = ComposerAttachment(
                                        kind = AttachmentKind.TICKET,
                                        ref = ticket.id,
                                        displayName = ticket.title,
                                    )
                                    showTicketPicker = false
                                },
                        ) {
                            Text(ticket.title)
                            Text("${ticket.state} • ${ticket.id.take(8)}…", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { showTicketPicker = false }) { Text(if (isIndonesian) "Batal" else "Cancel") } },
        )
    }
}
