package io.github.gamesbyian.chunks

import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.FlowRow

/** Search only display facts. Never index a login, address, full ID or daemon locator. */
internal fun matchesAccountSearch(query: String, name: String, client: String, id: String): Boolean {
    val reference = protocolAccountReference(id)?.replace(" ", "")
    return query.trim().split(Regex("""\s+""")).all { term ->
        name.contains(term, ignoreCase = true) || client.contains(term, ignoreCase = true) ||
            reference?.contains(term, ignoreCase = true) == true
    }
}

/** Saved configuration and a verified UI session are distinct facts; inventory reads grant no session. */
internal data class ConnectionRosterEntry(
    val id: String,
    val name: String,
    val connected: Boolean,
    val profile: RememberedRemoteProfileRoster.Profile?,
    val needsAttention: Boolean = false,
    val disambiguation: String? = null
)

internal fun unifiedConnectionRoster(
    profiles: List<RememberedRemoteProfileRoster.Profile>,
    verifiedProfileId: String?,
    verifiedName: String?,
    sessionVerified: Boolean = true,
    attentionProfileId: String? = null
): List<ConnectionRosterEntry> {
    val unique = profiles.distinctBy { it.id }
    val saved = unique.mapIndexed { index, it ->
        ConnectionRosterEntry(it.id, it.label, verifiedName != null && sessionVerified && it.id == verifiedProfileId, it,
            needsAttention = (verifiedName != null && !sessionVerified && it.id == verifiedProfileId) ||
                it.id == attentionProfileId,
            disambiguation = if (unique.count { other -> other.label == it.label } > 1) "Client ${index + 1}" else null)
    }
    val transient = if (verifiedName != null && saved.none { it.id == verifiedProfileId })
        listOf(ConnectionRosterEntry(verifiedProfileId ?: "transient-verified-session", verifiedName, sessionVerified, null, !sessionVerified))
        else emptyList()
    // Stable partition, preserving persisted order within each group; never sort by aliases/URLs.
    return (transient + saved).sortedByDescending { it.connected }
}

/** A saved or signed-in client in the Connections list: who it is, how it stands, its transfers and its settings. */
@Composable
internal fun ConnectionRosterCard(entry: ConnectionRosterEntry, loading: Boolean, onPrimary: () -> Unit, onSettings: () -> Unit) {
    val spoken = entry.name + (entry.disambiguation?.let { ", $it" } ?: "")
    ConnectionCard(entry.name, listOfNotNull("rTorrent", protocolAccountReference(entry.id)?.let { "Account $it" },
            entry.disambiguation).joinToString(" · "),
        status = if (entry.connected) "Connected" + (if (entry.profile == null) " · login not remembered" else "")
            else if (entry.needsAttention) "Needs attention · connection unverified" else "Not connected",
        tone = if (entry.connected) ChunksTone.COMPLETE else if (entry.needsAttention) ChunksTone.PAUSED else ChunksTone.INACTIVE,
        Modifier.testTag("connection-profile-" + entry.id)) { cell ->
        Button(onClick = onPrimary, enabled = !loading, contentPadding = CompactButtonPadding, modifier = cell
            .then(if (entry.connected) Modifier.testTag(ChunksSemantics.CONNECTION_VIEW_TRANSFERS) else Modifier)
            .semantics { contentDescription = (if (entry.connected) "View transfers on " else "Connect to ") + spoken }) {
            if (entry.connected) GlyphLabel(R.drawable.chunks_glyph_transfers, "Transfers")
            else GlyphLabel(R.drawable.chunks_glyph_connections, "Connect")
        }
        OutlinedButton(onClick = onSettings, contentPadding = CompactButtonPadding, modifier = cell
            .testTag("connection-settings-" + entry.id)
            .semantics { contentDescription = "Settings for $spoken" }) { GlyphLabel(R.drawable.chunks_glyph_settings, "Settings") }
    }
}

/** The one look of a client in the Connections list, whichever kind it is. */
@Composable
internal fun ConnectionCard(name: String, client: String, status: String, tone: ChunksTone, modifier: Modifier = Modifier,
                            actions: @Composable (Modifier) -> Unit) =
    SettingsCard(modifier, raised = true) {
        Text(name, style = TransferTitleStyle)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically) {
            StatusPill(status, tone, chosen = null)
            Text(client, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        }
        ResponsiveActionGroup(maxColumns = 2, content = actions)
    }
