package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

internal val LOCAL_ENGINE_SUMMARY: String get() =
    tr("local_add_about.downloads_and_seeds_with_chunks_own_engine",
        "Downloads and seeds with Chunks' own engine. Peers and trackers can see this device's IP address.")

internal val LOCAL_ENGINE_DETAILS: String get() =
    tr("local_add_about.while_a_transfer_runs_an_ongoing_notification",
        "While a transfer runs, an ongoing notification keeps it going in the background, with Stop all. Android may still stop it, " +
        "and from Android 15 limits this kind of background transfer to about 6 hours a day, after which Chunks pauses everything. " +
        "Nothing connects to the network until you add a torrent. Transfers are remembered and come back stopped after Chunks " +
        "restarts.")

/**
 * The local Add form's engine explanation: the privacy-relevant fact is always
 * visible; the background-limit detail is one labelled tap away instead of a
 * long paragraph between the Add controls and the destination.
 */
@Composable
internal fun LocalEngineAbout() {
    var open by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        val clipboard = rememberInformationClipboard(LOCAL_ENGINE_SUMMARY, sensitive = false) { true }
        SelectableInformation(clipboard) { Text(LOCAL_ENGINE_SUMMARY, style = MaterialTheme.typography.bodySmall) }
        TextButton(onClick = { open = !open },
            modifier = Modifier.heightIn(min = 48.dp)
                .semantics { stateDescription = if (open) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }) {
            Text(if (open) tr("local_add_about.hide_background_details", "Hide background details") else tr("local_add_about.about_local_downloads_in_the_background",
                "About local downloads in the background"))
        }
        if (open) SelectableInformation(clipboard) { Text(LOCAL_ENGINE_DETAILS, style = MaterialTheme.typography.bodySmall) }
    }
}
