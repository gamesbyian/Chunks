package io.github.gamesbyian.chunks

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation

internal const val SELECTION_ACTIONS_KEY = "selection-actions"

/** The tick on a card while selecting. The whole card is the control, so this only shows the choice. */
@Composable
internal fun SelectionMark(selected: Boolean, modifier: Modifier = Modifier) {
    Box(modifier.background(ChunksColors.Surface, CircleShape).padding(3.dp).testTag("transfer-selection-mark")) {
        Checkbox("transfer-selection", checked = selected, onCheckedChange = null)
    }
}

/** The number selected, kept in reach while the actions themselves are scrolled out of view above the list. */
@Composable
internal fun SelectionSummary(selected: Int, list: LazyListState, onActions: () -> Unit) {
    val away by remember(list) { derivedStateOf { list.layoutInfo.visibleItemsInfo.none { it.key == SELECTION_ACTIONS_KEY } } }
    if (selected == 0 || !away) return
    Row(Modifier.fillMaxWidth().background(ChunksColors.SurfaceRaised).padding(horizontal = 14.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("$selected selected", style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite })
        OutlinedButton(onClick = onActions, modifier = Modifier.heightIn(min = 48.dp).testTag("transfers-selection-actions")) {
            Text("Actions")
        }
    }
}

internal enum class TransferTool { NONE, SHORTCUTS, NAMES }

/** Finding files, and the tools used now and then, side by side under the search. */
@Composable
internal fun TransferToolButtons(
    findingFiles: Boolean, enabled: Boolean, onFindFiles: () -> Unit,
    onDiscover: (() -> Unit)?, onShortcuts: () -> Unit,
    /** Null when there is nothing whose text or names could be used. */
    onSelectText: (() -> Unit)?, onNames: (() -> Unit)?, onDevice: () -> Unit
) = ResponsiveActionGroup(maxColumns = 2) { place ->
    OutlinedButton(onClick = onFindFiles, enabled = enabled, modifier = place.testTag("transfers-find-files")) {
        GlyphLabel(R.drawable.chunks_glyph_scan, if (findingFiles) "Done finding files" else "Find files…")
    }
    var open by remember { mutableStateOf(false) }
    Box(place) {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("transfers-more-tools")) {
            GlyphLabel(R.drawable.chunks_glyph_settings, "More tools")
        }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            @Composable fun tool(label: String, tag: String, act: (() -> Unit)?) {
                if (act != null) DropdownMenuItem({ Text(label) }, onClick = { open = false; act() },
                    modifier = Modifier.heightIn(min = 48.dp).testTag(tag))
            }
            tool("Discover torrents", "transfers-discover", onDiscover)
            tool("Pinned and recent transfers", "transfers-shortcuts", onShortcuts)
            tool("Select transfer text", "transfers-select-text", onSelectText)
            tool("Review names", "transfers-review-names", onNames)
            tool("Device transfer controls", "transfers-device-controls", onDevice)
        }
    }
}

@Composable
internal fun TransferShortcutsModal(resolve: (UnifiedTransferKey) -> UnifiedTransferObservation?, label: (EnvironmentId) -> String,
                                    onDismiss: () -> Unit, onOpen: (UnifiedTransferKey) -> Unit) =
    ChunksModal("Pinned and recent transfers", onDismiss, tall = false, footer = {
        OutlinedButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Close") }
    }) { place ->
        Column(place.verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            TransferShortcutControls(resolve, label, onOpen)
        }
    }
