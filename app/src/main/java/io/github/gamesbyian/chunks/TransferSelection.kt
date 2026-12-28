package io.github.gamesbyian.chunks

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation


/** The tick on a card while selecting. The whole card is the control, so this only shows the choice. */
@Composable
internal fun SelectionMark(selected: Boolean, modifier: Modifier = Modifier) {
    Box(modifier.background(ChunksColors.Surface, CircleShape).padding(3.dp).testTag("transfer-selection-mark")) {
        Checkbox("transfer-selection", checked = selected, onCheckedChange = null)
    }
}

/** The selection's count and actions, between the list and the footer. A long set of actions scrolls inside it. */
@Composable
internal fun SelectionDock(actions: @Composable () -> Unit) {
    val most = LocalConfiguration.current.screenHeightDp.dp * .45f
    Column(Modifier.fillMaxWidth().background(ChunksColors.SurfaceRaised).heightIn(max = most).testTag("transfers-selection-actions")
        .verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) { actions() }
}

internal enum class TransferTool { NONE, SHORTCUTS, NAMES }

/** Find files and Discover side by side under the search, and the lists and tools used now and then behind "⋮". */
@Composable
internal fun TransferToolButtons(
    findingFiles: Boolean, enabled: Boolean, onFindFiles: () -> Unit,
    onDiscover: (() -> Unit)?, onShortcuts: () -> Unit,
    /** Null when there is nothing whose text could be selected. */
    onSelectText: (() -> Unit)?, onNames: () -> Unit, onDevice: () -> Unit
) = Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    ResponsiveActionGroup(Modifier.weight(1f), maxColumns = 2) { place ->
        OutlinedButton(onClick = onFindFiles, enabled = enabled, modifier = place.testTag("transfers-find-files")) {
            GlyphLabel(R.drawable.chunks_glyph_scan, if (findingFiles) "Done finding files" else "Find files…")
        }
        if (onDiscover != null) OutlinedButton(onClick = onDiscover, modifier = place.testTag("transfers-discover")) {
            GlyphLabel(R.drawable.chunks_glyph_feed, "Discover")
        }
    }
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, contentPadding = PaddingValues(0.dp),
            modifier = Modifier.size(48.dp).testTag("transfers-list-menu").semantics { contentDescription = "Pinned, recent and list tools" }) {
            Text("⋮", style = MaterialTheme.typography.titleLarge)
        }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            @Composable fun tool(label: String, tag: String, act: (() -> Unit)?) {
                if (act != null) DropdownMenuItem({ Text(label) }, onClick = { open = false; act() },
                    modifier = Modifier.heightIn(min = 48.dp).testTag(tag))
            }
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
