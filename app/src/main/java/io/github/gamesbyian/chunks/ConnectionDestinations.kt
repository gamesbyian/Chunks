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
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** What Connections offers that is not about one saved client. Each opens a page of its own. */
internal enum class ConnectionTool(private val titleMessage: Message, private val summaryMessage: Message, @DrawableRes val glyph: Int) {
    SETUP(message("setup_completion.title", "Complete your setup"), message("connection_destinations.sign_in_to_the_clients_of_a_file",
        "Sign in to the clients of a settings file"), R.drawable.chunks_glyph_restore),
    MANAGERS(message("common.media_managers", "Media managers"), message("connection_destinations.set_up_sonarr_or_radarr_or_ask",
        "Set up Sonarr or Radarr, or ask for an import"), R.drawable.chunks_glyph_video),
    OTHER_CLIENTS(message("connection_destinations.other_clients", "Other clients"), message("connection_destinations.look_at_a_client_without_saving_it",
        "Look at a client without saving it"), R.drawable.chunks_glyph_scan),
    NETWORK(message("connection_destinations.local_network_access", "Local network access"), message("connection_destinations.androids_permission_for_clients_near_you",
        "Android's permission for clients near you"), R.drawable.chunks_glyph_broadcast),
    OFFLINE(message("connection_destinations.more_offline_tools", "More offline tools"), message("connection_destinations.zip_and_backup_checks_new_torrents_moving",
        "ZIP and backup checks, new torrents, moving your setup"), R.drawable.chunks_glyph_collection);
    val title: String get() = titleMessage.text
    val summary: String get() = summaryMessage.text

    val tag get() = "connections.tool.$name"

    companion object {
        fun available(otherClients: Boolean, sdk: Int = android.os.Build.VERSION.SDK_INT) =
            entries.filter { (it != SETUP || SetupCompletion.items.isNotEmpty()) && (it != OTHER_CLIENTS || otherClients) && (it != NETWORK || sdk >= 37) }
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
            .semantics { stateDescription = if (open) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") },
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
        .semantics { stateDescription = if (open) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }) {
        Text(if (open) tr("common.hide_details", "Hide details") else tr("connection_destinations.about", "About {subject}", subject))
    }

/** Background checks and completion rules of one saved client. */
@Composable
internal fun ClientAutomationSections(profileId: String, open: String?, toggle: (String) -> Unit) {
    ClientSettingsSection(tr("common.background_checks", "Background checks"), tr("connection_destinations.notices_and_automatic_work_while_chunks_is",
        "Notices and automatic work while Chunks is closed"), open == "checks",
        { toggle("checks") }) { RemoteBackgroundMonitorSection(profileId) }
    ClientSettingsSection(tr("connection_destinations.when_downloads_finish", "When downloads finish"), tr("connection_destinations.tell_a_media_manager_a_webhook_or",
        "Tell a media manager, a webhook or this device"), open == "finished",
        { toggle("finished") }) { MediaCompletionHandoffSection(client = profileId) }
}
