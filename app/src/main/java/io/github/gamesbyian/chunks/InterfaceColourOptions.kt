package io.github.gamesbyian.chunks

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentHue
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.TransferRowPresentation
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Every interface colour in one place, by meaning. A choice applies and is saved at once. Client colours are not here:
 * each belongs to its client's own settings, which [onClients] opens.
 */
@Composable
internal fun InterfaceColourOptions(onClients: (() -> Unit)?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state = ColourChoices.state
    var open by rememberSaveable { mutableStateOf<ColourGroup?>(null) }
    var picking by rememberSaveable { mutableStateOf<ColourRole?>(null) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    fun save(next: ColourChoices.State) {
        if (saving) return
        saving = true
        scope.launch { try { failed = !ColourChoices.choose(context, next, state) } finally { saving = false } }
    }
    SettingsCard {
        Text(tr("common.colours", "Colours"), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        ColourPreview(picking)
        Column {
            ColourGroup.entries.forEach { group ->
                ColourGroupHeader(group, open == group) {
                    open = if (open == group) null else group
                    picking = null
                }
                if (open == group) Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (group == ColourGroup.RATIO) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(state.ratio, enabled = !saving, role = Role.Switch) { save(state.copy(ratio = it)) }
                        .testTag("colours.ratio"), verticalAlignment = Alignment.CenterVertically) {
                        Text(SettingsRegistry.ratioColours.label, Modifier.weight(1f))
                        ChunksSwitch("ratio-colours", state.ratio, null)
                    }
                    if (group != ColourGroup.RATIO || state.ratio) group.roles.forEach { role ->
                        ColourRoleRow(role, picking == role) { picking = if (picking == role) null else role }
                        if (picking == role) HueChoices(state.hues[role], role::shown, "${group.title}, ${role.label}", !saving,
                            none = tr("interface_colour_options.theme_colour", "Theme colour")) { save(state.with(role, it)) }
                    }
                    if (group.roles.any { it.chosen }) TextButton(onClick = { save(state.without(group.roles)) }, enabled = !saving,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("colours.reset.${group.name}")) {
                        Text(tr("interface_colour_options.reset", "Reset {groupTitle}", group.title.lowercase()))
                    }
                }
            }
        }
        if (state.hues.isNotEmpty()) OutlinedButton(onClick = { save(state.without(ColourRole.entries)) }, enabled = !saving,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("colours.reset")) { Text(tr("interface_colour_options.reset_all_colours",
                "Reset all colours")) }
        if (failed) Text(tr("common.could_not_save_this_colour", "Could not save this colour."), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    ClientColourOptions(onClients)
}

@Composable
private fun ColourGroupHeader(group: ColourGroup, open: Boolean, onClick: () -> Unit) =
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onClick)
        .semantics { stateDescription = if (open) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }.testTag("colours.group.${group.name}"),
        horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(group.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        if (!open) group.roles.take(6).forEach { Swatch(it.color, 12) }
        Text(if (open) "−" else "+", style = MaterialTheme.typography.titleLarge, modifier = Modifier.clearAndSetSemantics { })
    }

@Composable
private fun ColourRoleRow(role: ColourRole, open: Boolean, onClick: () -> Unit) {
    val chosen = ColourChoices.state.hues[role]?.label ?: tr("interface_colour_options.theme_colour", "Theme colour")
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClickLabel = tr("interface_colour_options.choose_colour",
        "Choose colour"), onClick = onClick)
        .semantics(mergeDescendants = true) { stateDescription = chosen + if (open) ", expanded" else "" }.testTag("colours.role.${role.name}"),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Swatch(role.color, 22)
        Column(Modifier.weight(1f)) {
            Text(role.label)
            Text(chosen, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary,
                modifier = Modifier.clearAndSetSemantics { })
        }
    }
}

@Composable
private fun Swatch(color: Color, size: Int) =
    Box(Modifier.size(size.dp).background(color, CircleShape).border(1.dp, ChunksColors.Outline, CircleShape))

/** The named hues, for a client or a part of the interface. [none] offers no choice of its own, as null. */
@Composable
internal fun HueChoices(
    selected: EnvironmentHue?, shown: (EnvironmentHue?) -> Color, spoken: String, enabled: Boolean,
    none: String? = null, onChoose: (EnvironmentHue?) -> Unit
) = FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
    (listOfNotNull(none?.let { null to it }) + EnvironmentHue.entries.map { it to it.label }).forEach { (hue, name) ->
        FilterChip(selected = selected == hue, enabled = enabled, onClick = { onChoose(hue) }, label = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Swatch(shown(hue), 14)
                Text(name)
            }
        }, modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = tr("interface_colour_options.colour",
            "{spoken} colour {name}",
            spoken, name) })
    }
}

/** Two cards drawn by the transfer list itself. The first shows the state whose colour is being chosen. */
@Composable
private fun ColourPreview(picking: ColourRole?) {
    val state = ChunksTone.entries.firstOrNull { it.badge == picking || it.progress == picking }
    // On the page's own ground, as in the list.
    Box(Modifier.background(ChunksColors.Canvas, RoundedCornerShape(14.dp)).padding(8.dp).testTag("colours.preview").clearAndSetSemantics { contentDescription = tr("interface_colour_options.example_transfers_in_these_colours",
        "Example transfers in these colours") }) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ExampleCard(state?.takeUnless { it == ChunksTone.COMPLETE } ?: ChunksTone.ACTIVE, EnvironmentHue.CYAN)
            ExampleCard(ChunksTone.COMPLETE, EnvironmentHue.BLUE)
        }
        // An example only: nothing on it can be pressed.
        Box(Modifier.matchParentSize().pointerInput(Unit) { })
    }
}

@Composable
private fun ExampleCard(tone: ChunksTone, hue: EnvironmentHue) {
    val complete = tone == ChunksTone.COMPLETE
    val moving = tone == ChunksTone.ACTIVE || complete
    val row = remember(tone) {
        UnifiedTransferObservation(
            key = UnifiedTransferKey.of(EXAMPLE, (if (complete) "c" else "a").repeat(40)),
            displayName = if (complete) tr("interface_colour_options.example_that_is_sharing", "Example that is sharing") else tr("interface_colour_options.example_transfer", "Example transfer"),
            originalName = tr("interface_colour_options.example", "Example"), sizeBytes = 4L shl 30, progressPpm = if (complete) 1_000_000 else 620_000,
            started = when (tone) { ChunksTone.PAUSED -> false; ChunksTone.INACTIVE -> null; else -> true },
            downloadBytesPerSecond = if (tone == ChunksTone.ACTIVE) 5L shl 20 else 0, uploadBytesPerSecond = if (moving) 900L shl 10 else 0,
            peers = 12, hasError = tone == ChunksTone.ERROR, ratioThousandths = if (complete) 1_350 else 420,
            checkingExistingData = tone == ChunksTone.CHECKING)
    }
    CombinedTransferRow(row, tr("interface_colour_options.example_client", "Example client"), hue, source = remember(row) {
        EnvironmentTransferSnapshot(EXAMPLE, EnvironmentAvailability.LIVE, true, 1L, listOf(row)) },
        onDetails = { }, onToggleExpanded = { }, presentation = TransferRowPresentation(textOnly = true))
}

private val EXAMPLE = EnvironmentId("server:example")

/** Whether clients have colours, and the way to each client's own. */
@Composable
private fun ClientColourOptions(onClients: (() -> Unit)?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val appearance = LocalEnvironmentAppearance.current
    val shown = appearance.shown
    var saving by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    SettingsCard {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(shown, enabled = !saving, role = Role.Switch) { requested ->
            saving = true
            scope.launch {
                val saved = withContext(Dispatchers.IO) { EnvironmentColourStore(context).setShowEnvironmentColours(requested) }
                notice = if (saved) null else tr("interface_colour_options.could_not_save_show_client_colours",
                    "Could not save Show client colours.")
                saving = false
            }
        }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(tr("common.show_client_colours", "Show client colours"), modifier = Modifier.weight(1f))
            ChunksSwitch(identity = "client-colours", checked = shown, onCheckedChange = null)
        }
        (notice ?: tr("interface_colour_options.colour_preference_could_not_be_read", "Colour preference could not be read.").takeIf { appearance.readFailed })?.let {
            SelectableMessage(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        Text(tr("interface_colour_options.client_colours_can_be_changed_in_each",
            "Client colours can be changed in each client's settings."), style = MaterialTheme.typography.bodySmall)
        if (onClients != null) OutlinedButton(onClick = onClients,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("colours.clients")) {
            GlyphLabel(R.drawable.chunks_glyph_connections, tr("common.client_settings", "Client settings"))
        }
        // Connections holds remote clients only, so this device's own colour is here.
        EnvironmentColourPreference(io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL, tr("common.local", "Local"))
    }
}
