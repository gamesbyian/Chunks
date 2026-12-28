package io.github.gamesbyian.chunks

import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

/** What Connections offers that is not about one saved client. Each opens a page of its own. */
internal enum class ConnectionTool(val title: String, val summary: String, @DrawableRes val glyph: Int) {
    MANAGERS("Media managers", "Set up Sonarr or Radarr, or ask for an import", R.drawable.chunks_glyph_video),
    OTHER_CLIENTS("Other clients", "Look at a client without saving it", R.drawable.chunks_glyph_scan),
    NETWORK("Local network access", "Android's permission for clients near you", R.drawable.chunks_glyph_broadcast),
    OFFLINE("More offline tools", "ZIP and backup checks, new torrents, moving your setup", R.drawable.chunks_glyph_collection);

    val tag get() = "connections.tool.$name"

    companion object {
        fun available(otherClients: Boolean, sdk: Int = android.os.Build.VERSION.SDK_INT) =
            entries.filter { (it != OTHER_CLIENTS || otherClients) && (it != NETWORK || sdk >= 37) }
    }
}

@Composable
internal fun ConnectionToolList(tools: List<ConnectionTool>, open: (ConnectionTool) -> Unit) = SettingsCard {
    Column {
        tools.forEach { tool ->
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button) { open(tool) }.testTag(tool.tag)
                .padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                ChunksGlyph(tool.glyph, 22.dp, ChunksColors.TextSecondary)
                Column(Modifier.weight(1f)) {
                    Text(tool.title, style = MaterialTheme.typography.titleSmall)
                    Text(tool.summary, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
                }
            }
        }
    }
}

/** Names a group of entries in a list. */
@Composable
internal fun ConnectionHeading(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)

/** One subject of a client's settings: its name, one line on how it stands, and its controls once opened. */
@Composable
internal fun ClientSettingsSection(title: String, summary: String, open: Boolean, toggle: () -> Unit, content: @Composable () -> Unit) =
    SettingsCard(Modifier.testTag("client.section.$title")) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = toggle)
            .semantics { stateDescription = if (open) "Expanded" else "Collapsed" },
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(summary, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
            }
            Text(if (open) "−" else "+", style = MaterialTheme.typography.titleLarge, modifier = Modifier.clearAndSetSemantics { })
        }
        if (open) content()
    }

/** A longer explanation for whoever asks for it. What a choice allows is still stated when it is made. */
@Composable
internal fun AboutToggle(subject: String, open: Boolean, toggle: () -> Unit) =
    TextButton(onClick = toggle, modifier = Modifier.heightIn(min = 48.dp)
        .semantics { stateDescription = if (open) "Expanded" else "Collapsed" }) {
        Text(if (open) "Hide details" else "About $subject")
    }

/** Background checks and completion rules of one saved client. */
@Composable
internal fun ClientAutomationSections(profileId: String, open: String?, toggle: (String) -> Unit) {
    ClientSettingsSection("Background checks", "Notices and automatic work while Chunks is closed", open == "checks",
        { toggle("checks") }) { RemoteBackgroundMonitorSection(profileId) }
    ClientSettingsSection("When downloads finish", "Tell a media manager, a webhook or this device", open == "finished",
        { toggle("finished") }) { MediaCompletionHandoffSection(client = profileId) }
}
