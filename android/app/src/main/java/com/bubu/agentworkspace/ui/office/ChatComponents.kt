package com.bubu.agentworkspace.ui.office

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.FloatingActionButton
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.bubu.agentworkspace.domain.model.AttachmentKind
import com.bubu.agentworkspace.domain.model.ChatMessage
import com.bubu.agentworkspace.domain.model.ComposerAttachment
import com.bubu.agentworkspace.domain.model.MentionTarget
import com.bubu.agentworkspace.ui.wallpaper.translucentCardColors

@Composable
fun ChatMessageList(
    messages: List<ChatMessage>,
    onReply: (String) -> Unit,
    onJumpToQuoted: (String) -> Unit,
    onAck: (String) -> Unit,
    isIndonesian: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex)
    }
    Box(modifier) {
        LazyColumn(state = listState, modifier = Modifier.fillMaxWidth()) {
            items(messages, key = { it.id }) { message ->
                ChatBubble(message, onReply, onJumpToQuoted, onAck, isIndonesian)
            }
        }
        if (messages.size > 3) {
            FloatingActionButton(
                onClick = {
                    scope.launch { listState.animateScrollToItem(messages.lastIndex) }
                },
                modifier = Modifier.padding(12.dp),
            ) { Text("↓") }
        }
    }
}

@Composable
fun ChatBubble(
    message: ChatMessage,
    onReply: (String) -> Unit,
    onJumpToQuoted: (String) -> Unit,
    onAck: (String) -> Unit,
    isIndonesian: Boolean = true,
) {
    val containerColor = when (message.senderType) {
        "system" -> MaterialTheme.colorScheme.surfaceVariant
        "agent" -> MaterialTheme.colorScheme.secondaryContainer
        else -> MaterialTheme.colorScheme.surface
    }
    Card(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        colors = translucentCardColors(containerColor),
    ) {
        Column(Modifier.padding(10.dp)) {
            Text(
                "${message.senderName} • " + when (message.senderType) {
                    "system" -> if (isIndonesian) "Sistem" else "System"
                    "agent" -> if (isIndonesian) "Agen" else "Agent"
                    "human" -> if (isIndonesian) "Pengguna" else "User"
                    else -> message.senderType
                },
                style = MaterialTheme.typography.labelMedium,
            )
            message.replyTo?.let { quoted ->
                Card(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
                        .clickable { onJumpToQuoted(quoted.messageId) },
                    colors = translucentCardColors(MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Column(Modifier.padding(8.dp)) {
                        Text("↩ ${quoted.authorName}", style = MaterialTheme.typography.labelSmall)
                        Text(quoted.text.take(200), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(message.body)
            if (message.mentions.isNotEmpty()) {
                Row(
                    modifier = Modifier.padding(top = 6.dp).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    message.mentions.forEach { mention ->
                        MentionChip(mention)
                    }
                }
            }
            if (message.attachments.isNotEmpty()) {
                message.attachments.forEach { attachment ->
                    Text(
                        when (attachment.kind) {
                            AttachmentKind.FILE -> "📎 ${attachment.displayName?.takeIf { it.isNotBlank() } ?: if (isIndonesian) "berkas" else "file"}"
                            AttachmentKind.TICKET -> "🎫 ${if (isIndonesian) "Tiket" else "Ticket"}: ${attachment.displayName?.takeIf { it.isNotBlank() } ?: attachment.ref}"
                            AttachmentKind.TASK -> "✅ ${if (isIndonesian) "Tugas dibuat" else "Task created"}: ${attachment.displayName?.takeIf { it.isNotBlank() } ?: "Task"}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
            Row {
                TextButton(onClick = { onReply(message.id) }) { Text(if (isIndonesian) "Balas" else "Reply") }
                val ackLabel = if (message.acknowledgedBy.isEmpty()) "Ack" else "Ack (${message.acknowledgedBy.size})"
                TextButton(onClick = { onAck(message.id) }) { Text(ackLabel) }
            }
        }
    }
}

@Composable
fun MentionChip(mention: MentionTarget) {
    AssistChip(
        onClick = {},
        label = {
            Text("@" + mention.displayName + (mention.role?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""))
        },
    )
}

@Composable
fun StickyComposer(
    /** v1.7.19: true saat tinggi window sempit (landscape+keyboard);
     * baris sekunder disembunyikan supaya Kirim selalu muat. */
    compact: Boolean = false,
    replyingTo: String?,
    onCancelReply: () -> Unit,
    onSend: (String, List<ComposerAttachment>) -> Unit,
    onAttachFile: () -> Unit,
    onAttachTicket: () -> Unit,
    quickMentions: List<String> = listOf("@ai", "@all"),
    pendingAttachment: ComposerAttachment? = null,
    onPendingAttachmentConsumed: () -> Unit = {},
    /** Smart Switch (v1.2 item 6): null = no button (callers that do not have agents). */
    onSmartSwitch: (() -> Unit)? = null,
    /** Agent NAME to @-mention into the text (set by Smart Switch); consumed once. */
    insertMention: String? = null,
    onInsertMentionConsumed: () -> Unit = {},
    isIndonesian: Boolean = true,
    modifier: Modifier = Modifier,
    /** v1.6 Quick Prompt Bar: "Label | prompt" entries, editable, stored locally by caller. */
    quickPrompts: List<String> = emptyList(),
    onQuickPromptsChange: (List<String>) -> Unit = {},
    /** v1.6 Best-Quota Handoff prefill (full text), consumed once. */
    insertText: String? = null,
    onInsertTextConsumed: () -> Unit = {},
    onBestQuotaHandoff: (() -> Unit)? = null,
    onExportMarkdown: (() -> Unit)? = null,
) {
    var text by remember { mutableStateOf("") }
    var showPromptEditor by remember { mutableStateOf(false) }
    var attachments by remember { mutableStateOf(emptyList<ComposerAttachment>()) }
    LaunchedEffect(pendingAttachment) {
        pendingAttachment?.let {
            if (it !in attachments) attachments = attachments + it
            onPendingAttachmentConsumed()
        }
    }
    androidx.compose.runtime.LaunchedEffect(insertMention) {
        insertMention?.let {
            val mention = "@$it "
            if (!text.contains(mention)) text += mention
            onInsertMentionConsumed()
        }
    }
    LaunchedEffect(insertText) {
        insertText?.let {
            text = it
            onInsertTextConsumed()
        }
    }
    // v1.7.18 fix Kirim landscape+keyboard (konsultasi Carbon low 16 Des):
    // adjustResize di manifest sudah menyusutkan window di atas keyboard.
    // imePadding/navigationBarsPadding v1.7.17 menghitung keyboard sekali
    // lagi (dobel insets), composer kehabisan tinggi di landscape pendek,
    // textfield overlap chips dan tombol Kirim ter-clip tidak bisa ditap.
    // Jadi insets tidak ditambah lagi di sini. Saat keyboard tampil,
    // baris sekunder (quick prompt, mention, File/Tiket) disembunyikan
    // sementara supaya baris textfield+Kirim selalu muat utuh.
    // imeVisible tetap dicek untuk perangkat edge-to-edge; di setup
    // adjustResize decor-fits insets ime terbaca 0, jadi penentu utama
    // adalah compact dari tinggi BoxWithConstraints Office (v1.7.19).
    val imeVisible = compact || WindowInsets.ime.getBottom(LocalDensity.current) > 0
    Column(modifier.fillMaxWidth().padding(8.dp)) {
        if (replyingTo != null) {
            Row {
                Text(if (isIndonesian) "Membalas pesan…" else "Replying to message…", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                TextButton(onClick = onCancelReply) { Text(if (isIndonesian) "Batal" else "Cancel") }
            }
        }
        if (attachments.isNotEmpty()) {
            attachments.forEach { attachment ->
                Text(
                    (if (isIndonesian) "Terlampir: " else "Attached: ") +
                        (attachment.displayName?.takeIf { it.isNotBlank() } ?: attachment.kind.name),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        // v1.6 Quick Prompt Bar (muse-switcher concept): one tap fills
        // the composer; ✎ edits the capsules (one per line, Label | prompt).
        // v1.7.18: sembunyi saat keyboard tampil (lihat catatan imeVisible).
        if (!imeVisible) Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            quickPrompts.forEach { entry ->
                val label = entry.substringBefore("|").trim().ifBlank { entry.take(24) }
                val prompt = entry.substringAfter("|", entry).trim()
                AssistChip(
                    onClick = {
                        text = if (text.isBlank()) prompt else text.trimEnd() + " " + prompt
                    },
                    label = { Text("⚡ $label", maxLines = 1) },
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
            AssistChip(
                onClick = { showPromptEditor = true },
                label = { Text(if (isIndonesian) "✎ Prompt Cepat" else "✎ Quick Prompts", maxLines = 1) },
                modifier = Modifier.heightIn(min = 48.dp),
            )
        }
        if (!imeVisible && quickMentions.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                quickMentions.forEach { token ->
                    AssistChip(
                        onClick = {
                            val prefix = if (text.isBlank() || text.endsWith(" ")) text else "$text "
                            text = "$prefix$token "
                        },
                        label = { Text(token) },
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
        ) {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = { Text(if (isIndonesian) "Pesan… @ai, @NamaAgen, @all" else "Message… @ai, @AgentName, @all") },
                // v1.7.17: boleh menyusut di bawah min-width Material3
                // 280dp supaya tombol Kirim tidak terdorong keluar kanan.
                modifier = Modifier.weight(1f).widthIn(min = 0.dp),
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = {
                    onSend(text, attachments)
                    text = ""
                    attachments = emptyList()
                },
                enabled = text.isNotBlank() || attachments.isNotEmpty(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                modifier = Modifier.defaultMinSize(minWidth = 64.dp, minHeight = 48.dp).wrapContentWidth(),
            ) { Text(if (isIndonesian) "Kirim" else "Send", maxLines = 1, softWrap = false) }
        }
        // v1.7.18: baris File/Tiket/dll sembunyi saat keyboard tampil.
        if (!imeVisible) Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        ) {
            TextButton(onClick = onAttachFile) { Text("📎 File", maxLines = 1) }
            TextButton(onClick = onAttachTicket) { Text(if (isIndonesian) "🎫 Tiket" else "🎫 Ticket", maxLines = 1) }
            // Smart Switch (v1.2 item 6): @-mention the agent with the
            // most remaining quota. The pick + its reason are shown as
            // a notice above the tabs by the ViewModel.
            onSmartSwitch?.let { switch ->
                TextButton(onClick = switch) { Text("⚡ Smart Switch", maxLines = 1) }
            }
            onBestQuotaHandoff?.let { handoff ->
                TextButton(onClick = handoff) {
                    Text(if (isIndonesian) "↪ Lanjut Kuota Terbaik" else "↪ Best-Quota Continue", maxLines = 1)
                }
            }
            onExportMarkdown?.let { export ->
                TextButton(onClick = export) {
                    Text(if (isIndonesian) "⬇ Export .md" else "⬇ Export .md", maxLines = 1)
                }
            }
            // v1 bug (docs/10 §4.1): + Task with blank text added an empty
            // "Attached:" row. Disabled until there is draft text to turn
            // into a task, and guarded in the click handler too.
            TextButton(
                onClick = {
                    val title = text.trim().ifBlank {
                        if (isIndonesian) "Tugas baru" else "New task"
                    }
                    attachments = attachments + ComposerAttachment(AttachmentKind.TASK, displayName = title.take(80))
                    if (text.isBlank()) text = title
                },
            ) { Text(if (isIndonesian) "+ Tugas" else "+ Task", maxLines = 1) }
        }
    }

    if (showPromptEditor) {
        var edited by remember(quickPrompts) { mutableStateOf(quickPrompts.joinToString("\n")) }
        AlertDialog(
            onDismissRequest = { showPromptEditor = false },
            title = { Text(if (isIndonesian) "Prompt Cepat" else "Quick Prompts") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (isIndonesian) "Satu kapsul per baris, format: Label | isi prompt. Ketuk kapsul untuk mengisi kotak pesan."
                        else "One capsule per line, format: Label | prompt text. Tap a capsule to fill the composer.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = edited,
                        onValueChange = { edited = it },
                        label = { Text("Label | Prompt") },
                        minLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onQuickPromptsChange(edited.lines().map { it.trim() }.filter { it.isNotEmpty() }.take(20))
                    showPromptEditor = false
                }) { Text(if (isIndonesian) "Simpan" else "Save") }
            },
            dismissButton = {
                TextButton(onClick = { showPromptEditor = false }) { Text(if (isIndonesian) "Batal" else "Cancel") }
            },
        )
    }
}
