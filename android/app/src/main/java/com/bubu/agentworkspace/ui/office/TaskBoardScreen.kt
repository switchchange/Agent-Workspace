package com.bubu.agentworkspace.ui.office

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.bubu.agentworkspace.data.local.entity.RoomApproverEntity
import com.bubu.agentworkspace.data.local.entity.TicketApproverEntity
import com.bubu.agentworkspace.data.local.entity.TicketEntity
import com.bubu.agentworkspace.domain.model.Agent
import com.bubu.agentworkspace.domain.model.Role
import com.bubu.agentworkspace.domain.model.TicketState
import com.bubu.agentworkspace.domain.model.workflowLabel
import com.bubu.agentworkspace.ui.wallpaper.LocalDialogAlpha
import com.bubu.agentworkspace.ui.wallpaper.translucentCardColors

/**
 * Task Board (docs/04 §1.6): Kanban columns = ticket states.
 * In MVP the move is a button (next legal state); a drag gesture in the
 * full app calls the same [onMoveTicket], which goes through
 * TicketState.canTransition in the ViewModel — there is no UI path
 * that bypasses the state-machine guard.
 *
 * v1.2 (docs/13): each column header shows the KontenHub workflow
 * label (Draft / Pending Approval / Queued / Posted / Stamped) mapped
 * onto the ticket machine — Queued is a flag, never a state.
 * REVIEW tickets get Approve / Reject buttons (gated by role /
 * delegation + 4-eyes in the ViewModel, with a note field, decision
 * audited) and an Approvers button (Admin/Moderator grant/revoke).
 *
 * Responsive (audit v1.1 priority #7):
 * - Filter chips at the top let phone users inspect a single state column
 *   full-width without awkward horizontal scrolling, OR view all 7 Kanban
 *   columns with explicit `272.dp` width (fixing `fillMaxWidth(0.85f)` inside LazyRow).
 * - Includes `+ New Task` creation and `Queue AI` FIFO worker trigger.
 */
@Composable
fun TaskBoardScreen(
    tickets: List<TicketEntity>,
    agents: List<Agent> = emptyList(),
    onMoveTicket: (TicketEntity, TicketState) -> Unit,
    onOpenAgent: (String) -> Unit,
    onCreateTicket: (title: String, description: String, assigneeAgentId: String?) -> Unit = { _, _, _ -> },
    onQueueTicket: (TicketEntity) -> Unit = {},
    onApproveTicket: (TicketEntity, String) -> Unit = { _, _ -> },
    onRejectTicket: (TicketEntity, String) -> Unit = { _, _ -> },
    canApproveTicket: (TicketEntity) -> Boolean = { false },
    canManageApprovers: Boolean = false,
    ticketApprovers: List<TicketApproverEntity> = emptyList(),
    roomApprovers: List<RoomApproverEntity> = emptyList(),
    onLoadApprovers: (TicketEntity) -> Unit = {},
    onGrantApprover: (TicketEntity, String) -> Unit = { _, _ -> },
    onRevokeApprover: (TicketEntity, String) -> Unit = { _, _ -> },
    onGrantRoomApprover: (String, String) -> Unit = { _, _ -> },
    onRevokeRoomApprover: (String, String) -> Unit = { _, _ -> },
    currentRole: Role = Role.MEMBER,
    isIndonesian: Boolean = true,
    modifier: Modifier = Modifier,
) {
    var selectedFilter by remember { mutableStateOf<TicketState?>(null) }
    var showCreate by remember { mutableStateOf(false) }
    val agentNames = remember(agents) { agents.associate { it.id to it.name } }

    Column(modifier.fillMaxSize()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        ) {
            Text("${if (isIndonesian) "Tugas" else "Tasks"} (${tickets.size})", style = MaterialTheme.typography.titleMedium)
            Button(onClick = { showCreate = true }) { Text(if (isIndonesian) "+ Tugas Baru" else "+ New Task") }
        }
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FilterChip(
                selected = selectedFilter == null,
                onClick = { selectedFilter = null },
                label = { Text("${if (isIndonesian) "Semua" else "All"} (${tickets.size})") },
            )
            TicketState.entries.forEach { st ->
                val count = tickets.count { it.state == st.name }
                FilterChip(
                    selected = selectedFilter == st,
                    onClick = { selectedFilter = if (selectedFilter == st) null else st },
                    label = { Text("${st.name} ($count)") },
                )
            }
        }
        Spacer(Modifier.height(8.dp))

        val filter = selectedFilter
        if (filter != null) {
            // Single-state full-width vertical list (ideal for narrow phone screens)
            val filtered = tickets.filter { it.state == filter.name }
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (filtered.isEmpty()) {
                    item {
                        Text(
                            if (isIndonesian) "Tidak ada tiket di kolom ${filter.name}."
                            else "No tickets in the ${filter.name} column.",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(8.dp),
                        )
                    }
                }
                items(filtered, key = { it.id }) { ticket ->
                    TaskCard(
                        isIndonesian = isIndonesian,
                        ticket = ticket,
                        assigneeName = ticket.assigneeId?.let { agentNames[it] ?: it.take(8) },
                        onMoveTicket = onMoveTicket,
                        onOpenAgent = onOpenAgent,
                        onQueueTicket = onQueueTicket,
                        onApproveTicket = onApproveTicket,
                        onRejectTicket = onRejectTicket,
                        canApprove = canApproveTicket(ticket),
                        canManageApprovers = canManageApprovers,
                        agents = agents,
                        ticketApprovers = ticketApprovers,
                        roomApprovers = roomApprovers,
                        onLoadApprovers = onLoadApprovers,
                        onGrantApprover = onGrantApprover,
                        onRevokeApprover = onRevokeApprover,
                        onGrantRoomApprover = onGrantRoomApprover,
                        onRevokeRoomApprover = onRevokeRoomApprover,
                        currentRole = currentRole,
                    )
                }
            }
        } else {
            // v1.2.3 Kanban (revisi Master): kolom tidak lagi terpotong
            // diam-diam di kanan. Ada petunjuk geser yang hilang setelah
            // user menggeser, fade + chevron di tepi kanan selama masih
            // ada kolom berikutnya, lebar kolom responsif (kolom berikut
            // mengintip di HP sempit, lebih lebar di tablet), dan tiap
            // kolom scroll vertikal sendiri supaya tombol aksi kartu
            // selalu bisa dicapai di layar pendek.
            val boardScroll = rememberScrollState()
            // Tinggi tetap supaya board tidak melompat saat petunjuk hilang.
            Box(Modifier.fillMaxWidth().height(20.dp)) {
                if (boardScroll.value == 0) {
                    Text(
                        if (isIndonesian) "Geser untuk kolom lain ›" else "Swipe for more columns ›",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val columnWidth = if (maxWidth < 600.dp) {
                    minOf(300.dp, maxWidth * 0.85f)
                } else {
                    320.dp
                }
                Row(
                    modifier = Modifier.fillMaxSize().horizontalScroll(boardScroll),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TicketState.entries.forEach { state ->
                        val columnTickets = tickets.filter { it.state == state.name }
                        Column(Modifier.width(columnWidth).fillMaxHeight()) {
                            Text(
                                "${workflowLabelLocalized(state, isIndonesian = isIndonesian)} (${columnTickets.size})",
                                style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.padding(bottom = 2.dp),
                            )
                            Text(
                                state.name,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(bottom = 8.dp),
                            )
                            if (columnTickets.isEmpty()) {
                                Text(
                                    if (isIndonesian) "Kosong" else "Empty",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.padding(4.dp),
                                )
                            }
                            LazyColumn(
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                items(columnTickets, key = { it.id }) { ticket ->
                                    TaskCard(
                                        isIndonesian = isIndonesian,
                                        ticket = ticket,
                                        assigneeName = ticket.assigneeId?.let { agentNames[it] ?: it.take(8) },
                                        onMoveTicket = onMoveTicket,
                                        onOpenAgent = onOpenAgent,
                                        onQueueTicket = onQueueTicket,
                                        onApproveTicket = onApproveTicket,
                                        onRejectTicket = onRejectTicket,
                                        canApprove = canApproveTicket(ticket),
                                        canManageApprovers = canManageApprovers,
                                        agents = agents,
                                        ticketApprovers = ticketApprovers,
                                        roomApprovers = roomApprovers,
                                        onLoadApprovers = onLoadApprovers,
                                        onGrantApprover = onGrantApprover,
                                        onRevokeApprover = onRevokeApprover,
                                        onGrantRoomApprover = onGrantRoomApprover,
                                        onRevokeRoomApprover = onRevokeRoomApprover,
                                        currentRole = currentRole,
                                    )
                                }
                            }
                        }
                    }
                }
                if (boardScroll.canScrollForward) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .fillMaxHeight()
                            .width(28.dp)
                            .background(
                                Brush.horizontalGradient(
                                    listOf(
                                        Color.Transparent,
                                        MaterialTheme.colorScheme.background.copy(alpha = 0.55f),
                                    ),
                                ),
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "›",
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }

    if (showCreate) {
        CreateTicketDialog(
            isIndonesian = isIndonesian,
            agents = agents,
            onDismiss = { showCreate = false },
            onCreate = { title, desc, assigneeId ->
                onCreateTicket(title, desc, assigneeId)
                showCreate = false
            },
        )
    }
}

@Composable
fun TaskCard(
    isIndonesian: Boolean = true,
    ticket: TicketEntity,
    assigneeName: String? = null,
    onMoveTicket: (TicketEntity, TicketState) -> Unit,
    onOpenAgent: (String) -> Unit,
    onApproveTicket: (TicketEntity, String) -> Unit = { _, _ -> },
    onRejectTicket: (TicketEntity, String) -> Unit = { _, _ -> },
    onQueueTicket: (TicketEntity) -> Unit = {},
    canApprove: Boolean = false,
    canManageApprovers: Boolean = false,
    agents: List<Agent> = emptyList(),
    ticketApprovers: List<TicketApproverEntity> = emptyList(),
    roomApprovers: List<RoomApproverEntity> = emptyList(),
    onLoadApprovers: (TicketEntity) -> Unit = {},
    onGrantApprover: (TicketEntity, String) -> Unit = { _, _ -> },
    onRevokeApprover: (TicketEntity, String) -> Unit = { _, _ -> },
    onGrantRoomApprover: (String, String) -> Unit = { _, _ -> },
    onRevokeRoomApprover: (String, String) -> Unit = { _, _ -> },
    currentRole: Role = Role.MEMBER,
) {
    val from = runCatching { TicketState.valueOf(ticket.state) }.getOrNull() ?: return
    var note by remember { mutableStateOf("") }
    var showApprovers by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth(), colors = translucentCardColors()) {
        Column(Modifier.padding(10.dp)) {
            Text(ticket.title, style = MaterialTheme.typography.titleSmall)
            Text(
                "${from.name} · " + workflowLabelLocalized(from, ticket.isQueued, isIndonesian),
                style = MaterialTheme.typography.labelSmall,
            )
            // v1.7.6-fix: claim/done/expired durations visible.
            val nowMs = System.currentTimeMillis()
            val ageSecs = ((nowMs - ticket.createdAtMillis) / 1000L).coerceAtLeast(0L)
            val stateSecs = ((nowMs - ticket.updatedAtMillis) / 1000L).coerceAtLeast(0L)
            val doneSecs = ticket.completedAtMillis?.let {
                ((it - ticket.createdAtMillis) / 1000L).coerceAtLeast(0L)
            }
            Text(
                buildString {
                    append("Umur tiket ${ageSecs / 60}m ${ageSecs % 60}s")
                    append(" · status ${from.name} sejak ${stateSecs / 60}m ${stateSecs % 60}s")
                    if (doneSecs != null) append(" · done dalam ${doneSecs / 60}m ${doneSecs % 60}s")
                    if (from == TicketState.BLOCKED) append(" · BLOCKED/kedaluwarsa, lihat riwayat")
                    if (from != TicketState.DONE && from != TicketState.STAMPED &&
                        from != TicketState.BLOCKED && ageSecs > 360L
                    ) append(" · lewat batas 6 menit (kedaluwarsa)")
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            if (ticket.description.isNotBlank()) {
                Text(ticket.description.take(500), style = MaterialTheme.typography.bodySmall)
            }
            if (ticket.isQueued) {
                Text(
                    if (isIndonesian) "⏳ Dalam antrean worker AI (FIFO)" else "⏳ Queued in FIFO AI worker",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            ticket.assigneeId?.let { assignee ->
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${if (isIndonesian) "Ditugaskan ke" else "Assignee"}: ${assigneeName ?: assignee}",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(onClick = { onOpenAgent(assignee) }) { Text("Detail") }
                }
            }
            if (!ticket.isQueued && (from == TicketState.IN_PROGRESS || from == TicketState.REVIEW)) {
                Spacer(Modifier.height(4.dp))
                OutlinedButton(
                    onClick = { onQueueTicket(ticket) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (isIndonesian) "⚡ Jalankan via Antrean AI" else "⚡ Run via AI Queue")
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                TicketState.ALLOWED[from].orEmpty().forEach { next ->
                    Button(onClick = { onMoveTicket(ticket, next) }) { Text("→ ${next.name}") }
                }
            }
            // Queue (v1.2 item 2): REVIEW / IN_PROGRESS only, approval-gated in the ViewModel.
            // (Single button: the "⚡ Jalankan via Antrean AI" button above calls the same onQueueTicket.)
            // Approve / Reject (v1.2 item 6): REVIEW only, gated + audited in the ViewModel.
            if (from == TicketState.REVIEW && canApprove) {
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text(if (isIndonesian) "Catatan keputusan (opsional)" else "Decision note (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Button(onClick = { onApproveTicket(ticket, note) }) { Text(if (isIndonesian) "Setujui" else "Approve") }
                    OutlinedButton(onClick = { onRejectTicket(ticket, note) }) { Text(if (isIndonesian) "Tolak" else "Reject") }
                }
            }
            // Approver delegation (v1.2 item 2): Admin/Moderator only.
            if (canManageApprovers) {
                OutlinedButton(onClick = { onLoadApprovers(ticket); showApprovers = true }) {
                    Text(if (isIndonesian) "Penyetuju" else "Approvers")
                }
            }
        }
    }

    if (showApprovers) {
        ApproversDialog(
            isIndonesian = isIndonesian,
            ticket = ticket,
            agents = agents,
            ticketApprovers = ticketApprovers,
            roomApprovers = roomApprovers,
            onGrantApprover = { agentId -> onGrantApprover(ticket, agentId) },
            onRevokeApprover = { agentId -> onRevokeApprover(ticket, agentId) },
            onGrantRoomApprover = { agentId -> onGrantRoomApprover(ticket.roomId, agentId) },
            onRevokeRoomApprover = { agentId -> onRevokeRoomApprover(ticket.roomId, agentId) },
            onDismiss = { showApprovers = false },
        )
    }
}

@Composable
private fun ApproversDialog(
    isIndonesian: Boolean = true,
    ticket: TicketEntity,
    agents: List<Agent>,
    ticketApprovers: List<TicketApproverEntity>,
    roomApprovers: List<RoomApproverEntity>,
    onGrantApprover: (String) -> Unit,
    onRevokeApprover: (String) -> Unit,
    onGrantRoomApprover: (String) -> Unit,
    onRevokeRoomApprover: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val ticketApproverIds = ticketApprovers.map { it.approverId }.toSet()
    val roomApproverIds = roomApprovers.map { it.userOrAgentId }.toSet()
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = LocalDialogAlpha.current),
        title = { Text("${if (isIndonesian) "Penyetuju" else "Approvers"} — ${ticket.title}") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                Text(
                    if (isIndonesian) "Penyetuju tiket" else "Ticket approvers",
                    style = MaterialTheme.typography.titleSmall,
                )
                if (agents.isEmpty()) {
                    Text(
                        if (isIndonesian) "Belum ada agen." else "No agents yet.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                agents.forEach { agent ->
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text(agent.name, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        if (ticketApproverIds.contains(agent.id)) {
                            OutlinedButton(onClick = { onRevokeApprover(agent.id) }) { Text(if (isIndonesian) "Cabut" else "Revoke") }
                        } else {
                            Button(onClick = { onGrantApprover(agent.id) }) { Text(if (isIndonesian) "Beri" else "Grant") }
                        }
                    }
                }
                Text(if (isIndonesian) "Penyetuju room (channel ini)" else "Room approvers (this channel)", style = MaterialTheme.typography.titleSmall)
                agents.forEach { agent ->
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text(agent.name, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        if (roomApproverIds.contains(agent.id)) {
                            OutlinedButton(onClick = { onRevokeRoomApprover(agent.id) }) { Text(if (isIndonesian) "Cabut" else "Revoke") }
                        } else {
                            Button(onClick = { onGrantRoomApprover(agent.id) }) { Text(if (isIndonesian) "Beri" else "Grant") }
                        }
                    }
                }
                Text(
                    if (isIndonesian) {
                        "Pemberian hak tercatat di audit. Mencabut hak tidak membatalkan persetujuan yang sudah diberikan."
                    } else {
                        "Grants are audited. Revoking does not invalidate approvals already given."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(if (isIndonesian) "Tutup" else "Close") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CreateTicketDialog(
    isIndonesian: Boolean = true,
    agents: List<Agent>,
    onDismiss: () -> Unit,
    onCreate: (String, String, String?) -> Unit,
) {
    var title by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var selectedAgent by remember { mutableStateOf<Agent?>(agents.firstOrNull()) }
    var expanded by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = LocalDialogAlpha.current),
        title = { Text(if (isIndonesian) "Tiket Tugas Baru" else "New Task Ticket") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(if (isIndonesian) "Judul tugas" else "Task title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text(if (isIndonesian) "Deskripsi / instruksi untuk AI" else "Description / instructions for AI") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
                ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
                    OutlinedTextField(
                        value = selectedAgent?.let { "${it.name} (${it.provider})" } ?: if (isIndonesian) "Belum ditugaskan" else "Unassigned",
                        onValueChange = {},
                        readOnly = true,
                        label = { Text(if (isIndonesian) "Tugaskan ke Agen AI" else "Assign to AI Agent") },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
                        modifier = Modifier.menuAnchor().fillMaxWidth(),
                    )
                    ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        DropdownMenuItem(
                            text = { Text(if (isIndonesian) "Belum ditugaskan (OPEN)" else "Unassigned (OPEN)") },
                            onClick = { selectedAgent = null; expanded = false },
                        )
                        agents.forEach { a ->
                            DropdownMenuItem(
                                text = { Text("${a.name} (${a.provider})") },
                                onClick = { selectedAgent = a; expanded = false },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { if (title.isNotBlank()) onCreate(title, description, selectedAgent?.id) },
                enabled = title.isNotBlank(),
            ) { Text(if (isIndonesian) "Buat" else "Create") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(if (isIndonesian) "Batal" else "Cancel") } },
    )
}

/**
 * Label workflow dwibahasa untuk UI (v1.2.3). Bahasa Inggris memakai
 * [workflowLabel] dari domain apa adanya; Indonesia diterjemahkan di
 * sini supaya model domain tidak berubah.
 */
private fun workflowLabelLocalized(
    state: TicketState,
    isQueued: Boolean = false,
    isIndonesian: Boolean = true,
): String = if (!isIndonesian) {
    state.workflowLabel(isQueued)
} else {
    when (state) {
        TicketState.OPEN -> "Open (belum diklaim)"
        TicketState.CLAIMED -> "Claimed (diklaim)"
        TicketState.IN_PROGRESS -> if (isQueued) "In progress · Antrean" else "In progress (berjalan)"
        TicketState.BLOCKED -> "Blocked (terhambat/kedaluwarsa)"
        TicketState.REVIEW -> if (isQueued) "Review · Antrean" else "Review (hasil balik mandor)"
        TicketState.DONE -> "Done (selesai)"
        TicketState.STAMPED -> "Stamped (berstempel)"
    }
}
