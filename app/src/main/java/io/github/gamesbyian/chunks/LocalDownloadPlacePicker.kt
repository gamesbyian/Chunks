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
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Always shows the resolved default; changing it is optional. Only Places
 * that passed this session's write probe can be chosen, and a refused Place
 * shows why rather than disappearing.
 */
@Composable
internal fun LocalDownloadPlacePicker(
    resolution: LocalPlaceResolution?,
    enabled: Boolean,
    onChoose: (LocalPlaceChoice) -> Unit,
    onRequestStoragePermission: () -> Unit = {},
    /** Forget a saved choice; shown only while one is saved. */
    onUseAutomatic: (() -> Unit)? = null
) {
    var expanded by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val selected = resolution?.selected
        when {
            resolution == null -> Text("Checking where this device can save downloads…")
            selected == null -> SelectableMessage("No local download location is available.",
                color = MaterialTheme.colorScheme.error)
            else -> {
                Text("Saves to: " + selected.title, fontWeight = FontWeight.Bold)
                when (resolution.provenance) {
                    LocalPlaceResolution.Provenance.AUTOMATIC ->
                        Text("Automatic local default, selected from locations checked for writing.",
                            style = MaterialTheme.typography.bodySmall)
                    LocalPlaceResolution.Provenance.SAVED_CHOICE ->
                        Text("Your saved default for future local downloads.",
                            style = MaterialTheme.typography.bodySmall)
                    LocalPlaceResolution.Provenance.FALLBACK ->
                        Text("Temporary fallback: your saved location is unavailable. " +
                            "The saved choice is preserved for when it works again.",
                            style = MaterialTheme.typography.bodySmall)
                    LocalPlaceResolution.Provenance.CURRENT_ADD ->
                        Text("For this Add only. Saving a local default is a separate action.",
                            style = MaterialTheme.typography.bodySmall)
                    null -> Unit
                }
                val clipboard = rememberInformationClipboard(selected, sensitive = true) { enabled }
                if (enabled) {
                    SelectableInformation(clipboard) {
                        Text(selected.detail, style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = { clipboard.copy(selected.title) },
                        modifier = Modifier.heightIn(min = 48.dp)) { Text("Copy location name") }
                } else {
                    Text(selected.detail, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        resolution?.notice?.let {
            SelectableMessage(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite })
        }
        // Android 10 only: an explicit, user-started request. Granting it lets
        // the regular write probe decide; it is never asked for on its own.
        if (resolution != null && resolution.choices.any { it.needsStoragePermission }) {
            TextButton(onClick = onRequestStoragePermission, enabled = enabled,
                modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Allow storage access for Downloads/" + LocalDownloadPlaces.PUBLIC_FOLDER_NAME)
            }
        }
        if (resolution != null && resolution.choices.size > 1) {
            TextButton(onClick = { expanded = !expanded }, enabled = enabled,
                modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (expanded) "Done choosing location" else "Change download location")
            }
        }
        val savedChoice = resolution?.provenance == LocalPlaceResolution.Provenance.SAVED_CHOICE ||
            resolution?.provenance == LocalPlaceResolution.Provenance.FALLBACK
        if (savedChoice && onUseAutomatic != null) {
            TextButton(onClick = onUseAutomatic, enabled = enabled,
                modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Use automatic location for new local downloads")
            }
        }
        if (expanded && resolution != null) {
            LocalPlaceList(resolution, enabled) { onChoose(it); expanded = false }
            Text("Your choice is remembered for new local Adds only. Existing transfers keep their files where they are.",
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun LocalPlaceList(resolution: LocalPlaceResolution, enabled: Boolean, pinned: String? = null, recent: List<String> = emptyList(),
    onChoose: (LocalPlaceChoice) -> Unit) {
    // A pinned place comes first, then the ones used most recently.
    fun rank(choice: LocalPlaceChoice) = LocalPlaceShortcuts.key(choice.place).let { key ->
        if (key == pinned) -1 else recent.indexOf(key).let { if (it < 0) Int.MAX_VALUE else it } }
    Column(Modifier.fillMaxWidth().selectableGroup()) {
        resolution.choices.sortedBy(::rank).forEach { choice ->
            val isSelected = choice.place == resolution.selected
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = isSelected, enabled = enabled && choice.verified,
                role = Role.RadioButton, onClick = { onChoose(choice) }).padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = isSelected, onClick = null, enabled = enabled && choice.verified)
                Column(Modifier.padding(start = 8.dp)) {
                    Text(choice.place.title + if (rank(choice) == -1) " · pinned" else "")
                    Text(choice.failure?.let { "Unavailable: $it" } ?: choice.place.detail, style = MaterialTheme.typography.bodySmall)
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
    shortcuts: LocalPlaceShortcuts = LocalPlaceShortcuts(), onPin: ((LocalPlaceChoice?) -> Unit)? = null, onClearRecent: () -> Unit = {}
) {
    if (resolution == null) return
    val small = MaterialTheme.typography.bodySmall
    val oneTime = resolution.provenance == LocalPlaceResolution.Provenance.CURRENT_ADD
    val chosen = resolution.choices.singleOrNull { it.place == resolution.selected && it.verified }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        LocalPlaceList(resolution, enabled, shortcuts.pinned, shortcuts.recent, onChoose)
        if (shortcuts.pinned != null && shortcuts.available(shortcuts.pinned, resolution.choices) == null)
            Text("Pinned download location is unavailable.", style = small)
        resolution.notice?.let {
            SelectableMessage(it, style = small, color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite })
        }
        if (oneTime) Text(when {
            defaultResolution?.provenance == LocalPlaceResolution.Provenance.FALLBACK ->
                "For this Add only. Your saved default is unavailable, so new Adds use a temporary location."
            defaultResolution?.selected != null -> "For this Add only. Default: " + defaultResolution.selected.title
            else -> "For this Add only."
        }, style = small)
        val clipboard = rememberInformationClipboard(resolution.selected ?: "", sensitive = true) { enabled }
        ResponsiveActionGroup(maxColumns = 2) { cell ->
            if (oneTime) OutlinedButton(onUseDefault, cell, enabled = enabled) { Text("Use default") }
            if (oneTime && chosen != null) OutlinedButton({ onSaveDefault(chosen) }, cell, enabled = enabled) { Text("Save as default") }
            if (resolution.provenance == LocalPlaceResolution.Provenance.SAVED_CHOICE ||
                resolution.provenance == LocalPlaceResolution.Provenance.FALLBACK)
                OutlinedButton(onUseAutomatic, cell, enabled = enabled) { Text("Forget default") }
            if (onPin != null && chosen != null && LocalPlaceShortcuts.key(chosen.place) != shortcuts.pinned)
                OutlinedButton({ onPin(chosen) }, cell, enabled = enabled) { Text(if (shortcuts.pinned == null) "Pin" else "Pin instead") }
            else if (onPin != null && shortcuts.pinned != null)
                OutlinedButton({ onPin(null) }, cell, enabled = enabled) { Text("Unpin") }
            if (resolution.selected != null)
                OutlinedButton({ clipboard.copy(resolution.selected.title) }, cell, enabled = enabled) { Text("Copy name") }
            if (shortcuts.recent.isNotEmpty() && onPin != null)
                OutlinedButton(onClearRecent, cell, enabled = enabled) { Text("Clear recent") }
        }
        // Android 10 only: an explicit, user-started request; the regular write check still decides.
        if (resolution.choices.any { it.needsStoragePermission }) TextButton(onClick = onRequestStoragePermission, enabled = enabled,
            modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Allow storage access for Downloads/" + LocalDownloadPlaces.PUBLIC_FOLDER_NAME)
        }
    }
}

/** Add owns the draft destination. This picker owns its device-local shortcut choices. */
@Composable
internal fun LocalAddPlaceShortcutsPicker(
    resolution: LocalPlaceResolution?, enabled: Boolean, defaultResolution: LocalPlaceResolution?,
    onChoose: (LocalPlaceChoice) -> Unit, onUseDefault: () -> Unit,
    onSaveDefault: (LocalPlaceChoice) -> Unit, onUseAutomatic: () -> Unit,
    onRequestStoragePermission: () -> Unit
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
    fun updatePlaceShortcuts(update: () -> Boolean) {
        if (saving) return
        saving = true
        notice = null
        scope.launch {
            try {
                val updated = withContext(Dispatchers.IO) {
                    try { if (update()) shortcutStore.read() else null } catch (_: SecurityException) { null }
                }
                if (updated == null) notice = "The download location shortcuts could not be saved."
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
        onClearRecent = { updatePlaceShortcuts { shortcutStore.clearRecent() } }
    )
    notice?.let {
        Text(it, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite })
    }
}
