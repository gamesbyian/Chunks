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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import io.github.gamesbyian.chunks.rpc.exactWireInteger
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
    private const val APPEARANCE_VERSION = 2
    private const val RULE_TEMPLATE_VERSION = 3
    const val MAX_PROFILES = 24
    const val MAX_TEXT = 32_000
    private const val MAX_DOCUMENT_BYTES = MAX_TEXT * 4

    data class Entry(val client: RemoteBackendKind, val label: String, val address: String) {
        override fun toString() = "PortableSetup.Entry(private)"
    }

    data class ExportPlan(val entries: List<Entry>, val omitted: Int) {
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
        data class Ok(val entries: List<Entry>, val skipped: Int, val appearance: PortableSetupAppearance? = null,
            val rules: List<PortableSetupRuleTemplate> = emptyList()) : Parsed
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

    fun export(entries: List<Entry>, appearance: PortableSetupAppearance? = null,
        rules: List<PortableSetupRuleTemplate> = emptyList()): String {
        val profiles = JSONArray()
        exportPlan(entries).entries.forEach {
            profiles.put(JSONObject().put("client", clientKey(it.client)).put("label", it.label).put("address", it.address))
        }
        val version = when {
            rules.isNotEmpty() -> RULE_TEMPLATE_VERSION
            appearance != null -> APPEARANCE_VERSION
            else -> VERSION
        }
        return JSONObject().put("format", FORMAT).put("version", version).put("profiles", profiles).apply {
            appearance?.let { put("appearance", it.encode()) }
            if (rules.isNotEmpty()) put("notificationTemplates", JSONArray(rules.distinct().map { it.encode() }))
        }.toString(2)
    }

    fun parse(text: String): Parsed {
        if (text.length > MAX_TEXT) return Parsed.Refused("This setup is too large")
        val document = try { ExactRpcJson.objectBody(text.trim()) } catch (_: Exception) {
            return Parsed.Refused("This is not a Chunks setup")
        }
        if (document.optString("format") != FORMAT) return Parsed.Refused("This is not a Chunks setup")
        val version = exactWireInteger(document.opt("version"))
        val withRules = version == RULE_TEMPLATE_VERSION.toLong()
        if (!withRules && version != VERSION.toLong() && version != APPEARANCE_VERSION.toLong())
            return Parsed.Refused("This setup was made by a different Chunks version")
        val withAppearance = version == APPEARANCE_VERSION.toLong() || (withRules && document.has("appearance"))
        val supportedFields = 3 + (if (withAppearance) 1 else 0) + (if (withRules) 1 else 0)
        if (version != VERSION.toLong() && document.length() != supportedFields)
            return Parsed.Refused("This setup contains unsupported sections")
        val appearance = if (withAppearance) {
            document.optJSONObject("appearance")?.let { PortableSetupAppearance.decode(it) }
                ?: return Parsed.Refused("The setup has incomplete or unsupported appearance settings")
        } else null
        val rules = if (withRules) {
            document.optJSONArray("notificationTemplates")?.let { PortableSetupRuleTemplate.decode(it) }
                ?: return Parsed.Refused("The setup has incomplete or unsupported notification templates")
        } else emptyList()
        val profiles = document.optJSONArray("profiles") ?: return Parsed.Refused("This setup lists no clients")
        if (profiles.length() > MAX_PROFILES) return Parsed.Refused("This setup lists too many clients")
        val entries = ArrayList<Entry>()
        var skipped = 0
        for (i in 0 until profiles.length()) {
            val row = profiles.optJSONObject(i)
            val client = RemoteBackendKind.values().firstOrNull { clientKey(it) == row?.optString("client") }
            val label = row?.optString("label").orEmpty().trim()
            val raw = row?.optString("address").orEmpty()
            // The address must already be in exported form: nothing hidden in user info or a query.
            val address = address(raw)?.takeIf { it == raw }
            if (row == null || client == null || address == null ||
                !RememberedRemoteProfileRoster.validFriendlyName(label)) { skipped++; continue }
            val entry = Entry(client, label, address)
            if (entry !in entries) entries += entry else skipped++
        }
        return Parsed.Ok(entries, skipped, appearance, rules)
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
        RemoteBackendKind.DELUGE -> "Deluge"
    }
}

@Composable
internal fun PortableSetupPanel(
    saved: List<PortableSetup.Entry>,
    additionalProtocols: Boolean,
    onUse: (PortableSetup.Entry) -> Unit
) {
    val context = LocalContext.current
    var exporting by rememberSaveable { mutableStateOf(false) }
    var importing by rememberSaveable { mutableStateOf(false) }
    // Untrusted paste may contain secrets even though exported setup does not.
    // Do not persist its raw text through the Activity saved-state mechanism.
    var pasted by remember { mutableStateOf("") }
    var parsed by remember { mutableStateOf<PortableSetup.Parsed?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var reading by remember { mutableStateOf(false) }
    var includeAppearance by rememberSaveable { mutableStateOf(false) }
    var exportAppearance by remember { mutableStateOf<PortableSetupAppearance?>(null) }
    var priorAppearance by remember { mutableStateOf<PortableSetupAppearance?>(null) }
    var applyingAppearance by remember { mutableStateOf(false) }
    var appearanceApplied by remember { mutableStateOf(false) }
    var appearanceNeedsReview by remember { mutableStateOf(false) }
    var comparisonRevision by remember { mutableStateOf(0) }
    val appearancePort = remember(context) { PortableSetupAppearancePort(context) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(exporting, includeAppearance) {
        exportAppearance = null
        if (exporting && includeAppearance) {
            exportAppearance = withContext(Dispatchers.IO) { appearancePort.readForReview() }
            if (exportAppearance == null) notice = "Current appearance settings could not be read for export."
        }
    }
    LaunchedEffect(parsed, comparisonRevision) {
        priorAppearance = null
        appearanceApplied = false
        appearanceNeedsReview = false
        if ((parsed as? PortableSetup.Parsed.Ok)?.appearance != null) {
            priorAppearance = withContext(Dispatchers.IO) { appearancePort.readForReview() }
            if (priorAppearance == null) notice = "Current appearance settings could not be read for review."
        }
    }
    val contract = remember {
        object : ActivityResultContracts.OpenDocument() {
            override fun createIntent(context: Context, input: Array<String>): Intent =
                super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        }
    }
    val picker = rememberLauncherForActivityResult(contract) { uri: Uri? ->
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
    val exportPlan = remember(saved) { PortableSetup.exportPlan(saved) }
    val rulePrivacyRevision = TransferPrivacyPolicyStore.revision
    val rulesVisible = remember(context, rulePrivacyRevision) { LocalCompletionNotices.activityVisible(context) }
    val rulesRevision by LocalCompletionNotices.templatesRevision.collectAsState()
    var includeRules by remember { mutableStateOf(false) }
    var exportRules by remember { mutableStateOf<Pair<Long, List<PortableSetupRuleTemplate>>?>(null) }
    var ruleExportUnavailable by remember { mutableStateOf(false) }
    LaunchedEffect(rulesVisible, rulesRevision, includeRules) {
        exportRules = null
        ruleExportUnavailable = false
        if (!rulesVisible) includeRules = false
        if (rulesVisible && includeRules) {
            val expected = rulesRevision
            val reviewed = withContext(Dispatchers.IO) {
                LocalCompletionNotices.readTemplates(context)?.map { PortableSetupRuleTemplate.from(it.rule) }?.distinct()
            }
            exportRules = reviewed?.let { expected to it }
            ruleExportUnavailable = reviewed == null
        }
    }
    val exportingRules = rulesVisible && includeRules
    Column(Modifier.fillMaxWidth().testTag(TAG), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Move your setup to another phone", style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.semantics { heading() })
        if (!importing) FilterChip(selected = includeAppearance, onClick = {
            exportAppearance = null
            includeAppearance = !includeAppearance
        }, label = { Text("Include appearance and transfer layout") },
            modifier = Modifier.heightIn(min = 48.dp).testTag("$TAG.include_appearance"))
        if (!importing && rulesVisible) FilterChip(selected = includeRules, onClick = {
            exportRules = null
            includeRules = !includeRules
        }, label = { Text("Include download notification templates") },
            modifier = Modifier.heightIn(min = 48.dp).testTag("$TAG.include_rules"))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                exporting = !exporting; importing = false; notice = null; pasted = ""; parsed = null
            }, enabled = !reading && !applyingAppearance &&
                (exportPlan.entries.isNotEmpty() || includeAppearance || exportingRules),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("$TAG.export")) { Text("Export setup") }
            OutlinedButton(onClick = {
                importing = !importing; exporting = false; notice = null; pasted = ""; parsed = null
            }, enabled = !reading && !applyingAppearance, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("$TAG.import")) { Text("Import setup") }
        }
        if (exporting) {
            val captured = exportAppearance.takeIf { includeAppearance }
            val ruleChoice = includeRules
            val ruleReview = exportRules?.takeIf { exportingRules && it.first == rulesRevision }
            val selectedRules = ruleReview?.second
            val ready = (!includeAppearance || captured != null) && (!exportingRules || selectedRules != null) &&
                (exportPlan.entries.isNotEmpty() || captured != null || !selectedRules.isNullOrEmpty())
            val text = remember(exportPlan, captured, selectedRules) {
                PortableSetup.export(exportPlan.entries, captured, selectedRules.orEmpty())
            }
            fun exportCurrent() = exporting && ready && exportAppearance == captured &&
                (!includeAppearance || captured != null) && includeRules == ruleChoice &&
                (!ruleChoice || (ruleReview != null && rulesVisible && LocalCompletionNotices.activityVisible(context) &&
                    TransferPrivacyPolicyStore.revision == rulePrivacyRevision &&
                    LocalCompletionNotices.templatesRevision.value == ruleReview.first && exportRules == ruleReview))
            val clipboard = rememberInformationClipboard(text, sensitive = true, authorized = ::exportCurrent)
            Text("Included: each client's type, name and HTTPS address. Not included: usernames, passwords, " +
                "tokens or anything after \"?\" in an address. Each client needs a fresh sign-in after import.",
                style = MaterialTheme.typography.bodySmall)
            SelectableInformation(clipboard) {
                Column {
                    exportPlan.entries.forEach {
                        Text("• ${it.label} · ${PortableSetup.clientName(it.client)} · ${it.address}",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    captured?.let { SetupAppearanceReview(it) }
                    if (exportingRules && selectedRules.isNullOrEmpty()) {
                        Text(when {
                            ruleExportUnavailable -> "Saved notification templates are unavailable."
                            selectedRules == null -> "Reading available notification templates…"
                            else -> "There are no notification templates to export."
                        })
                    }
                    if (!selectedRules.isNullOrEmpty()) PortableRuleTemplateSummary(selectedRules)
                }
            }
            if (exportPlan.omitted > 0) Text(
                "${exportPlan.omitted} entries are not included (invalid, repeated or beyond the export limit).",
                style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    if (!exportCurrent()) return@OutlinedButton
                    try {
                        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, text), "Share Chunks setup"))
                    } catch (_: RuntimeException) { notice = "No app is available to share the setup." }
                }, enabled = ready, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("$TAG.share")) { Text("Share…") }
                OutlinedButton(onClick = { clipboard.copy(text) },
                    enabled = ready, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("$TAG.copy")) { Text("Copy") }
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
            }, enabled = !reading && !applyingAppearance,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.document")) {
                Text("Choose setup file…")
            }
            if (reading) Text("Reading setup file…", style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            OutlinedTextField(value = pasted, onValueChange = { pasted = it.take(PortableSetup.MAX_TEXT + 1); parsed = null },
                enabled = !reading && !applyingAppearance, label = { Text("Paste a Chunks setup") }, minLines = 3,
                modifier = Modifier.fillMaxWidth().testTag("$TAG.text"))
            OutlinedButton(onClick = { parsed = PortableSetup.parse(pasted); pasted = "" },
                enabled = !reading && !applyingAppearance && pasted.isNotBlank(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.review")) { Text("Review setup") }
            when (val result = parsed) {
                null -> Unit
                is PortableSetup.Parsed.Refused -> Text(result.reason + ". Nothing was changed.",
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                is PortableSetup.Parsed.Ok -> {
                    if (result.entries.isNotEmpty()) Text("Choose a client to set up. Chunks fills in its type, name and address; you sign in " +
                        "yourself. Nothing is saved or connected until you do." +
                        if (result.skipped > 0) " ${result.skipped} unreadable or repeated entries were skipped." else "",
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    if (result.entries.isEmpty() && result.skipped > 0)
                        Text("${result.skipped} unreadable or repeated client entries were skipped.", style = MaterialTheme.typography.bodySmall)
                    else if (result.entries.isEmpty() && result.appearance == null && result.rules.isEmpty())
                        Text("This setup has no client entries.", style = MaterialTheme.typography.bodySmall)
                    result.entries.forEach { entry ->
                        val conflict = PortableSetup.conflict(entry, saved)
                        val available = additionalProtocols || entry.client == RemoteBackendKind.RTORRENT
                        Text("${entry.label} · ${PortableSetup.clientName(entry.client)} · ${entry.address}",
                            style = MaterialTheme.typography.bodySmall)
                        val explanation = when {
                            !available -> "This client is not available in this version."
                            conflict == PortableSetup.TemplateConflict.IDENTICAL_TEMPLATE ->
                                "The same nonsecret template is already saved here. Use Add connection for another account."
                            conflict == PortableSetup.TemplateConflict.SAME_ADDRESS ->
                                "This address is already saved for another template. Sign in to confirm the account."
                            conflict == PortableSetup.TemplateConflict.SAME_NAME ->
                                "This name is already used. Choose a unique name before saving."
                            else -> null
                        }
                        explanation?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        OutlinedButton(onClick = { onUse(entry) },
                            enabled = available && !applyingAppearance && conflict != PortableSetup.TemplateConflict.IDENTICAL_TEMPLATE,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.use")) {
                            Text("Set up ${entry.label}…")
                        }
                    }
                    if (result.rules.isNotEmpty()) {
                        androidx.compose.runtime.key(result) {
                            PortableRuleTemplateImport(result.rules, rulesVisible, rulePrivacyRevision)
                        }
                    }
                    val desired = result.appearance
                    val before = priorAppearance
                    if (desired != null && before != null) {
                        Text("Appearance and transfer layout", style = MaterialTheme.typography.titleSmall)
                        SetupAppearanceReview(desired, before)
                        if (appearanceNeedsReview) OutlinedButton(onClick = {
                            priorAppearance = null
                            comparisonRevision++
                            notice = null
                        }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Review current settings again") }
                        OutlinedButton(onClick = {
                            if (applyingAppearance || appearanceNeedsReview || parsed !== result || priorAppearance != before) return@OutlinedButton
                            applyingAppearance = true
                            scope.launch {
                                try {
                                    val applied = withContext(Dispatchers.IO) { appearancePort.apply(before, desired) }
                                    appearanceApplied = applied.coloursConfirmed && applied.layoutConfirmed
                                    appearanceNeedsReview = !appearanceApplied
                                    notice = listOf(
                                        if (applied.coloursConfirmed) "Client colours confirmed." else "Client colours could not be confirmed. Review the setup again.",
                                        if (applied.layoutConfirmed) "Transfers layout confirmed." else "Transfers layout could not be confirmed. Review the setup again."
                                    ).joinToString(" ")
                                } finally { applyingAppearance = false }
                            }
                        }, enabled = !applyingAppearance && !appearanceApplied && !appearanceNeedsReview,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.apply_appearance")) {
                            Text("Apply appearance and transfer layout")
                        }
                    }
                }
            }
        }
        notice?.let { Text(it, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

@Composable
private fun SetupAppearanceReview(appearance: PortableSetupAppearance, previous: PortableSetupAppearance? = null) {
    fun display(layout: PortableSetupAppearance): List<String> {
        val query = layout.transferLayout
        val presentation = query.rowPresentation
        fun enumLabel(name: String) = name.lowercase(Locale.ROOT).replace('_', ' ').replaceFirstChar { it.uppercase() }
        return listOf(
            if (layout.showClientColours) "Shown" else "Hidden",
            layout.deviceColour?.label ?: "Automatic",
            "${enumLabel(query.sortKey.name)} · ${enumLabel(query.direction.name)}",
            when {
                query.groupByStatus -> "By status"
                query.groupByEnvironment -> "By client"
                else -> "Ungrouped"
            },
            presentation.density.label() + if (presentation.textOnly) " · Text only" else "",
            presentation.fields.map { enumLabel(it.name) }.sorted().joinToString(", ").ifEmpty { "Default fields" }
        )
    }
    val labels = listOf("Client colours", "Device colour", "Transfer sort", "Transfer grouping", "Row layout", "Expert fields")
    val before = previous?.let(::display)
    display(appearance).forEachIndexed { index, value ->
        if (before == null || before[index] != value) Text(
            "${labels[index]} · " + if (before == null) value else "${before[index]} → $value",
            style = MaterialTheme.typography.bodySmall)
    }
    if (previous == appearance) Text("These settings already match this device.", style = MaterialTheme.typography.bodySmall)
}

private const val TAG = "chunks.connections.portable_setup"
