package io.github.gamesbyian.chunks
import android.content.Context

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.exports.SaveFile
import io.github.gamesbyian.chunks.exports.SaveFileNotice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

internal const val DEVICE_PREFERENCES_TAG = "chunks.options.device_preferences"

/** Two readings side by side: what this device saved, and what a file or the defaults say. */
internal data class PreferenceComparison(val current: Map<String, String>, val other: Map<String, String>,
    val source: String, val notes: List<String> = emptyList()) {
    val differences = DevicePreferences.all.filter { it.id in current && it.id in other && current[it.id] != other[it.id] }
    val same = other.keys.count { current[it] == other[it] }

    data class Applied(val comparison: PreferenceComparison, val receipts: List<String>)

    suspend fun applySelected(context: Context, chosen: Set<String>): Applied {
        val outcomes = DevicePreferences.apply(context, current, other.filterKeys { it in chosen })
        val next = copy(current = DevicePreferences.read(context, other.keys))
        val receipts = DevicePreferences.all.mapNotNull { field ->
            outcomes[field.id]?.let { "${field.label} · ${it.text}" }
        }
        return Applied(next, receipts)
    }
}

internal fun preferenceComparison(parsed: PortableDevicePreferences.Parsed.Ok, current: Map<String, String>): PreferenceComparison {
    val missing = parsed.values.keys.count { it !in current }
    return PreferenceComparison(current, parsed.values, "file", listOfNotNull(
        parsed.unknown.takeIf { it > 0 }?.let { tr("device_preferences_panel.not_used_this_version_of_chunks_does",
            "{value} not used: this version of Chunks does not have them.",
            it) },
        parsed.unusable.takeIf { it.isNotEmpty() }?.let { tr("device_preferences_panel.not_usable_values",
            "Not usable values: {value}.",
            it.joinToString()) },
        missing.takeIf { it > 0 }?.let { tr("device_preferences_panel.could_not_be_compared_this_devices_value",
            "{value} could not be compared: this device's value could not be read.",
            it) }))
}

/** Hidden Options editors stay composed. After a change made here they start again from what is saved. */
@Composable
internal fun ReloadedAfterPreferenceChange(content: @Composable () -> Unit) {
    val revision by DevicePreferences.revision.collectAsState()
    key(revision) { content() }
}

@Composable
internal fun DevicePreferencesPanel(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var pasted by remember { mutableStateOf("") }
    var exported by remember { mutableStateOf<String?>(null) }
    var comparison by remember { mutableStateOf<PreferenceComparison?>(null) }
    var results by remember { mutableStateOf<List<String>>(emptyList()) }
    var notice by remember { mutableStateOf("") }

    fun work(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        notice = ""
        results = emptyList()
        scope.launch { try { block() } finally { busy = false } }
    }
    suspend fun compare(parsed: PortableDevicePreferences.Parsed?) {
        comparison = null
        when (parsed) {
            null -> notice = tr("device_preferences_panel.this_file_could_not_be_read_as",
                "This file could not be read as device preferences.")
            is PortableDevicePreferences.Parsed.Refused -> notice = parsed.reason
            is PortableDevicePreferences.Parsed.Ok -> {
                pasted = ""
                importing = false
                comparison = preferenceComparison(parsed, DevicePreferences.read(context, parsed.values.keys))
            }
        }
    }
    val picker = rememberLauncherForActivityResult(remember { androidx.activity.result.contract.ActivityResultContracts.OpenDocument() }) { uri ->
        if (uri != null) work {
            compare(SettingsReportInput.readDocument(context.contentResolver, uri, PortableDevicePreferences::parse))
        }
    }

    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Column(modifier.fillMaxWidth().testTag(DEVICE_PREFERENCES_TAG), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("common.device_preferences", "Device preferences"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Text(tr("device_preferences_panel.move_settings_of_this_device_to_another",
            "Move {allCount} settings of this device to another one, or see which differ from their defaults. Not included: sign-ins, " +
            "client addresses, proxies, folders, bootstrap addresses, transfers and rules.",
            DevicePreferences.all.size),
            style = MaterialTheme.typography.bodySmall)
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton({ work { comparison = null; exported = DevicePreferences.read(context).takeIf { it.isNotEmpty() }
                ?.let(PortableDevicePreferences::export).also { if (it == null) notice = tr("device_preferences_panel.the_saved_preferences_could_not_be_read",
                    "The saved preferences could not be read.") } } },
                place, enabled = !busy) { Text(tr("device_preferences_panel.export_device_preferences", "Export device preferences")) }
            OutlinedButton({ importing = !importing; pasted = ""; exported = null; comparison = null; notice = "" }, place, enabled = !busy) {
                Text(if (importing) tr("device_preferences_panel.cancel_import", "Cancel import") else tr("device_preferences_panel.import_device_preferences",
                    "Import device preferences"))
            }
            OutlinedButton({ work {
                exported = null
                importing = false
                val current = DevicePreferences.read(context)
                val unread = DevicePreferences.all.count { it.id !in current }
                comparison = PreferenceComparison(current, DevicePreferences.all.associate { it.id to it.default }, "default",
                    if (unread == 0) emptyList() else listOf(tr("device_preferences_panel.could_not_be_compared_this_devices_value_2",
                        "{unread} could not be compared: this device's value could not be read.",
                        unread)))
            } }, place, enabled = !busy) { Text(tr("common.compare_with_defaults", "Compare with defaults")) }
        }

        exported?.let { text -> PreferenceExport(text, busy) { block -> work { notice = block() } } }
        if (importing) {
            OutlinedButton({
                try { picker.launch(arrayOf("text/plain", "application/octet-stream")) }
                catch (_: android.content.ActivityNotFoundException) { notice = tr("common.no_document_picker_available",
                    "No document picker available.") }
            }, target, enabled = !busy) { Text(tr("device_preferences_panel.open_preferences_file", "Open preferences file")) }
            OutlinedTextField(pasted, { pasted = it.take(PortableDevicePreferences.MAX_CHARS + 1) }, Modifier.fillMaxWidth(),
                enabled = !busy, label = { Text(tr("device_preferences_panel.or_paste_device_preferences", "Or paste device preferences")) }, maxLines = 6)
            Button({
                val text = pasted
                work { compare(withContext(Dispatchers.Default) { PortableDevicePreferences.parse(text) }) }
            }, target, enabled = !busy && pasted.isNotBlank()) { Text(tr("device_preferences_panel.compare_preferences",
                "Compare preferences")) }
        }
        comparison?.let { shown ->
            PreferenceDifferences(shown, busy) { chosen ->
                if (comparison !== shown) return@PreferenceDifferences
                work {
                    val applied = shown.applySelected(context, chosen)
                    comparison = applied.comparison
                    results = applied.receipts
                }
            }
        }
        if (results.isNotEmpty()) Column(Modifier.testTag("$DEVICE_PREFERENCES_TAG.results").semantics { liveRegion = LiveRegionMode.Polite }) {
            results.forEach { Text(it) }
        }
        if (notice.isNotEmpty()) Text(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

@Composable
private fun PreferenceExport(text: String, busy: Boolean, run: (suspend () -> String) -> Unit) {
    val context = LocalContext.current
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    val clipboard = rememberInformationClipboard(text, sensitive = false) { true }
    SelectableInformation(clipboard) {
        Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("$DEVICE_PREFERENCES_TAG.text"))
    }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton({ clipboard.copy(text) }, place) { Text(tr("device_preferences_panel.copy_preferences", "Copy preferences")) }
        OutlinedButton({ SaveFile.start(context, "chunks-device-preferences.txt", "text/plain", text.toByteArray(Charsets.US_ASCII)) },
            place, enabled = !busy) { GlyphLabel(R.drawable.chunks_glyph_save, tr("common.save_file", "Save file")) }
    }
    SaveFileNotice("chunks-device-preferences.txt")
    OutlinedButton({
        run {
            try {
                OwnedDiagnosticShare.shareReviewed(context, "chunks-device-preferences.txt", text.toByteArray(Charsets.US_ASCII),
                    "text/plain", tr("device_preferences_panel.device_preferences", "device preferences")) { true }
                tr("common.opened_sharing_saving_depends_on_the_receiving", "Opened sharing. Saving depends on the receiving app.")
            } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { tr("device_preferences_panel.could_not_share_the_preferences",
                "Could not share the preferences.") }
        }
    }, target, enabled = !busy) { Text(tr("device_preferences_panel.share_preferences_file", "Share preferences file")) }
}

/** Nothing is chosen for the person, and a changed selection or reading needs a new confirmation. */
@Composable
internal fun PreferenceDifferences(shown: PreferenceComparison, busy: Boolean, onApply: (Set<String>) -> Unit) {
    var chosen by remember(shown) { mutableStateOf(emptySet<String>()) }
    var confirming by remember(shown) { mutableStateOf(false) }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    val other = if (shown.source == "file") tr("device_preferences_panel.in_the_file", "In the file") else tr("device_preferences_panel.default", "Default")
    Text(when (val count = shown.differences.size) {
        0 -> tr("device_preferences_panel.no_differences_settings_are_the_same",
            "No differences. {same} settings are the same.",
            shown.same)
        1 -> tr("device_preferences_panel.1_setting_differs_are_the_same", "1 setting differs, {same} are the same.", shown.same)
        else -> tr("device_preferences_panel.settings_differ_are_the_same",
            "{count} settings differ, {same} are the same.",
            count, shown.same)
    }, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    shown.notes.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
    shown.differences.forEach { field ->
        val picked = field.id in chosen
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$DEVICE_PREFERENCES_TAG.${field.id}")
            .toggleable(picked, enabled = !busy && !confirming, role = Role.Checkbox) {
                chosen = if (it) chosen + field.id else chosen - field.id
            }, verticalAlignment = Alignment.CenterVertically) {
            Checkbox("DevicePreferencesPanel.1", picked, null)
            Column(Modifier.weight(1f)) {
                Text(field.label)
                Text(tr("device_preferences_panel.now", "Now: {fieldDescribe}", field.describe(shown.current.getValue(field.id))), style = MaterialTheme.typography.bodySmall)
                Text("$other: ${field.describe(shown.other.getValue(field.id))}", style = MaterialTheme.typography.bodySmall)
                Text("${field.setting.canonicalHome.title} · ${field.owner.effect}", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (chosen.isEmpty()) return
    if (!confirming) OutlinedButton({ confirming = true }, target, enabled = !busy) { Text(tr("device_preferences_panel.review_selected",
        "Review {chosenCount} selected",
        chosen.size)) }
    else {
        Text(tr("device_preferences_panel.change_of_this_devices_settings_to_the",
            "Change {chosenCount} of this device's settings to the values shown? Some can let more peers or trackers see your " +
            "address, or allow online artwork lookups. No transfer is started or stopped.",
            chosen.size), Modifier.semantics { heading() })
        ResponsiveActionGroup(maxColumns = 2) { place ->
            Button({ onApply(chosen) }, place, enabled = !busy) { Text(tr("device_preferences_panel.change_selected_settings",
                "Change selected settings")) }
            TextButton({ confirming = false }, place, enabled = !busy) { Text(tr("common.cancel", "Cancel")) }
        }
    }
}
