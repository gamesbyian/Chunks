package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import io.github.gamesbyian.chunks.l10n.tr

/** App-wide switches that change only how Chunks looks or explains itself. */
internal enum class DisplayOption(val key: String, val usual: Boolean) {
    CLIENT_STRIPE("card-client-stripe", true),
    CLIENT_NAME("card-client-name", true),
    FOOTER_COLOURED("footer-coloured", true),
    FOOTER_HIGHLIGHT("footer-highlight", false),
    NAMING_REMINDER("naming-reminder", true);

    val setting: SettingDescriptor get() = when (this) {
        CLIENT_STRIPE -> SettingsRegistry.clientStripe
        CLIENT_NAME -> SettingsRegistry.clientName
        FOOTER_COLOURED -> SettingsRegistry.footerColoured
        FOOTER_HIGHLIGHT -> SettingsRegistry.footerHighlight
        NAMING_REMINDER -> SettingsRegistry.namingReminder
    }

    /** Snapshot state, so every reader follows a saved change at once. */
    val on: Boolean get() = InterfaceDisplay.changed[this] ?: usual
}

/** Owner of the [DisplayOption] values, stored with the theme and colours. */
internal object InterfaceDisplay {
    var changed by mutableStateOf<Map<DisplayOption, Boolean>>(emptyMap())
        private set

    /** Called once before the first frame. An unreadable value keeps the usual look. */
    fun load(context: Context) {
        changed = try {
            val prefs = AppearancePreferences.preferences(context)
            DisplayOption.entries.filter { prefs.contains(it.key) }.associateWith { prefs.getBoolean(it.key, it.usual) }
        } catch (_: RuntimeException) { emptyMap() }
    }

    /** Applied only after it was saved, so a restart cannot quietly change the look. */
    suspend fun choose(context: Context, option: DisplayOption, on: Boolean, reviewed: Boolean = option.on): Boolean =
        AppearancePreferences.commit(context, { option.on == reviewed }, { putBoolean(option.key, on) }) {
            changed = changed + (option to on)
        }
}

@Composable
internal fun DisplayOptionSwitch(option: DisplayOption) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val label = option.setting.label
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("display.${option.key}")
        .toggleable(option.on, enabled = !saving, role = Role.Switch) { on ->
            saving = true
            scope.launch { try { failed = !InterfaceDisplay.choose(context, option, on, !on) } finally { saving = false } }
        }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(label, Modifier.weight(1f))
        ChunksSwitch(option.key, option.on, null)
    }
    if (failed) SelectableMessage(tr("interface_display.could_not_save", "Could not save {label}.", label), color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall)
}

/** One settings card of [options], under their own heading. */
@Composable
internal fun DisplayOptionsCard(title: String, vararg options: DisplayOption) = SettingsCard {
    Column(Modifier.fillMaxWidth()) {
        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        options.forEach { DisplayOptionSwitch(it) }
    }
}
