package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.AdvancedSetting
import io.github.gamesbyian.chunks.rpc.AdvancedSettingsEditor
import io.github.gamesbyian.chunks.rpc.ClientAdvancedSettings
import io.github.gamesbyian.chunks.l10n.tr

private val touch = Modifier.heightIn(min = 48.dp)

/** One setting that is being reviewed, with a value from a saved snapshot when it was opened from one. */
private class AdvancedDraft(val setting: AdvancedSetting, val saved: Any? = null)

private fun line(setting: AdvancedSetting, reading: ClientAdvancedSettings) = "${setting.label} · ${setting.show(reading.values.getValue(setting.key))}"

/** The less common native settings of one client, one group at a time and changed one reviewed setting at a time. */
@Composable
internal fun ClientAdvancedPanel(label: String, kind: String, editor: AdvancedSettingsEditor, restartNote: String? = null,
                                 ownerCurrent: () -> Boolean) {
    var group by rememberSaveable(editor) { mutableStateOf<AdvancedSetting.Group?>(null) }
    val setting = remember(editor, label, kind, restartNote) {
        ReviewedClientSetting<ClientAdvancedSettings, AdvancedDraft, Any>(
            title = tr("client_advanced_panel.advanced_settings", "{kind} · Advanced settings", kind), noun = tr("client_advanced_panel.advanced_settings_2", "advanced settings"), read = editor::read,
            apply = { reviewed, draft, target -> editor.apply(reviewed, draft.setting, target) },
            status = { reading -> tr("client_advanced_panel.advanced_settings_confirmed_by_this_client",
                "{valuesCount} advanced settings confirmed by this client.",
                reading.values.size) },
            values = { reading, current ->
                val present = editor.settings.filter { it.key in reading.values }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AdvancedSetting.Group.entries.filter { option -> present.any { it.group == option } }.forEach { option ->
                        FilterChip(group == option, { group = option.takeIf { group != option } }, { Text(option.title) }, modifier = touch)
                    }
                }
                group?.let { shown ->
                    CopyableClientSettingValues(editor, listOf(shown.title), tr("client_advanced_panel.copy_these_settings",
                        "Copy these settings"),
                        present.filter { it.group == shown }.map { line(it, reading) }, current = current)
                }
            },
            actions = { reading, edit ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    editor.settings.filter { it.group == group && it.key in reading.values }.forEach { setting ->
                        OutlinedButton(onClick = { edit(AdvancedDraft(setting)) }, modifier = touch.fillMaxWidth()) { Text(line(setting, reading)) }
                    }
                    NativeSettingsGroup.section(kind, NativeSettingsGroup.Category.ADVANCED)?.let { section ->
                        val byKey = editor.settings.associateBy { it.key }
                        PortableNativeSettingsControls(section, editor,
                            reading.values.mapNotNull { (key, value) -> byKey[key]?.number(value)?.let { key to it } }.toMap(),
                            transferLabel = tr("client_advanced_panel.transfer_advanced_settings", "Transfer advanced settings"),
                            reviewable = { key, number -> key in reading.values && byKey[key]?.value(number).let { it != null && it != reading.values[key] } },
                            onReview = { saved -> byKey[saved.key]?.let { edit(AdvancedDraft(it, it.value(saved.value))) } },
                            current = ownerCurrent)
                    }
                }
            },
            editor = { reading, field, cancel, apply -> AdvancedSettingEdit(label, reading, field.setting, field.saved, restartNote, cancel, apply) })
    }
    ReviewedClientSection(editor, setting, ownerCurrent)
}

@Composable
private fun AdvancedSettingEdit(label: String, reading: ClientAdvancedSettings, field: AdvancedSetting, saved: Any?,
                                restartNote: String?, cancel: () -> Unit, apply: (Any) -> Unit) {
    val now = reading.values.getValue(field.key)
    var target by remember(reading, field) { mutableStateOf<Any?>(if (field.shape is AdvancedSetting.Switch) now != true else saved) }
    Text(field.label, style = MaterialTheme.typography.titleSmall)
    when (val shape = field.shape) {
        is AdvancedSetting.Switch -> Unit
        is AdvancedSetting.Choice -> shape.options.forEach { (value, name) ->
            FilterChip(target == value, { target = value }, { Text(name) }, enabled = value != now, modifier = touch)
        }
        is AdvancedSetting.Number -> {
            var text by remember(reading, field) { mutableStateOf((saved as? Long)?.takeIf { it != shape.none }?.toString().orEmpty()) }
            OutlinedTextField(text, { text = it.filter(Char::isDigit).take(9); target = text.toLongOrNull() }, singleLine = true,
                label = { Text(tr("client_advanced_panel.to",
                    "{rangeFirst} to {rangeLast}{detail}",
                    shape.range.first, shape.range.last, if (shape.unit.isEmpty()) "" else " ${shape.unit}")) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
            shape.none?.let { none -> FilterChip(target == none, { text = ""; target = none }, { Text(shape.noneName) }, enabled = none != now, modifier = touch) }
        }
    }
    val problem = target?.let { AdvancedSettingsEditor.representable(reading, field, it) }
    if (problem != null) Text("$problem.")
    Text(buildString {
        append(tr("client_advanced_panel.change_this_on_from", "Change this on {label} from {show}", label, field.show(now)))
        target?.takeIf { problem == null }?.let { append(" to ${field.show(it)}") }
        append(tr("client_advanced_panel.it_applies_to_the_whole_client", "? It applies to the whole client."))
        if (field.note.isNotEmpty()) append(" ").append(field.note)
    })
    restartNote?.let { Text(it) }
    Text(tr("client_advanced_panel.the_client_calls_it", "The client calls it {key}.", field.key), style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { target?.let(apply) }, enabled = target != null && problem == null, modifier = touch) { Text(tr("client_advanced_panel.apply_advanced_change",
            "Apply advanced change")) }
        OutlinedButton(onClick = cancel, modifier = touch) { Text(tr("common.cancel", "Cancel")) }
    }
}
