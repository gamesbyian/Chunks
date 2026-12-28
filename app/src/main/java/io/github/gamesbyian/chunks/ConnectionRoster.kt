package io.github.gamesbyian.chunks

import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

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

@Composable
internal fun ConnectionRosterCard(entry: ConnectionRosterEntry, loading: Boolean,
                                  onPrimary: () -> Unit, onManage: () -> Unit, onSettings: (() -> Unit)? = null) {
    Card(Modifier.fillMaxWidth().testTag("connection-profile-" + entry.id),
        colors = CardDefaults.cardColors(containerColor = ChunksColors.SurfaceRaised)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ChunksGlyph(R.drawable.chunks_glyph_connections, 24.dp,
                    if (entry.connected) ChunksColors.Green else ChunksColors.TextSecondary)
                Text(entry.name, style = TransferTitleStyle, modifier = Modifier.weight(1f))
            }
            protocolAccountReference(entry.id)?.let { Text("rTorrent · Account $it", style = MaterialTheme.typography.bodySmall) }
            entry.disambiguation?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
            StatusPill(if (entry.connected) "Connected" + (if (entry.profile == null) " · login not remembered" else "")
                else if (entry.needsAttention) "Needs attention · connection unverified"
                else "Disconnected · saved profile",
                if (entry.connected) ChunksTone.COMPLETE else if (entry.needsAttention) ChunksTone.PAUSED else ChunksTone.INACTIVE, chosen = null)
            ResponsiveActionGroup(maxColumns = 2) { cell ->
                Button(onClick = onPrimary, enabled = !loading, modifier = cell
                    .then(if (entry.connected) Modifier.testTag(ChunksSemantics.CONNECTION_VIEW_TRANSFERS) else Modifier)
                    .semantics {
                    contentDescription = (if (entry.connected) "View transfers on " else "Connect to ") + entry.name + (entry.disambiguation?.let { ", $it" } ?: "")
                }) { Text(if (entry.connected) "View transfers" else "Connect") }
                OutlinedButton(onClick = onManage, modifier = cell.semantics {
                    contentDescription = "Manage " + entry.name + (entry.disambiguation?.let { ", $it" } ?: "")
                }) { GlyphLabel(R.drawable.chunks_glyph_settings, "Manage") }
            }
            if (entry.connected && onSettings != null) OutlinedButton(onClick = onSettings,
                enabled = !loading, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Review client settings")
            }
        }
    }
}
