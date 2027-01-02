package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

@Composable
private fun LocalPlaceList(rows: List<LocalPlaceShortcuts.Row>, selected: LocalDownloadPlace?, enabled: Boolean,
    recent: List<String>, suggestedPlaces: Set<String>, onChoose: (LocalPlaceChoice) -> Unit) {
    Column(Modifier.fillMaxWidth().selectableGroup()) {
        rows.forEach { (choice, pinned) ->
            val isSelected = choice.place == selected
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = isSelected, enabled = enabled && choice.verified,
                role = Role.RadioButton, onClick = { onChoose(choice) }).padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                RadioButton("LocalDownloadPlacePicker.1", selected = isSelected, onClick = null, enabled = enabled && choice.verified)
                Column(Modifier.padding(start = 8.dp)) {
                    Text(choice.place.title)
                    if (choice.verified && !isSelected) {
                        val reason = when {
                            LocalAddPlacePolicy.identity(choice.place) in suggestedPlaces ->
                                tr("local_add_place_picker.suggested_related_episode", "Used for transfers with similar episode names.")
                            pinned -> tr("local_add_place_picker.suggested_pinned_location", "Suggested because you pinned this location.")
                            LocalPlaceShortcuts.key(choice.place) == recent.firstOrNull() ->
                                tr("local_add_place_picker.suggested_recent_location", "Suggested because you used this location recently.")
                            else -> null
                        }
                        reason?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                    Text(choice.failure?.let { tr("local_add_place_picker.unavailable", "Unavailable: {value}", it) } ?: choice.place.detail, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

/**
 * Where this one Add saves. Picking a place changes this Add only; saving a default is its own action.
 * The form's Save to line already names the current place, so this doesn't repeat it.
 */
@Composable
internal fun LocalAddPlaceChoices(
    resolution: LocalPlaceResolution?, enabled: Boolean, defaultResolution: LocalPlaceResolution?,
    onChoose: (LocalPlaceChoice) -> Unit, onUseDefault: () -> Unit = {}, onSaveDefault: (LocalPlaceChoice) -> Unit = {},
    onUseAutomatic: () -> Unit = {}, onRequestStoragePermission: () -> Unit = {},
    shortcuts: LocalPlaceShortcuts = LocalPlaceShortcuts(), onPin: ((LocalPlaceChoice?) -> Unit)? = null,
    onClearRecent: () -> Unit = {}, suggestedPlaces: Set<String> = emptySet()
) {
    if (resolution == null) return
    val small = MaterialTheme.typography.bodySmall
    val oneTime = resolution.provenance == LocalPlaceResolution.Provenance.CURRENT_ADD
    val rows = remember(resolution.choices, shortcuts, suggestedPlaces) {
        shortcuts.rows(resolution.choices).sortedBy {
            LocalAddPlacePolicy.identity(it.choice.place) !in suggestedPlaces
        }
    }
    val selectedRow = rows.singleOrNull { it.choice.place == resolution.selected && it.choice.verified }
    val chosen = selectedRow?.choice
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        LocalPlaceList(rows, resolution.selected, enabled, shortcuts.recent, suggestedPlaces, onChoose)
        if (shortcuts.pinned != null && rows.singleOrNull { it.pinned && it.choice.verified } == null)
            Text(tr("local_add_place_picker.pinned_download_location_is_unavailable", "Pinned download location is unavailable."), style = small)
        resolution.notice?.let {
            SelectableMessage(it, style = small, color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite })
        }
        if (oneTime) Text(when {
            defaultResolution?.provenance == LocalPlaceResolution.Provenance.FALLBACK ->
                tr("local_add_place_picker.for_this_add_only_your_saved_default",
                    "For this Add only. Your saved default is unavailable, so new Adds use a temporary location.")
            defaultResolution?.selected != null -> tr("local_add_place_picker.for_this_add_only_default",
                "For this Add only. Default: {selectedTitle}",
                defaultResolution.selected.title)
            else -> tr("local_add_place_picker.for_this_add_only", "For this Add only.")
        }, style = small)
        val clipboard = rememberInformationClipboard(resolution.selected ?: "", sensitive = true) { enabled }
        ResponsiveActionGroup(maxColumns = 2) { cell ->
            if (oneTime) OutlinedButton(onUseDefault, cell, enabled = enabled) { Text(tr("common.use_default", "Use default")) }
            if (oneTime && chosen != null) OutlinedButton({ onSaveDefault(chosen) }, cell, enabled = enabled) { Text(tr("common.save_as_default",
                "Save as default")) }
            if (resolution.provenance == LocalPlaceResolution.Provenance.SAVED_CHOICE ||
                resolution.provenance == LocalPlaceResolution.Provenance.FALLBACK)
                OutlinedButton(onUseAutomatic, cell, enabled = enabled) { Text(tr("common.forget_default", "Forget default")) }
            if (onPin != null && chosen != null && selectedRow?.pinned == false)
                OutlinedButton({ onPin(chosen) }, cell, enabled = enabled) { Text(if (shortcuts.pinned == null) tr("common.pin", "Pin") else tr("local_add_place_picker.pin_instead",
                    "Pin instead")) }
            else if (onPin != null && shortcuts.pinned != null)
                OutlinedButton({ onPin(null) }, cell, enabled = enabled) { Text(tr("common.unpin", "Unpin")) }
            if (resolution.selected != null)
                OutlinedButton({ clipboard.copy(resolution.selected.title) }, cell, enabled = enabled) { Text(tr("local_add_place_picker.copy_name",
                    "Copy name")) }
            if (shortcuts.recent.isNotEmpty() && onPin != null)
                OutlinedButton(onClearRecent, cell, enabled = enabled) { Text(tr("local_add_place_picker.clear_recent", "Clear recent")) }
        }
        // Android 10 only: an explicit, user-started request; the regular write check still decides.
        if (resolution.choices.any { it.needsStoragePermission }) TextButton(onClick = onRequestStoragePermission, enabled = enabled,
            modifier = Modifier.heightIn(min = 48.dp)) {
            Text(tr("local_add_place_picker.allow_storage_access_for_downloads",
                "Allow storage access for Downloads/{publicFOLDERNAME}",
                LocalDownloadPlaces.PUBLIC_FOLDER_NAME))
        }
    }
}

/** Add owns the draft destination. This picker owns its device-local shortcut choices. */
@Composable
internal fun LocalAddPlaceShortcutsPicker(
    resolution: LocalPlaceResolution?, enabled: Boolean, defaultResolution: LocalPlaceResolution?,
    onChoose: (LocalPlaceChoice) -> Unit, onUseDefault: () -> Unit,
    onSaveDefault: (LocalPlaceChoice) -> Unit, onUseAutomatic: () -> Unit,
    onRequestStoragePermission: () -> Unit,
    suggestedPlaces: Set<String> = emptySet()
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    val shortcutStore = remember(context) { LocalPlaceShortcutStore(context) }
    var placeShortcuts by remember(shortcutStore) { mutableStateOf<LocalPlaceShortcuts?>(null) }
    LaunchedEffect(shortcutStore) {
        val loaded = withContext(Dispatchers.IO) {
            try { shortcutStore.read() } catch (_: SecurityException) { LocalPlaceShortcuts() }
        }
        if (placeShortcuts == null) placeShortcuts = loaded
    }
    fun updatePlaceShortcuts(update: () -> LocalPlaceShortcuts?) {
        if (saving) return
        saving = true
        notice = null
        scope.launch {
            try {
                val updated = withContext(Dispatchers.IO) {
                    try { update() } catch (_: SecurityException) { null }
                }
                if (updated == null) notice = tr("local_add_place_picker.the_download_location_shortcuts_could_not_be",
                    "The download location shortcuts could not be saved.")
                else placeShortcuts = updated
            } finally {
                saving = false
            }
        }
    }
    LocalAddPlaceChoices(
        resolution = resolution, enabled = enabled && !saving,
        defaultResolution = defaultResolution,
        onChoose = { choice ->
            onChoose(choice)
            updatePlaceShortcuts { shortcutStore.rememberChoice(choice) }
        },
        onUseDefault = onUseDefault, onSaveDefault = onSaveDefault, onUseAutomatic = onUseAutomatic,
        onRequestStoragePermission = onRequestStoragePermission,
        shortcuts = placeShortcuts ?: LocalPlaceShortcuts(),
        onPin = if (placeShortcuts == null) null else { choice ->
            updatePlaceShortcuts { shortcutStore.pin(choice) }
        },
        onClearRecent = { updatePlaceShortcuts { shortcutStore.clearRecent() } },
        suggestedPlaces = suggestedPlaces
    )
    notice?.let {
        Text(it, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite })
    }
}
