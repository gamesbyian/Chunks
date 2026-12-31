package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentHue
import io.github.gamesbyian.chunks.model.EnvironmentId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Per-environment appearance preference, keyed by immutable identity.
 * These choices never authorize remote commands or mutate transfer metadata.
 */
@Composable
internal fun EnvironmentColourPreference(
    id: EnvironmentId,
    label: String,
    /** Distinguishes identically named saved servers in TalkBack. */
    accessibilityLabel: String = label
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val appearance = LocalEnvironmentAppearance.current
    val palette = appearance.palette
    var expanded by rememberSaveable(id.value) { mutableStateOf(false) }
    var saving by remember(id) { mutableStateOf(false) }
    var notice by remember(id) { mutableStateOf<String?>(null) }
    val selected = palette.hueOf(id)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedButton(onClick = { expanded = !expanded },
            modifier = Modifier.heightIn(min = 48.dp).semantics {
                stateDescription = if (expanded) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed")
                contentDescription = tr("environment_colour_preference.choose_colour_for",
                    "Choose colour for {accessibilityLabel}",
                    accessibilityLabel)
            }) {
            Text(tr("environment_colour_preference.colour_hide_choices",
                "{label} colour: {selectedLabel}{expanded, select, yes { · Hide choices} other { · Change}}",
                label, (selected?.label ?: tr("common.automatic", "Automatic")), expanded))
        }
        if (expanded) {
            Text(tr("environment_colour_preference.display_only_this_never_changes_the_connection",
                "Display only. This never changes the connection or its transfers."),
                style = MaterialTheme.typography.bodySmall)
            HueChoices(selected, { it!!.displayColor }, accessibilityLabel, !saving) { hue ->
                saving = true
                scope.launch {
                    val saved = withContext(Dispatchers.IO) {
                        EnvironmentColourStore(context).choose(id, hue!!)
                    }
                    notice = if (saved) null else tr("common.could_not_save_this_colour", "Could not save this colour.")
                    saving = false
                }
            }
            if (id in palette.chosen) {
                OutlinedButton(onClick = {
                    saving = true
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) {
                            EnvironmentColourStore(context).restoreAutomatic(id)
                        }
                        notice = if (ok) null else tr("environment_colour_preference.could_not_restore_automatic_colour",
                            "Could not restore automatic colour.")
                        saving = false
                    }
                }, enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(tr("environment_colour_preference.restore_automatic_colour", "Restore automatic colour"))
                }
            }
        }
        (notice ?: tr("environment_colour_preference.colour_preferences_could_not_be_read", "Colour preferences could not be read.").takeIf { appearance.readFailed })?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    }
}
