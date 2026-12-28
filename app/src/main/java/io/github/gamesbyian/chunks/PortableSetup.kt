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
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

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
    private const val MAX_DOCUMENT_BYTES = MAX_TEXT * 4

    data class Entry(val client: RemoteBackendKind, val label: String, val address: String) {
        override fun toString() = "PortableSetup.Entry(private)"
    }

    data class ExportPlan(val entries: List<Entry>, val omitted: Int, val references: Map<Entry, String> = emptyMap()) {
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

    fun exportPlan(entries: List<Entry>): ExportPlan {
        val included = entries.mapNotNull { entry ->
            val label = entry.label.trim()
            val safeAddress = address(entry.address)
            if (safeAddress == null || !RememberedRemoteProfileRoster.validFriendlyName(label)) null
            else Entry(entry.client, label, safeAddress)
        }.distinct().take(MAX_PROFILES)
        return ExportPlan(included, entries.size - included.size)
    }

    // Only a saved roster can distinguish identical templates. Never serialize the references.
    fun savedExportPlan(entries: List<Entry>, ids: List<String>): ExportPlan {
        if (ids.size != entries.size) return exportPlan(entries)
        val seen = mutableSetOf<Pair<RemoteBackendKind, String>>()
        val rows = entries.mapIndexedNotNull { index, raw ->
            val entry = exportPlan(listOf(raw)).entries.singleOrNull() ?: return@mapIndexedNotNull null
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
            entry.copy(label = name).also { references[it] = reference ?: "Unavailable" }
        }
        return ExportPlan(included, entries.size - included.size, references)
    }

    fun export(entries: List<Entry>): String {
        val profiles = JSONArray()
        exportPlan(entries).entries.forEach {
            profiles.put(JSONObject().put("client", clientKey(it.client)).put("label", it.label).put("address", it.address))
        }
        return JSONObject().put("format", FORMAT).put("version", VERSION).put("profiles", profiles).toString(2)
    }

    fun parse(text: String): Parsed {
        if (text.length > MAX_TEXT) return Parsed.Refused("This setup is too large")
        val document = try { io.github.gamesbyian.chunks.rpc.ExactRpcJson.objectBody(text.trim()) } catch (_: Exception) {
            return Parsed.Refused("This is not a Chunks setup")
        }
        if (document.optString("format") != FORMAT) return Parsed.Refused("This is not a Chunks setup")
        if (document.opt("version") != VERSION.toLong())
            return Parsed.Refused("This setup was made by a different Chunks version")
        val profiles = document.optJSONArray("profiles") ?: return Parsed.Refused("This setup lists no clients")
        if (profiles.length() > MAX_PROFILES) return Parsed.Refused("This setup lists too many clients")
        val entries = ArrayList<Entry>()
        var skipped = 0
        for (i in 0 until profiles.length()) {
            val row = profiles.optJSONObject(i)
            val client = RemoteBackendKind.values().firstOrNull { clientKey(it) == row?.optString("client") }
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
    fun readDocument(resolver: ContentResolver, uri: Uri, cancelled: () -> Boolean): Parsed {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT)
            return Parsed.Refused("Only Android content documents are accepted")
        return try {
            val input = resolver.openInputStream(uri)
                ?: return Parsed.Refused("The selected setup file could not be opened")
            readStream(input, cancelled)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            Parsed.Refused("The selected setup file could not be read")
        }
    }

    internal fun readStream(input: InputStream, cancelled: () -> Boolean = { false }): Parsed {
        return try {
            input.use { stream ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                var emptyReads = 0
                while (true) {
                    if (cancelled()) throw CancellationException("Setup read cancelled")
                    val count = stream.read(buffer)
                    if (count == -1) break
                    if (count == 0) {
                        if (++emptyReads > 16) return Parsed.Refused("The selected setup file did not provide data")
                        continue
                    }
                    emptyReads = 0
                    if (count !in 1..buffer.size || count > MAX_DOCUMENT_BYTES - output.size())
                        return Parsed.Refused("This setup is too large")
                    output.write(buffer, 0, count)
                }
                if (cancelled()) throw CancellationException("Setup read cancelled")
                val text = Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(output.toByteArray())).toString()
                parse(text)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            Parsed.Refused("The selected setup file is not readable UTF-8")
        }
    }

    fun clientName(kind: RemoteBackendKind) = when (kind) {
        RemoteBackendKind.RTORRENT -> "rTorrent"
        RemoteBackendKind.TRANSMISSION -> "Transmission"
        RemoteBackendKind.QBITTORRENT -> "qBittorrent"
        RemoteBackendKind.BIGLYBT -> "BiglyBT"
        RemoteBackendKind.ARIA2 -> "aria2"
        RemoteBackendKind.DELUGE -> "Deluge"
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
                    parsed = withContext(Dispatchers.IO) {
                        val request = currentCoroutineContext()
                        PortableSetup.readDocument(context.contentResolver, uri) { !request.isActive }
                    }
                } finally {
                    reading = false
                }
            }
        }
    }
    val exportPlan = remember(saved, savedIds) { PortableSetup.savedExportPlan(saved, savedIds) }
    Column(Modifier.fillMaxWidth().testTag(TAG), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Move your setup to another device", style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.semantics { heading() })
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                exporting = !exporting; importing = false; notice = null; pasted = ""; parsed = null
            }, enabled = !reading && !sharingFile && exportPlan.entries.isNotEmpty(),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("$TAG.export")) { GlyphLabel(R.drawable.chunks_glyph_save, "Export setup") }
            OutlinedButton(onClick = {
                importing = !importing; exporting = false; notice = null; pasted = ""; parsed = null
            }, enabled = !reading && !sharingFile, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("$TAG.import")) { GlyphLabel(R.drawable.chunks_glyph_restore, "Import setup") }
        }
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
                    Text("Continue setup · $remaining of ${retained.entries.size} templates differ from saved profiles")
                }
                OutlinedButton(onClick = {
                    if (parsed == retained) parsed = null
                    review.templates = null
                }, modifier = place.testTag("$TAG.discard")) { Text("Discard retained setup") }
            }
        }
        if (exporting) {
            var selected by remember(exportPlan) { mutableStateOf(exportPlan.entries.toSet()) }
            val reviewed = exportPlan.entries.filter { it in selected }
            val text = remember(reviewed) { PortableSetup.export(reviewed) }
            val clipboard = rememberInformationClipboard(reviewed, sensitive = true) {
                exporting && selected == reviewed.toSet()
            }
            Text("Included: each client's type, name and HTTPS address. Not included: usernames, passwords, " +
                "tokens or anything after \"?\" in an address. Each client needs a fresh sign-in after import.",
                style = MaterialTheme.typography.bodySmall)
            Text("${reviewed.size} of ${exportPlan.entries.size} clients selected",
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            if (exportPlan.entries.size > 1) {
                val all = selected.size == exportPlan.entries.size
                OutlinedButton(onClick = {
                    selected = if (all) emptySet() else exportPlan.entries.toSet()
                }, enabled = !sharingFile, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (all) "Clear selection" else "Select all clients")
                }
            }
            if (exportPlan.references.isNotEmpty()) Text(
                "Identical profiles have numbered names in this export only. Account references stay on this device.",
                style = MaterialTheme.typography.bodySmall)
            exportPlan.entries.forEachIndexed { index, entry ->
                exportPlan.references[entry]?.let { Text("Account · $it", style = MaterialTheme.typography.bodySmall) }
                val label = "${entry.label} · ${PortableSetup.clientName(entry.client)} · ${entry.address}"
                Row(Modifier.fillMaxWidth()) {
                    if (exportPlan.entries.size > 1) Checkbox("PortableSetup.1", checked = entry in selected, enabled = !sharingFile, onCheckedChange = { include ->
                        selected = if (include) selected + entry else selected - entry
                    }, modifier = Modifier.testTag("$TAG.include.$index").semantics { contentDescription = "Include $label" })
                    SelectableInformation(clipboard) { Text("• $label", style = MaterialTheme.typography.bodySmall) }
                }
            }
            if (exportPlan.omitted > 0) Text(
                "${exportPlan.omitted} entries are not included (invalid, repeated or beyond the export limit).",
                style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    if (sharingFile || !exporting || selected.isEmpty() || selected != reviewed.toSet()) return@OutlinedButton
                    try {
                        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, text), "Share Chunks setup"))
                    } catch (_: RuntimeException) { notice = "No app is available to share the setup." }
                }, enabled = !sharingFile && reviewed.isNotEmpty(), modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("$TAG.share")) { Text("Share…") }
                OutlinedButton(onClick = { clipboard.copy(text) }, enabled = !sharingFile && reviewed.isNotEmpty(),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("$TAG.copy")) { Text("Copy") }
            }
            OutlinedButton(onClick = {
                if (exporting && selected.isNotEmpty() && selected == reviewed.toSet())
                    SaveFile.start(context, "chunks-setup.json", "application/json", text.toByteArray(Charsets.UTF_8))
            }, enabled = !sharingFile && reviewed.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.save_file")) { Text("Save file…") }
            SaveFileNotice("chunks-setup.json")
            OutlinedButton(onClick = {
                if (sharingFile || !exporting || selected.isEmpty() || selected != reviewed.toSet()) return@OutlinedButton
                // Same exact sanitized, reviewed document as Copy and Share text. The existing
                // private export owner creates and verifies the bytes before handing a read-only
                // grant to the chosen app.
                val sourceRoster = saved.toList()
                val selection = reviewed.toSet()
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
                            "application/json", "Chunks setup", ::current)
                        notice = "Opened sharing for the selected setup file. Saving depends on the receiving app."
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        notice = "Could not share this setup file. Review the selection and try again."
                    } finally {
                        sharingFile = false
                    }
                }
            }, enabled = !sharingFile && reviewed.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.share_file")) {
                Text(if (sharingFile) "Preparing setup file…" else "Share setup file…")
            }
        }
        if (importing) {
            OutlinedButton(onClick = {
                reading = true
                pasted = ""
                parsed = null
                notice = null
                try {
                    picker.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                } catch (_: android.content.ActivityNotFoundException) {
                    reading = false
                    notice = "No app is available to choose a setup file."
                }
            }, enabled = !reading,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.document")) {
                Text("Import file…")
            }
            if (reading) Text("Reading setup file…", style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            OutlinedTextField(value = pasted, onValueChange = { pasted = it.take(PortableSetup.MAX_TEXT + 1); parsed = null },
                enabled = !reading, label = { Text("Paste a Chunks setup") }, minLines = 3,
                modifier = Modifier.fillMaxWidth().testTag("$TAG.text"))
            OutlinedButton(onClick = { parsed = PortableSetup.parse(pasted); pasted = "" },
                enabled = !reading && pasted.isNotBlank(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.review")) { Text("Review setup") }
            when (val result = parsed) {
                null -> Unit
                is PortableSetup.Parsed.Refused -> Text(result.reason + ". Nothing was changed.",
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                is PortableSetup.Parsed.Ok -> {
                    Text("Choose a client to set up. Chunks fills in its type, name and address; you sign in " +
                        "yourself. Nothing is saved or connected until you do." +
                        if (result.skipped > 0) " ${result.skipped} unreadable or repeated entries were skipped." else "",
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    var keep by remember(result) { mutableStateOf(false) }
                    if (review != null && result.entries.size > 1 && result != retained) {
                        Row(Modifier.fillMaxWidth()) {
                            Checkbox("PortableSetup.2", checked = keep, onCheckedChange = { keep = it },
                                modifier = Modifier.testTag("$TAG.keep").semantics {
                                    contentDescription = "Keep setup for the next client"
                                })
                            Text("Keep this list in memory after choosing a client. Return to More offline tools to continue. " +
                                "Closing or leaving the app clears it.")
                        }
                    }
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
    Text("${entry.label} · ${PortableSetup.clientName(entry.client)} · ${entry.address}",
        style = MaterialTheme.typography.bodySmall)
    val explanation = when {
        !available -> "This client is unavailable in this version."
        conflict == PortableSetup.TemplateConflict.IDENTICAL_TEMPLATE ->
            "This template is already saved. To sign in to another account here, choose a different name."
        conflict == PortableSetup.TemplateConflict.SAME_ADDRESS ->
            "This address is already saved for another template. Sign in to confirm the account."
        duplicateName -> "Another connection uses this name. You can choose a different name before signing in."
        else -> null
    }
    explanation?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (available && (duplicateName || draft != null)) {
        OutlinedButton(onClick = { alternative = if (draft == null) "" else null },
            enabled = canUse, modifier = target) {
            Text(if (draft == null) "Choose another name for ${entry.label}" else "Use original name")
        }
        if (draft != null) {
            OutlinedTextField(value = draft, onValueChange = { if (it.length <= 100) alternative = it },
                label = { Text("New connection name") }, singleLine = true, isError = draft.isNotEmpty() && !valid,
                modifier = Modifier.fillMaxWidth().testTag("$TAG.new_name"))
            Text("Use a unique name of up to 100 characters. This only changes the setup template.",
                style = MaterialTheme.typography.bodySmall)
        }
    }
    OutlinedButton(onClick = { if (canUse && available && valid) onUse(entry.copy(label = label)) },
        enabled = canUse && available && valid, modifier = target.testTag("$TAG.use")) {
        Text(if (draft == null) "Set up ${entry.label}…" else "Set up with new name…")
    }
}

private const val TAG = "chunks.connections.portable_setup"
