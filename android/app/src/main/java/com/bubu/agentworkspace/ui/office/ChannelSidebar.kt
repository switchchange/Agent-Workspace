package com.bubu.agentworkspace.ui.office

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.bubu.agentworkspace.domain.model.OfficeChannel

/**
 * Channel sidebar (docs/04 §1.1): channel list with unread badges and a
 * "+ Channel" button. The button is only shown when [canCreateChannel]
 * is true (Admin/Moderator) — the ViewModel enforces the same rule.
 * DM rooms are listed under a "Direct messages" header.
 */
@Composable
fun ChannelSidebar(
    channels: List<OfficeChannel>,
    selectedChannelId: String?,
    canCreateChannel: Boolean,
    onSelectChannel: (String) -> Unit,
    onCreateChannel: () -> Unit,
    isIndonesian: Boolean = true,
    modifier: Modifier = Modifier,
) {
    Column(modifier.padding(12.dp)) {
        Text("Channels", style = MaterialTheme.typography.titleMedium)
        LazyColumn(Modifier.weight(1f)) {
            items(channels.filter { !it.isDm }, key = { it.id }) { channel ->
                ChannelRow(channel, selectedChannelId == channel.id) { onSelectChannel(channel.id) }
            }
            val dms = channels.filter { it.isDm }
            if (dms.isNotEmpty()) {
                item {
                    Text(
                        if (isIndonesian) "Pesan langsung" else "Direct messages",
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
                    )
                }
                items(dms, key = { it.id }) { channel ->
                    ChannelRow(channel, selectedChannelId == channel.id) { onSelectChannel(channel.id) }
                }
            }
        }
        if (canCreateChannel) {
            Button(onClick = onCreateChannel, modifier = Modifier.fillMaxWidth()) {
                Text("+ Channel")
            }
        }
    }
}

@Composable
private fun ChannelRow(channel: OfficeChannel, selected: Boolean, onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 14.dp, horizontal = 8.dp),
    ) {
        Text(
            text = (if (channel.isDm) "DM " else "# ") + channel.name,
            style = if (selected) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        if (channel.unreadCount > 0) {
            Spacer(Modifier.width(6.dp))
            Badge { Text(channel.unreadCount.toString()) }
        }
    }
}
