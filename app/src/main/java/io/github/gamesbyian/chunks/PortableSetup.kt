package io.github.gamesbyian.chunks

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.exports.SaveFile
import io.github.gamesbyian.chunks.exports.SaveFileNotice
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import java.net.URI
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Portable nonsecret setup (REMOTE-INTEGRATIONS-AND-PREFERENCES F10.13): which remote clients a
 * person uses, as client kind, local label and HTTPS address, never a username, password, token,
 * query string or Deluge daemon ID. Import only prefills the ordinary connection form; it never
 * saves a profile, signs in, connects or changes a client. Versioned and strictly validated.
 */
internal object PortableSetup {
    const val FORMAT = "chunks-setup"
    const val VERSION = 1
    const val MAX_PROFILES = 24
    const val MAX_TEXT = 32_000

    data class Entry(val client: RemoteBackendKind, val label: String, val address: String) {
        override fun toString() = "PortableSetup.Entry(private)"
    }

    data class ExportPlan(val entries: List<Entry>, val omitted: Int, val references: Map<Entry, String> = emptyMap()) {
        fun document(selected: Set<Entry>? = null): JSONObject {
            val profiles = JSONArray()
            for (entry in entries) {
                if (selected != null && entry !in selected) continue
                profiles.put(JSONObject().put("client", clientKey(entry.client))
                    .put("label", entry.label).put("address", entry.address))
            }
            return JSONObject().put("format", FORMAT).put("version", VERSION).put("profiles", profiles)
        }

        override fun toString() = "PortableSetup.ExportPlan(count=${entries.size}, omitted=$omitted)"
    }

    enum class TemplateConflict { NONE, IDENTICAL_TEMPLATE, SAME_ADDRESS, SAME_NAME }

    // An endpoint and friendly label are not authenticated profile identity.
    // Only exact nonsecret templates can be deduplicated before a fresh sign-in.
    fun conflict(entry: Entry, saved: List<Entry>): TemplateConflict = when {
        entry in saved -> TemplateConflict.IDENTICAL_TEMPLATE
        saved.any { it.client == entry.client && it.address == entry.address } -> TemplateConflict.SAME_ADDRESS
        saved.any { it.label.equals(entry.label, ignoreCase = true) } -> TemplateConflict.SAME_NAME
        else -> TemplateConflict.NONE
    }

    sealed interface Parsed {
        data class Ok(val entries: List<Entry>, val skipped: Int) : Parsed
        data class Refused(val reason: String) : Parsed
    }

    /** HTTPS origin and path only: user info, query and fragment never leave the device. */
    fun address(endpoint: String): String? = try {
        val uri = URI(endpoint.trim())
        val host = uri.host
        if (!uri.scheme.equals("https", ignoreCase = true) || host.isNullOrEmpty()) null
        else {
            val port = if (uri.port == -1) "" else ":" + uri.port
            val path = uri.rawPath.orEmpty()
            ("https://" + host.lowercase(Locale.ROOT) + port + path).takeIf { it.length <= 512 }
        }
    } catch (_: Exception) { null }

    fun clientKey(kind: RemoteBackendKind) = kind.name.lowercase(Locale.ROOT)

    private fun normalizedEntry(entry: Entry): Entry? {
        val label = entry.label.trim()
        if (!RememberedRemoteProfileRoster.validFriendlyName(label)) return null
        val safeAddress = address(entry.address) ?: return null
        return entry.copy(label = label, address = safeAddress)
    }

    fun exportPlan(entries: List<Entry>): ExportPlan {
        val included = entries.asSequence().mapNotNull(::normalizedEntry).distinct().take(MAX_PROFILES).toList()
        return ExportPlan(included, entries.size - included.size)
    }

    // Only a saved roster can distinguish identical templates. Never serialize the references.
    fun savedExportPlan(entries: List<Entry>, ids: List<String>): ExportPlan {
        if (ids.size != entries.size) return exportPlan(entries)
        val seen = mutableSetOf<Pair<RemoteBackendKind, String>>()
        val rows = entries.mapIndexedNotNull { index, raw ->
            val entry = normalizedEntry(raw) ?: return@mapIndexedNotNull null
            val id = ids[index]
            if (!seen.add(entry.client to id)) return@mapIndexedNotNull null
            entry to protocolAccountReference(id)
        }
        val counts = rows.groupingBy { it.first }.eachCount()
        val names = rows.map { it.first.label }.toMutableList()
        val references = mutableMapOf<Entry, String>()
        val included = rows.take(MAX_PROFILES).map { (entry, reference) ->
            if (counts[entry] == 1) return@map entry
            var number = 0
            var name: String
            do {
                val suffix = " (${++number})"
                name = entry.label.take(100 - suffix.length).dropLastWhile { it.isHighSurrogate() }
                    .trimEnd() + suffix
            } while (names.any { it.equals(name, true) })
            names.add(name)
            entry.copy(label = name).also { references[it] = reference ?: tr("common.unavailable", "Unavailable") }
        }
        return ExportPlan(included, entries.size - included.size, references)
    }

    private val clientsByKey = RemoteBackendKind.entries.associateBy(::clientKey)

    fun parse(text: String): Parsed {
        if (text.length > MAX_TEXT) return Parsed.Refused(tr("portable_setup.this_setup_is_too_large", "This setup is too large"))
        val document = try { io.github.gamesbyian.chunks.rpc.ExactRpcJson.objectBody(text.trim()) } catch (_: Exception) {
            return Parsed.Refused(tr("portable_setup.this_is_not_a_chunks_setup", "This is not a Chunks setup"))
        }
        if (document.optString("format") != FORMAT) return Parsed.Refused(tr("portable_setup.this_is_not_a_chunks_setup",
            "This is not a Chunks setup"))
        if (document.opt("version") != VERSION.toLong())
            return Parsed.Refused(tr("portable_setup.this_setup_was_made_by_a_different",
                "This setup was made by a different Chunks version"))
        val profiles = document.optJSONArray("profiles") ?: return Parsed.Refused(tr("portable_setup.this_setup_lists_no_clients",
            "This setup lists no clients"))
        if (profiles.length() > MAX_PROFILES) return Parsed.Refused(tr("portable_setup.this_setup_lists_too_many_clients",
            "This setup lists too many clients"))
        val entries = ArrayList<Entry>()
        var skipped = 0
        for (i in 0 until profiles.length()) {
            val row = profiles.optJSONObject(i)
            val client = row?.optString("client")?.let(clientsByKey::get)
            val label = (row?.opt("label") as? String).orEmpty().trim()
            val raw = row?.optString("address").orEmpty()
            // The address must already be in exported form: nothing hidden in user info or a query.
            val address = address(raw)?.takeIf { it == raw }
            if (row == null || client == null || address == null ||
                !RememberedRemoteProfileRoster.validFriendlyName(label)) { skipped++; continue }
            val entry = Entry(client, label, address)
            if (entry !in entries) entries += entry else skipped++
        }
        return Parsed.Ok(entries, skipped)
    }

    /** Explicit temporary document grant only. No filename/MIME trust, no
     *  persistable grant, no profile storage, no raw document retention.
     */
    suspend fun readDocument(resolver: ContentResolver, uri: Uri): Parsed {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT)
            return Parsed.Refused(tr("common.only_android_content_documents_are_accepted", "Only Android content documents are accepted"))
        return ProviderDocumentRead.read<Parsed>(resolver, uri,
            { Parsed.Refused(tr("portable_setup.the_selected_setup_file_could_not_be", "The selected setup file could not be opened")) },
            { Parsed.Refused(tr("common.earlier_document_reads_are_still_waiting_for",
                "Earlier document reads are still waiting for their providers.")) }) { input, read ->
            readStream(input) { !read.active }
        }
    }

    internal fun readStream(input: InputStream, cancelled: () -> Boolean = { false }): Parsed {
        return try {
            when (val text = readPortableUtf8(input, MAX_TEXT) {
                if (cancelled()) throw CancellationException(tr("portable_setup.setup_read_cancelled", "Setup read cancelled"))
            }) {
                is PortableTextInput.Text -> parse(text.value)
                PortableTextInput.TooLarge -> Parsed.Refused(tr("portable_setup.this_setup_is_too_large", "This setup is too large"))
                PortableTextInput.NoProgress -> Parsed.Refused(tr("portable_setup.the_selected_setup_file_did_not_provide",
                    "The selected setup file did not provide data"))
                PortableTextInput.InvalidUtf8 -> Parsed.Refused(tr("portable_setup.the_selected_setup_file_is_not_readable",
                    "The selected setup file is not readable UTF-8"))
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            Parsed.Refused(tr("portable_setup.the_selected_setup_file_is_not_readable", "The selected setup file is not readable UTF-8"))
        }
    }
}

/** Never retain raw paste, document grants or credentials. A lock or policy change drops the review; merely switching apps does not. */
internal class SetupImportReview {
    var templates by mutableStateOf<PortableSetup.Parsed.Ok?>(null)
}

@Composable
internal fun rememberSetupImportReview() =
    remember(TransferPrivacyPolicyStore.revision, TransferPrivacyRuntime.visibilityRevision) { SetupImportReview() }

@Composable
internal fun PortableSetupPanel(
    saved: List<PortableSetup.Entry>,
    additionalProtocols: Boolean,
    review: SetupImportReview? = null,
    canUse: Boolean = true,
    savedIds: List<String> = emptyList(),
    onComplete: (() -> Unit)? = null,
    onUse: (PortableSetup.Entry) -> Unit
) {
    val context = LocalContext.current
    var exporting by remember(saved, savedIds) { mutableStateOf(false) }
    var importing by rememberSaveable { mutableStateOf(false) }
    // Untrusted paste may contain secrets even though exported setup does not.
    // Do not persist its raw text through the Activity saved-state mechanism.
    var pasted by remember(review) { mutableStateOf("") }
    var parsed by remember(review) { mutableStateOf<PortableSetup.Parsed?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    // A file for other importers too, reviewed here instead of being turned away.
    var other by remember(review) { mutableStateOf<PortableSettingsFile.Contents?>(null) }
    fun show(first: PortableSetup.Parsed, file: ReturnedFile) = when (file) {
        is ReturnedFile.Settings -> { other = file.contents.takeIf { file.setup == null }; parsed = file.setup }
        is ReturnedFile.Problem -> parsed = first
        is ReturnedFile.Language -> notice = tr("portable_setup.a_language_pack", "This is a language pack. Import it in Options > Appearance & accessibility > Language.")
    }
    var reading by remember { mutableStateOf(false) }
    var sharingFile by remember { mutableStateOf(false) }
    val retained = review?.templates
    val latestIds by rememberUpdatedState(savedIds)
    val latestSaved by rememberUpdatedState(saved)
    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (reading && importing) {
            if (uri == null) {
                reading = false
            } else scope.launch {
                try {
                    val first = PortableSetup.readDocument(context.contentResolver, uri)
                    if (first is PortableSetup.Parsed.Ok) parsed = first else show(first, ReturnedFile.read(context, uri))
                } finally {
                    reading = false
                }
            }
        }
    }
    val exportPlan = remember(saved, savedIds) { PortableSetup.savedExportPlan(saved, savedIds) }
    Column(Modifier.fillMaxWidth().testTag(TAG), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("portable_setup.move_your_setup_to_another_device", "Move your setup to another device"), style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.semantics { heading() })
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                exporting = !exporting; importing = false; notice = null; pasted = ""; parsed = null; other = null
            }, enabled = !reading && !sharingFile && exportPlan.entries.isNotEmpty(),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("$TAG.export")) { GlyphLabel(R.drawable.chunks_glyph_save, tr("portable_setup.export_setup",
                    "Export setup")) }
            OutlinedButton(onClick = {
                importing = !importing; exporting = false; notice = null; pasted = ""; parsed = null; other = null
            }, enabled = !reading && !sharingFile, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("$TAG.import")) { GlyphLabel(R.drawable.chunks_glyph_restore, tr("portable_setup.import_setup",
                "Import setup")) }
        }
        ConfigureWithAgent(tr("common.connections", "Connections"), "Set up one or more remote torrent clients in Chunks.")
        if (retained != null && review != null) {
            val remaining = retained.entries.count { it !in saved }
            ResponsiveActionGroup(maxColumns = 2) { place ->
                if (parsed != retained) OutlinedButton(onClick = {
                    exporting = false
                    importing = true
                    pasted = ""
                    parsed = retained
                    notice = null
                }, enabled = !reading && !sharingFile, modifier = place.testTag("$TAG.resume")) {
                    Text(tr("portable_setup.continue_setup_of_templates_differ_from_saved",
                        "Continue setup · {remaining} of {entriesCount} templates differ from saved profiles",
                        remaining, retained.entries.size))
                }
                OutlinedButton(onClick = {
                    if (parsed == retained) parsed = null
                    review.templates = null
                }, modifier = place.testTag("$TAG.discard")) { Text(tr("portable_setup.discard_retained_setup", "Discard retained setup")) }
            }
        }
        if (exporting) {
            var selected by remember(exportPlan) { mutableStateOf(exportPlan.entries.toSet()) }
            val reviewed = exportPlan.entries.filter { it in selected }
            val selection = remember(reviewed) { reviewed.toSet() }
            val text = remember(exportPlan, selection) { exportPlan.document(selection).toString(2) }
            val clipboard = rememberInformationClipboard(reviewed, sensitive = true) {
                exporting && selected == selection
            }
            Text(tr("portable_setup.included_each_clients_type_name_and_https",
                "Included: each client's type, name and HTTPS address. Not included: usernames, passwords, tokens or anything after " +
                "\"?\" in an address. Each client needs a fresh sign-in after import."),
                style = MaterialTheme.typography.bodySmall)
            Text(tr("portable_setup.of_clients_selected",
                "{reviewedCount} of {entriesCount} clients selected",
                reviewed.size, exportPlan.entries.size),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            if (exportPlan.entries.size > 1) {
                val all = selected.size == exportPlan.entries.size
                OutlinedButton(onClick = {
                    selected = if (all) emptySet() else exportPlan.entries.toSet()
                }, enabled = !sharingFile, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (all) tr("common.clear_selection", "Clear selection") else tr("portable_setup.select_all_clients", "Select all clients"))
                }
            }
            if (exportPlan.references.isNotEmpty()) Text(
                tr("portable_setup.identical_profiles_have_numbered_names_in_this",
                    "Identical profiles have numbered names in this export only. Account references stay on this device."),
                style = MaterialTheme.typography.bodySmall)
            exportPlan.entries.forEachIndexed { index, entry ->
                exportPlan.references[entry]?.let { Text(tr("common.account_4", "Account · {value}", it), style = MaterialTheme.typography.bodySmall) }
                val label = "${entry.label} · ${RemoteProtocolLabels.kind(entry.client)} · ${entry.address}"
                Row(Modifier.fillMaxWidth()) {
                    if (exportPlan.entries.size > 1) Checkbox("PortableSetup.1", checked = entry in selected, enabled = !sharingFile, onCheckedChange = { include ->
                        selected = if (include) selected + entry else selected - entry
                    }, modifier = Modifier.testTag("$TAG.include.$index").semantics { contentDescription = tr("portable_setup.include",
                        "Include {label}",
                        label) })
                    SelectableInformation(clipboard) { Text("• $label", style = MaterialTheme.typography.bodySmall) }
                }
            }
            if (exportPlan.omitted > 0) Text(
                tr("portable_setup.entries_are_not_included_invalid_repeated_or",
                    "{omitted} entries are not included (invalid, repeated or beyond the export limit).",
                    exportPlan.omitted),
                style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    if (sharingFile || !exporting || selected.isEmpty() || selected != selection) return@OutlinedButton
                    try {
                        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, text), tr("portable_setup.share_chunks_setup", "Share Chunks setup")))
                    } catch (_: RuntimeException) { notice = tr("portable_setup.no_app_is_available_to_share_the",
                        "No app is available to share the setup.") }
                }, enabled = !sharingFile && reviewed.isNotEmpty(), modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("$TAG.share")) { Text(tr("common.share_2",
                    "Share…")) }
                OutlinedButton(onClick = { clipboard.copy(text) }, enabled = !sharingFile && reviewed.isNotEmpty(),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("$TAG.copy")) { Text(tr("common.copy", "Copy")) }
            }
            OutlinedButton(onClick = {
                if (exporting && selected.isNotEmpty() && selected == selection)
                    SaveFile.start(context, "chunks-setup.json", "application/json", text.toByteArray(Charsets.UTF_8))
            }, enabled = !sharingFile && reviewed.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.save_file")) { Text(tr("portable_setup.save_file",
                    "Save file…")) }
            SaveFileNotice("chunks-setup.json")
            OutlinedButton(onClick = {
                if (sharingFile || !exporting || selected.isEmpty() || selected != selection) return@OutlinedButton
                // Same exact sanitized, reviewed document as Copy and Share text. The existing
                // private export owner creates and verifies the bytes before handing a read-only
                // grant to the chosen app.
                val sourceRoster = saved.toList()
                val policy = TransferPrivacyPolicyStore.revision
                val lifecycle = TransferPrivacyRuntime.lifecycleRevision
                val credential = RemoteCredentialLock.capture()
                fun current() = exporting && selected == selection && latestSaved == sourceRoster && latestIds == savedIds &&
                    policy == TransferPrivacyPolicyStore.revision && lifecycle == TransferPrivacyRuntime.lifecycleRevision &&
                    RemoteCredentialLock.current(credential)
                sharingFile = true
                notice = null
                scope.launch {
                    try {
                        OwnedDiagnosticShare.shareReviewed(context, "chunks-setup.json", text.toByteArray(Charsets.UTF_8),
                            "application/json", tr("portable_setup.chunks_setup", "Chunks setup"), ::current)
                        notice = tr("portable_setup.opened_sharing_for_the_selected_setup_file",
                            "Opened sharing for the selected setup file. Saving depends on the receiving app.")
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        notice = tr("portable_setup.could_not_share_this_setup_file_review",
                            "Could not share this setup file. Review the selection and try again.")
                    } finally {
                        sharingFile = false
                    }
                }
            }, enabled = !sharingFile && reviewed.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.share_file")) {
                Text(if (sharingFile) tr("portable_setup.preparing_setup_file", "Preparing setup file…") else tr("portable_setup.share_setup_file", "Share setup file…"))
            }
        }
        if (importing) {
            OutlinedButton(onClick = {
                reading = true
                pasted = ""
                parsed = null
                other = null
                notice = null
                try {
                    picker.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                } catch (_: android.content.ActivityNotFoundException) {
                    reading = false
                    notice = tr("portable_setup.no_app_is_available_to_choose_a", "No app is available to choose a setup file.")
                }
            }, enabled = !reading,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.document")) {
                Text(tr("portable_setup.import_file", "Import file…"))
            }
            if (reading) Text(tr("portable_setup.reading_setup_file", "Reading setup file…"), style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            OutlinedTextField(value = pasted, onValueChange = { pasted = it.take(PortableSettingsFile.MAX_CHARS + 1); parsed = null },
                enabled = !reading, label = { Text(tr("portable_setup.paste_a_chunks_setup", "Paste a Chunks setup")) }, minLines = 3,
                modifier = Modifier.fillMaxWidth().testTag("$TAG.text"))
            OutlinedButton(onClick = {
                val first = PortableSetup.parse(pasted)
                other = null
                if (first is PortableSetup.Parsed.Ok) parsed = first else show(first, ReturnedFile.open(pasted, context.packageName))
                pasted = ""
            },
                enabled = !reading && pasted.isNotBlank(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.review")) { Text(tr("portable_setup.review_setup",
                    "Review setup")) }
            other?.let { ReturnedFileReview(it, onComplete) { other = null } }
            when (val result = parsed) {
                null -> Unit
                is PortableSetup.Parsed.Refused -> Text(tr("common.nothing_was_changed", "{reason}. Nothing was changed.", result.reason),
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                is PortableSetup.Parsed.Ok -> {
                    Text(tr("portable_setup.choose_a_client_to_set_up_chunks",
                        "Choose a client to set up. Chunks fills in its type, name and address; you sign in yourself. Nothing is " +
                        "saved or connected until you do.{detail}",
                        if (result.skipped > 0) tr("portable_setup.unreadable_or_repeated_entries_were_skipped",
                            " {skipped} unreadable or repeated entries were skipped.",
                            result.skipped) else ""),
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    var keep by remember(result) { mutableStateOf(false) }
                    if (review != null && result.entries.size > 1 && result != retained) {
                        Row(Modifier.fillMaxWidth()) {
                            Checkbox("PortableSetup.2", checked = keep, onCheckedChange = { keep = it },
                                modifier = Modifier.testTag("$TAG.keep").semantics {
                                    contentDescription = tr("portable_setup.keep_setup_for_the_next_client",
                                        "Keep setup for the next client")
                                })
                            Text(tr("portable_setup.keep_this_list_in_memory_after_choosing",
                                "Keep this list in memory after choosing a client. Return to More offline tools to continue. Closing " +
                                "or leaving the app clears it."))
                        }
                    }
                    if (onComplete != null && result.entries.size > 1) CompleteSetupAction(result.entries, open = onComplete)
                    result.entries.forEach { entry ->
                        SetupTemplateChoice(entry, result, saved, canUse,
                            additionalProtocols || entry.client == RemoteBackendKind.RTORRENT) { chosen ->
                            if (keep || retained == result) {
                                review?.templates = result.copy(entries = result.entries.map { if (it == entry) chosen else it })
                            }
                            onUse(chosen)
                        }
                    }
                }
            }
        }
        notice?.let { Text(it, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

/** A different account can share an address and imported display name. Only
 * the unsaved draft is relabelled. Identity is established by explicit login. */
@Composable
private fun SetupTemplateChoice(entry: PortableSetup.Entry, result: PortableSetup.Parsed.Ok,
    saved: List<PortableSetup.Entry>, canUse: Boolean, available: Boolean, onUse: (PortableSetup.Entry) -> Unit) {
    val conflict = PortableSetup.conflict(entry, saved)
    val duplicateName = saved.any { it.label.equals(entry.label, true) } ||
        result.entries.any { it != entry && it.label.equals(entry.label, true) }
    var alternative by remember(result, entry) { mutableStateOf<String?>(null) }
    val draft = alternative
    val label = draft?.trim() ?: entry.label
    val valid = if (draft == null) conflict != PortableSetup.TemplateConflict.IDENTICAL_TEMPLATE
        else RememberedRemoteProtocolProfiles.validLabel(label) &&
            saved.none { it.label.equals(label, true) } && result.entries.none { it.label.equals(label, true) }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Text("${entry.label} · ${RemoteProtocolLabels.kind(entry.client)} · ${entry.address}",
        style = MaterialTheme.typography.bodySmall)
    val explanation = when {
        !available -> tr("portable_setup.this_client_is_unavailable_in_this_version", "This client is unavailable in this version.")
        conflict == PortableSetup.TemplateConflict.IDENTICAL_TEMPLATE ->
            tr("portable_setup.this_template_is_already_saved_to_sign",
                "This template is already saved. To sign in to another account here, choose a different name.")
        conflict == PortableSetup.TemplateConflict.SAME_ADDRESS ->
            tr("portable_setup.this_address_is_already_saved_for_another",
                "This address is already saved for another template. Sign in to confirm the account.")
        duplicateName -> tr("portable_setup.another_connection_uses_this_name_you_can",
            "Another connection uses this name. You can choose a different name before signing in.")
        else -> null
    }
    explanation?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (available && (duplicateName || draft != null)) {
        OutlinedButton(onClick = { alternative = if (draft == null) "" else null },
            enabled = canUse, modifier = target) {
            Text(if (draft == null) tr("portable_setup.choose_another_name_for", "Choose another name for {entryLabel}", entry.label) else tr("common.use_original_name", "Use original name"))
        }
        if (draft != null) {
            OutlinedTextField(value = draft, onValueChange = { if (it.length <= 100) alternative = it },
                label = { Text(tr("portable_setup.new_connection_name", "New connection name")) }, singleLine = true, isError = draft.isNotEmpty() && !valid,
                modifier = Modifier.fillMaxWidth().testTag("$TAG.new_name"))
            Text(tr("portable_setup.use_a_unique_name_of_up_to",
                "Use a unique name of up to 100 characters. This only changes the setup template."),
                style = MaterialTheme.typography.bodySmall)
        }
    }
    OutlinedButton(onClick = { if (canUse && available && valid) onUse(entry.copy(label = label)) },
        enabled = canUse && available && valid, modifier = target.testTag("$TAG.use")) {
        Text(if (draft == null) tr("portable_setup.set_up", "Set up {entryLabel}…", entry.label) else tr("portable_setup.set_up_with_new_name", "Set up with new name…"))
    }
}

private const val TAG = "chunks.connections.portable_setup"
