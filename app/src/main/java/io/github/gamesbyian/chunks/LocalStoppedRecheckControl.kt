package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalCommandResult
import io.github.gamesbyian.chunks.engine.LocalFolderOwner

/**
 * "Recheck files" for a STOPPED local job in canonical Details. libtorrent reads
 * every piece and stops the job again by itself; nothing downloads, uploads or
 * writes payload. Shares the local change lock with Start/Stop.
 */
@Composable
internal fun LocalStoppedRecheckControl(
    owner: LocalFolderOwner,
    recheck: () -> LocalCommandResult?
) {
    val busy = LocalDetailsRuns.checking(owner)
    val outcome = LocalDetailsRuns.checkFeedback(owner)
    val onDashboard = LocalDetailsNav.current != null
    DetailsColumn(Modifier.fillMaxWidth(), 6.dp) {
        DashboardAction(DetailsAction.RECHECK, Modifier.fillMaxWidth()) { cell ->
            if (onDashboard) ActionTile(if (busy) "Checking…" else "Recheck", ChunksColors.Yellow,
                onClick = { LocalDetailsRuns.recheck(owner, recheck) }, enabled = !busy,
                modifier = cell.testTag(ChunksSemantics.DETAILS_LOCAL_RECHECK), icon = R.drawable.chunks_glyph_refresh, compact = true,
                identity = "Recheck")
            else OutlinedButton(
                onClick = { LocalDetailsRuns.recheck(owner, recheck) },
                enabled = !busy,
                modifier = cell.heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_RECHECK)
            ) { Text(if (busy) "Checking files…" else "Recheck files") }
        }
        if (!onDashboard) Text("Reads the files already on this device and recounts verified pieces. " +
            "Nothing is downloaded or changed.", style = MaterialTheme.typography.bodySmall)
        outcome?.let {
            Text(it, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}

/** A running transfer keeps Recheck in its place, and a tap says what to do first. Nothing is read or stopped. */
@Composable
internal fun LocalRunningRecheck() {
    var asked by remember { mutableStateOf(false) }
    DashboardAction(DetailsAction.RECHECK, Modifier) { cell ->
        ActionTile("Recheck", ChunksColors.Yellow, onClick = { asked = true }, unavailable = true, modifier = cell,
            icon = R.drawable.chunks_glyph_refresh, compact = true)
    }
    if (asked) OnDetailsDashboard {
        Text("Stop this transfer first, then recheck its files.", style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
