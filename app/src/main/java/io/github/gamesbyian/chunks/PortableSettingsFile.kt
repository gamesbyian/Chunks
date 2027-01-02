package io.github.gamesbyian.chunks

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import android.content.Context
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
import io.github.gamesbyian.chunks.discovery.PortableDiscovery
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.exports.SaveFile
import io.github.gamesbyian.chunks.exports.SaveFileNotice
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.SmartRoutingConditionInput
import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.routing.RoutingCondition
import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import io.github.gamesbyian.chunks.seeding.SeedingRule
import io.github.gamesbyian.chunks.seeding.SeedingRuleStore
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** The saved remote clients, by exact ID, for naming and choosing them; [address] is null when it is not portable. */
internal data class SavedClientName(val id: String, val client: RemoteBackendKind, val label: String, val address: String?) {
    override fun toString() = "SavedClientName(private)"
}

internal class PortableClients(val clients: List<SavedClientName>, val targets: List<SmartRoutingTargetChoice>, val signIns: PortableSignIns? = null)

internal val LocalPortableClients = compositionLocalOf { PortableClients(emptyList(), emptyList()) }

/**
 * O087/O098: everything Chunks can move to another device, in one document. Each part keeps its own existing format and
 * its own review; nothing in the file is applied by reading it. No folder, transfer or client ID is in it. A client's username goes in
 * unless it is left out, and its password or RPC secret only when the person asks for it in that export.
 */
internal object PortableSettingsFile {
    const val FORMAT = "chunks-settings-file"
    const val VERSION = 1
    const val MAX_CHARS = 400_000
    private const val MAX_ROUTES = 200

    /** Where a routing rule sends: this device when [client] is null, else a client known here only by type and name. */
    data class Target(val client: RemoteBackendKind?, val name: String?) {
        override fun toString() = "PortableSettingsFile.Target(private)"
    }

    data class Route(val kind: SmartRoutingPreview.Kind?, val minimumConfidence: Int, val conditions: List<RoutingCondition>, val target: Target) {
        fun matches(rule: SmartRoutingPreview.Rule, destination: String) = rule.kind == kind &&
            rule.minimumConfidence == minimumConfidence && rule.conditions == conditions && rule.targetEnvironmentId == destination
    }

    data class Contents(val preferences: PortableDevicePreferences.Parsed.Ok?, val setup: PortableSetup.Parsed.Ok?, val seeding: List<PortableSeedingRules.Entry>,
                        val routes: List<Route>, val unknownParts: Int, val proxies: List<PortableProxies.Entry> = emptyList(),
                        val discovery: PortableDiscovery.Contents? = null,
                        val templates: List<LocalCompletionWatches.Rule> = emptyList(),
                        /** The file's advice on where to find each sign-in. Always about [setup]. */
                        val guidance: List<SetupGuidance> = emptyList())

    /** A file with one kind of part, for a document that has a format of its own. */
    fun only(setup: PortableSetup.Parsed.Ok? = null, seeding: List<PortableSeedingRules.Entry> = emptyList(),
             templates: List<LocalCompletionWatches.Rule> = emptyList()) =
        Contents(null, setup, seeding, emptyList(), 0, templates = templates)

    /**
     * [text] is the whole file with a mask for every secret, and is what a person reviews. [secretIds] has the saved client
     * behind each mask, in the order of the clients.
     */
    data class Export(val text: String, val notes: List<String>, val secretIds: List<String?> = emptyList()) {
        val secrets get() = secretIds.count { it != null }

        /** Null when a chosen secret is not saved any more. */
        fun written(signIns: PortableSignIns?): String? {
            if (secrets == 0) return text
            val root = JSONObject(text)
            signIns?.fill(root.getJSONObject("parts").getJSONObject("clients"), secretIds) ?: return null
            return root.toString(2)
        }

        override fun toString() = "PortableSettingsFile.Export(private)"
    }

    /** Whether this version would open it again. */
    fun fits(text: String) = text.length <= MAX_CHARS &&
        (JSONObject(text).getJSONObject("parts").optJSONObject("clients")?.toString()?.length ?: 0) <= PortableSetup.MAX_TEXT

    fun export(preferences: Map<String, String>?, clients: List<SavedClientName>?, seeding: List<SeedingRule>?,
               routing: List<SmartRoutingPreview.Rule>?, names: List<SavedClientName>, proxies: PortableProxies.Saved? = null,
               discovery: PortableDiscovery.Saved? = null,
               templates: List<LocalCompletionTemplates.Template>? = null,
               signIns: Map<String, PortableSignIn> = emptyMap()): Export? {
        val parts = JSONObject()
        var secretIds = emptyList<String?>()
        val notes = mutableListOf<String>()
        fun left(count: Int, what: String) { if (count > 0) notes += tr("portable_settings_file.left_out",
            "{count} {what} left out.",
            count, what) }
        preferences?.takeIf { it.isNotEmpty() }?.let {
            parts.put("devicePreferences", PortableDevicePreferences.export(it))
            left(DevicePreferences.all.size - it.size, tr("portable_settings_file.preferences_that_could_not_be_read_were",
                "preferences that could not be read were"))
        }
        clients?.let { rows ->
            val entries = mutableListOf<PortableSetup.Entry>()
            val ids = mutableListOf<String>()
            for (row in rows) {
                val address = row.address ?: continue
                entries.add(PortableSetup.Entry(row.client, row.label, address))
                ids.add(row.id)
            }
            val plan = PortableSetup.savedExportPlan(entries, ids)
            val chosen = plan.entries.mapNotNull { entry -> signIns[plan.ids[entry]]?.let { entry to it } }.toMap()
            if (plan.entries.isNotEmpty()) parts.put("clients", plan.document(signIns = chosen))
            secretIds = plan.entries.map { entry -> plan.ids[entry].takeIf { chosen[entry]?.secret != null } }
            left(rows.size - plan.entries.size, tr("portable_settings_file.clients_without_a_portable_https_address_were",
                "clients without a portable HTTPS address were"))
        }
        seeding?.let { rules ->
            val rows = PortableSeedingRules.encode(rules)
            if (rows != null) parts.put("seedingRules", JSONObject(rows.text))
            left(rows?.left ?: rules.size, tr("portable_settings_file.seeding_rules_without_a_portable_condition_were",
                "seeding rules without a portable condition were"))
        }
        routing?.let { rules ->
            val rows = JSONArray()
            rules.sortedByDescending { it.priority }.take(MAX_ROUTES).forEach { rule ->
                val target = if (rule.targetEnvironmentId == EnvironmentSnapshots.LOCAL.value) JSONObject.NULL
                    else names.singleOrNull { it.id == rule.targetEnvironmentId }?.takeIf { RememberedRemoteProfileRoster.validFriendlyName(it.label) }
                        ?.let { JSONObject().put("type", PortableSetup.clientKey(it.client)).put("name", it.label.trim()) } ?: return@forEach
                val conditions = JSONArray()
                rule.conditions.forEach { condition ->
                    val (type, value) = SmartRoutingConditionInput.from(condition) ?: return@forEach
                    conditions.put(JSONObject().put("type", type.name).put("value", value))
                }
                if (conditions.length() == rule.conditions.size) rows.put(JSONObject().put("kind", rule.kind?.name ?: JSONObject.NULL)
                    .put("minimumConfidence", rule.minimumConfidence).put("conditions", conditions).put("sendTo", target))
            }
            if (rows.length() > 0) parts.put("routingRules", rows)
            left(rules.size - rows.length(), tr("portable_settings_file.routing_rules_for_a_client_that_is",
                "routing rules for a client that is no longer saved were"))
        }
        proxies?.let { saved ->
            val (peers, others) = saved.entries.partition { it.peers }
            peers.singleOrNull()?.let { parts.put("peerProxy", it.text) }
            val rows = PortableProxies.encode(others)
            if (rows != null) parts.put("proxies", rows)
            left(saved.unreadable + if (rows == null) others.size else 0, tr("portable_settings_file.proxies_that_could_not_be_read_were",
                "proxies that could not be read were"))
        }
        discovery?.let { saved ->
            PortableDiscovery.encode(saved.contents)?.let { parts.put("discovery", it) }
            left(saved.left, tr("portable_settings_file.feeds_or_indexers_with_private_or_unclear",
                "feeds or indexers with private or unclear addresses were"))
            left(saved.unreadable, tr("portable_settings_file.discover_lists_that_could_not_be_read",
                "Discover lists that could not be read were"))
        }
        templates?.let { saved ->
            // A file selection belongs to one job on this device, so a restricted template is never widened by moving it.
            val rows = saved.filter { it.selection == null }.map { PortableCompletionTemplate.document(it.rule) }
            if (rows.isNotEmpty()) parts.put("completionTemplates", JSONArray(rows))
            left(saved.size - rows.size, tr("portable_settings_file.download_templates_limited_to_one_file_selection",
                "download templates limited to one file selection were"))
        }
        if (parts.length() == 0) return null
        val text = JSONObject().put("format", FORMAT).put("version", VERSION).put("parts", parts).toString(2)
        return if (!fits(text)) null else Export(text, notes, secretIds)
    }

    /** Null refuses the whole document: one damaged part is never skipped silently. */
    fun parse(text: String): Contents? {
        if (text.length !in 1..MAX_CHARS) return null
        return try {
            val root = ExactRpcJson.objectBody(text.trim())
            require(root.keys().asSequence().toSet() == setOf("format", "version", "parts") && root.opt("format") == FORMAT &&
                root.opt("version") == VERSION.toLong())
            val parts = root.getJSONObject("parts")
            val known = setOf("devicePreferences", "clients", "seedingRules", "routingRules", "proxies", "peerProxy", "discovery",
                "completionTemplates", SetupGuidance.PART)
            fun part(name: String): JSONObject? = if (parts.has(name)) parts.getJSONObject(name) else null
            val preferences = if (parts.has("devicePreferences")) {
                PortableDevicePreferences.parse(parts.get("devicePreferences") as String) as? PortableDevicePreferences.Parsed.Ok
                    ?: return null
            } else null
            val setup = part("clients")?.let { PortableSetup.parse(it.toString()) as PortableSetup.Parsed.Ok }
            Contents(preferences,
                setup,
                part("seedingRules")?.let { requireNotNull(PortableSeedingRules.decode(it.toString())) }.orEmpty(),
                if (parts.has("routingRules")) routes(parts.getJSONArray("routingRules")) else emptyList(),
                parts.keys().asSequence().count { it !in known },
                (if (parts.has("peerProxy")) listOf(PortableProxies.Entry(null, null, (parts.get("peerProxy") as String)
                    .also { requireNotNull(PortableProxies.peerProxy(it)) })) else emptyList()) +
                    if (parts.has("proxies")) PortableProxies.decode(parts.getJSONArray("proxies")) else emptyList(),
                part("discovery")?.let(PortableDiscovery::decode),
                if (parts.has("completionTemplates")) templates(parts.getJSONArray("completionTemplates")) else emptyList(),
                if (parts.has(SetupGuidance.PART)) SetupGuidance.decode(parts.getJSONArray(SetupGuidance.PART), setup?.entries.orEmpty()) else emptyList())
        } catch (_: Exception) { null }
    }

    private fun templates(rows: JSONArray): List<LocalCompletionWatches.Rule> {
        require(rows.length() in 1..LocalCompletionTemplates.LIMIT)
        return List(rows.length()) { requireNotNull(PortableCompletionTemplate.decodeDocument(rows.getJSONObject(it))) }
    }

    private fun routes(rows: JSONArray): List<Route> {
        require(rows.length() in 1..MAX_ROUTES)
        return List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            require(row.keys().asSequence().toSet() == setOf("kind", "minimumConfidence", "conditions", "sendTo"))
            val confidence = row.get("minimumConfidence") as Long
            val raw = row.getJSONArray("conditions")
            require(confidence in 0L..100L && raw.length() <= 16)
            val kind = if (row.isNull("kind")) null else SmartRoutingPreview.Kind.valueOf(row.get("kind") as String)
            require(kind != null || raw.length() > 0)
            val target = if (row.isNull("sendTo")) Target(null, null) else row.getJSONObject("sendTo").let { to ->
                require(to.keys().asSequence().toSet() == setOf("type", "name"))
                val name = to.get("name") as String
                require(RememberedRemoteProfileRoster.validFriendlyName(name) && name == name.trim())
                Target(RemoteBackendKind.entries.single { PortableSetup.clientKey(it) == to.get("type") }, name)
            }
            Route(kind, confidence.toInt(), List(raw.length()) { at ->
                val condition = raw.getJSONObject(at)
                requireNotNull(SmartRoutingConditionInput.valueOf(condition.get("type") as String).parse(condition.get("value") as String))
            }, target)
        }
    }

    /** The one saved client of this type and name, only as a visible first choice; the person confirms or changes it. */
    fun suggested(target: Target, known: PortableClients): String? =
        if (target.client == null) known.targets.singleOrNull { it.environmentId == EnvironmentSnapshots.LOCAL.value }?.environmentId
        else known.clients.singleOrNull { it.client == target.client && it.label.trim().equals(target.name, ignoreCase = true) }?.id
            ?.takeIf { id -> known.targets.any { it.environmentId == id } }

    /** Imported rules rank after every saved one, in file order. Rules already saved, or with no chosen client, are not added. */
    fun merged(saved: List<SmartRoutingPreview.Rule>, routes: List<Route>, chosen: Map<Target, String>): List<SmartRoutingPreview.Rule> {
        val rows = saved.sortedByDescending { it.priority }.toMutableList()
        routes.forEach { route ->
            val destination = chosen[route.target] ?: return@forEach
            if (rows.none { route.matches(it, destination) }) rows += SmartRoutingPreview.Rule(UUID.randomUUID().toString(), 0,
                route.kind, route.minimumConfidence, destination, route.conditions)
        }
        return rows.mapIndexed { index, rule -> rule.copy(priority = rows.size - index) }
    }
}

private enum class FilePart(private val labelMessage: Message, private val detailMessage: Message) {
    PREFERENCES(message("common.device_preferences", "Device preferences"), message("portable_settings_file.settings_of_this_device_without_proxies_or",
        "Settings of this device, without proxies or folders")),
    CLIENTS(message("common.remote_clients", "Remote clients"), message("portable_settings_file.type_name_and_https_address_no_sign",
        "Type, name and HTTPS address, with usernames. Passwords only if you choose them below")),
    SEEDING(message("common.seeding_rules_2", "Seeding rules"), message("portable_settings_file.names_tracker_hosts_and_limits_no_clients",
        "Names, tracker hosts and limits. No clients or assignments")),
    ROUTING(message("portable_settings_file.smart_routing_rules", "Smart Routing rules"), message("portable_settings_file.conditions_and_the_type_and_name_of",
        "Conditions, and the type and name of each client")),
    PROXIES(message("portable_settings_file.proxies", "Proxies"), message("portable_settings_file.addresses_for_web_traffic_clients_and_this",
        "Addresses for web traffic, clients and this device's peers, and any fixed host addresses. No sign-ins")),
    DISCOVERY(message("portable_settings_file.discover_feeds_filters_and_searches", "Discover feeds, filters and searches"), message("portable_settings_file.public_feed_addresses_and_your_saved_words",
        "Public feed addresses and your saved words. No indexers, sign-ins or private addresses")),
    TEMPLATES(message("common.download_templates", "Download templates"), message("portable_settings_file.conditions_only_no_downloads_or_file_selections",
        "Conditions only. No downloads or file selections, and nothing is turned on"));
    val label: String get() = labelMessage.text
    val detail: String get() = detailMessage.text
}

@Composable
internal fun PortableSettingsFilePanel(modifier: Modifier = Modifier) {
    val privacy = TransferPrivacyPolicyStore.revision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    // A lock drops an open review. Switching apps keeps it; work already running stays fenced.
    key(privacy, TransferPrivacyRuntime.visibilityRevision) { SettingsFile(modifier) { privacy == TransferPrivacyPolicyStore.revision && lifecycle == TransferPrivacyRuntime.lifecycleRevision } }
}

@Composable
private fun SettingsFile(modifier: Modifier, current: () -> Boolean) {
    val context = LocalContext.current
    val known = LocalPortableClients.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var chosen by remember { mutableStateOf<Set<FilePart>?>(null) }
    var exported by remember { mutableStateOf<PortableSettingsFile.Export?>(null) }
    // A new export starts with user names and without secrets, whatever the last one had.
    var signInExport by remember { mutableStateOf(SignInExport()) }
    val allowPlaintext = rememberPlaintextGate()
    var importing by remember { mutableStateOf(false) }
    var pasted by remember { mutableStateOf("") }
    var contents by remember { mutableStateOf<PortableSettingsFile.Contents?>(null) }
    var language by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)

    fun work(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        notice = ""
        scope.launch {
            try { block() } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { notice = tr("portable_settings_file.that_did_not_work_and_nothing_was",
                "That did not work, and nothing was changed.") }
            finally { busy = false }
        }
    }
    suspend fun review(read: suspend () -> ReturnedFile) {
        contents = null
        language = false
        when (val file = withContext(Dispatchers.Default) { read() }) {
            is ReturnedFile.Settings -> contents = file.contents
            is ReturnedFile.Language -> { LanguageImport.check(context, file.text); language = true }
            is ReturnedFile.Problem -> { notice = file.message; return }
        }
        importing = false; pasted = ""
    }
    val picker = rememberLauncherForActivityResult(remember { androidx.activity.result.contract.ActivityResultContracts.OpenDocument() }) { uri ->
        if (uri != null) work {
            review { ReturnedFile.read(context, uri) }
        }
    }

    Column(modifier.fillMaxWidth().testTag(SETTINGS_FILE_TAG), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("portable_settings_file.one_settings_file", "One settings file"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Text(tr("portable_settings_file.move_your_preferences_client_list_and_rules",
            "Move your preferences, client list and rules to another device in one file. It has no transfers, and passwords only if you choose them. " +
            "The other device reviews each part before anything changes."), style = MaterialTheme.typography.bodySmall)
        OutlinedButton({
            chosen = if (chosen == null) FilePart.entries.toSet() - FilePart.PROXIES - FilePart.DISCOVERY else null
            exported = null; importing = false; contents = null; notice = ""; signInExport = SignInExport()
        }, target, enabled = !busy) { GlyphLabel(R.drawable.chunks_glyph_save, if (chosen == null) tr("portable_settings_file.export_a_settings_file",
            "Export a settings file") else tr("portable_settings_file.cancel_export",
            "Cancel export")) }
        chosen?.let { parts ->
            FilePart.entries.forEach { part ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$SETTINGS_FILE_TAG.${part.name}")
                    .toggleable(part in parts, enabled = !busy, role = Role.Checkbox) {
                        chosen = if (it) parts + part else parts - part
                        exported = null
                    }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox("PortableSettingsFile.1", part in parts, null)
                    Column { Text(part.label); Text(part.detail, style = MaterialTheme.typography.bodySmall) }
                }
            }
            val rows = remember(known) { known.clients.mapNotNull { client -> if (client.address == null) null else known.signIns?.account(client.id)
                ?.let { SignInExportRow(client.id, client.client, client.label, it) } } }
            if (FilePart.CLIENTS in parts) SignInExportChoices(rows, signInExport, !busy) { exported = null }
            OutlinedButton({ work {
                val signIns = if (FilePart.CLIENTS in parts) rows.mapNotNull { row -> signInExport.reviewed(row)?.let { row.id to it } }.toMap() else emptyMap()
                val preferences = if (FilePart.PREFERENCES in parts) DevicePreferences.read(context) else null
                val next = withContext(Dispatchers.IO) {
                    val rules = if (FilePart.SEEDING in parts) SeedingRuleStore(context).load().also { check(!it.unreadable) }.rules else null
                    val routing = if (FilePart.ROUTING in parts) (SmartRoutingPolicyStore(context).read() as SmartRoutingPolicyStore.Read.Ready).policy.rules else null
                    // Null while this device's downloads are locked or the list is damaged; the other parts still export.
                    val templates = if (FilePart.TEMPLATES in parts) LocalCompletionTemplates.read(context) else null
                    PortableSettingsFile.export(preferences, known.clients.takeIf { FilePart.CLIENTS in parts }, rules, routing, known.clients,
                        if (FilePart.PROXIES in parts) PortableProxies.read(context) else null,
                        if (FilePart.DISCOVERY in parts) PortableDiscovery.read(context) else null, templates, signIns)
                        ?.let { if (FilePart.TEMPLATES in parts && templates == null)
                            it.copy(notes = it.notes + tr("portable_settings_file.download_templates_could_not_be_read_and",
                                "Download templates could not be read and were left out.")) else it }
                }
                exported = next
                if (next == null) notice = tr("portable_settings_file.there_is_nothing_to_export_in_the",
                    "There is nothing to export in the chosen parts, or it is too large for one file.")
            } }, target, enabled = !busy && parts.isNotEmpty()) { GlyphLabel(R.drawable.chunks_glyph_preview, tr("portable_settings_file.review_settings_file",
                "Review settings file")) }
            exported?.let { export ->
                export.notes.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                Text(tr("portable_settings_file.names_addresses_and_tracker_hosts_can_be",
                    "Names, addresses and tracker hosts can be private. Share this only with a device or app you trust."))
                val fileName = signInFileName("chunks-settings.json", export.secrets)
                // Only now is a secret read: after the review, the warning and Android's confirmation.
                fun written(use: (String) -> Unit) = allowPlaintext(export.secrets) {
                    val full = if (exported === export) export.written(known.signIns) else null
                    when {
                        full == null -> notice = tr("portable_setup.sign_ins_changed", "The saved sign-ins changed. Review the export again.")
                        !PortableSettingsFile.fits(full) -> notice = tr("portable_setup.export_too_large", "This is too large for one file. Leave something out.")
                        else -> use(full)
                    }
                }
                val clipboard = rememberInformationClipboard(export.text, sensitive = true) { exported === export && current() }
                SelectableInformation(clipboard) {
                    Text(export.text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("$SETTINGS_FILE_TAG.text"))
                }
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton({ written { clipboard.copy(it) } }, place) { Text(tr("portable_settings_file.copy_settings",
                        "Copy settings")) }
                    OutlinedButton({ written { if (current()) SaveFile.start(context, fileName, "application/json", it.toByteArray(Charsets.UTF_8)) } },
                        place, enabled = !busy) { Text(tr("common.save_file", "Save file")) }
                }
                SaveFileNotice(fileName)
                OutlinedButton({ written { full -> work {
                    OwnedDiagnosticShare.shareReviewed(context, fileName, full.toByteArray(Charsets.UTF_8),
                        "application/json", tr("portable_settings_file.settings_file", "settings file")) { exported === export && current() }
                    notice = tr("common.opened_sharing_saving_depends_on_the_receiving",
                        "Opened sharing. Saving depends on the receiving app.")
                } } }, target, enabled = !busy) { Text(tr("portable_settings_file.share_settings_file", "Share settings file")) }
            }
        }
        OutlinedButton({
            importing = !importing; pasted = ""; chosen = null; exported = null; contents = null; notice = ""
        }, target, enabled = !busy) { Text(if (importing) tr("portable_settings_file.cancel_settings_import", "Cancel settings import") else tr("portable_settings_file.import_a_settings_file",
            "Import a settings file")) }
        if (importing) {
            OutlinedButton({
                try { picker.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }
                catch (_: android.content.ActivityNotFoundException) { notice = tr("common.no_document_picker_available",
                    "No document picker available.") }
            }, target, enabled = !busy) { GlyphLabel(R.drawable.chunks_glyph_browse_file, tr("portable_settings_file.open_settings_file",
                "Open settings file")) }
            OutlinedTextField(pasted, { pasted = it.take(PortableSettingsFile.MAX_CHARS + 1) }, Modifier.fillMaxWidth(),
                enabled = !busy, label = { Text(tr("portable_settings_file.or_paste_a_settings_file", "Or paste a settings file")) }, maxLines = 6)
            Button({ val text = pasted; work { review { ReturnedFile.open(text, context.packageName) } } }, target, enabled = !busy && pasted.isNotBlank()) { GlyphLabel(R.drawable.chunks_glyph_preview, tr("portable_settings_file.read_settings",
                "Read settings")) }
        }
        ConfigureWithAgent(tr("portable_settings_file.one_settings_file", "One settings file"))
        if (language) LanguageImportReview(busy, ::work) { notice = it }
        contents?.let { file ->
            PortableSettingsParts(file)
            OutlinedButton({ contents = null; notice = "" }, target, enabled = !busy) { Text(tr("portable_settings_file.close_settings_file",
                "Close settings file")) }
        }
        if (notice.isNotEmpty()) Text(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

/** Each part of a file with its own review and its own button. Showing it changes nothing. */
@Composable
internal fun PortableSettingsParts(file: PortableSettingsFile.Contents, onComplete: (() -> Unit)? = null) {
    val known = LocalPortableClients.current
    if (file.unknownParts > 0) Text(tr("portable_settings_file.parts_are_from_a_newer_chunks_version",
        "{unknownParts} parts are from a newer Chunks version and are not used.",
        file.unknownParts))
    file.preferences?.let { PreferencePart(it) }
    file.setup?.let { ClientPart(it, file.guidance, onComplete) }
    if (file.seeding.isNotEmpty()) SeedingPart(file.seeding)
    if (file.routes.isNotEmpty()) RoutingPart(file.routes, known)
    if (file.proxies.isNotEmpty()) ProxyPart(file.proxies)
    file.discovery?.let { DiscoveryPart(it) }
    if (file.templates.isNotEmpty()) TemplatePart(file.templates)
}

@Composable
private fun PartHeading(text: String) =
    Text(text, style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })

@Composable
private fun PreferencePart(parsed: PortableDevicePreferences.Parsed.Ok) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(parsed) { mutableStateOf(false) }
    var comparison by remember(parsed) { mutableStateOf<PreferenceComparison?>(null) }
    var results by remember(parsed) { mutableStateOf<List<String>>(emptyList()) }
    PartHeading(tr("portable_settings_file.device_preferences_in_the_file", "Device preferences in the file"))
    val shown = comparison
    if (shown == null) OutlinedButton({
        busy = true
        scope.launch {
            try {
                comparison = preferenceComparison(parsed, DevicePreferences.read(context, parsed.values.keys))
            } finally { busy = false }
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !busy) { Text(tr("portable_settings_file.compare_with_this_device",
        "Compare with this device")) }
    else PreferenceDifferences(shown, busy) { chosen ->
        if (busy || comparison !== shown) return@PreferenceDifferences
        busy = true
        scope.launch {
            try {
                val applied = shown.applySelected(context, chosen)
                comparison = applied.comparison
                results = applied.receipts
            } finally { busy = false }
        }
    }
    results.forEach { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}

@Composable
private fun ClientPart(setup: PortableSetup.Parsed.Ok, guidance: List<SetupGuidance>, onComplete: (() -> Unit)?) {
    PartHeading(tr("portable_settings_file.remote_clients_in_the_file", "Remote clients in the file"))
    setup.entries.forEach {
        Text("${it.label} · ${RemoteProtocolLabels.kind(it.client)} · ${it.address}")
        SuppliedSignInText(it.client, setup.signIn(it))
    }
    SuppliedSignInsNote(setup)
    if (setup.skipped > 0) Text(tr("portable_settings_file.unusable_or_repeated_entries_were_skipped",
        "{skipped} unusable or repeated entries were skipped.",
        setup.skipped))
    CompleteSetupAction(setup.entries, guidance, setup.signIns, onComplete)
}

@Composable
private fun SeedingPart(entries: List<PortableSeedingRules.Entry>) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(entries) { mutableStateOf(false) }
    var said by remember(entries) { mutableStateOf<String?>(null) }
    PartHeading(tr("portable_settings_file.seeding_rules_in_the_file", "Seeding rules in the file"))
    entries.forEach { entry ->
        val rule = remember(entry) { entry.rule(emptySet()) }
        Text("${rule.name}\n${rule.trackerDomains.sorted().joinToString(", ")} · ${rule.policy.describe()}")
    }
    val done = said
    if (done != null) Text(done, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    else OutlinedButton({
        busy = true
        scope.launch {
            try {
                said = withContext(Dispatchers.IO) {
                    val store = SeedingRuleStore(context)
                    val saved = store.load()
                    val added = entries.filterNot { entry -> saved.rules.any(entry::matches) }.distinctBy { it.template }
                        .map { it.rule(emptySet()).copy(environments = emptySet(), includeFutureEnvironments = false) }
                    when {
                        saved.unreadable -> tr("portable_settings_file.the_saved_seeding_rules_could_not_be",
                            "The saved seeding rules could not be read, so nothing was added.")
                        added.isEmpty() -> tr("portable_settings_file.these_rules_are_already_saved", "These rules are already saved.")
                        store.update { now -> now.takeUnless { it.unreadable }?.copy(rules = now.rules + added) } ->
                            tr("portable_settings_file.added_rules_that_apply_to_no_client",
                                "Added {addedCount} rules that apply to no client yet. Edit each one in Smart Seeding to choose " +
                                "clients.",
                                added.size)
                        else -> tr("portable_settings_file.the_rules_could_not_be_saved", "The rules could not be saved.")
                    }
                }
            } finally { busy = false }
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !busy) { Text(tr("portable_settings_file.add_seeding_rules_applying_to_no_client",
        "Add seeding rules, applying to no client")) }
}

@Composable
private fun DiscoveryPart(contents: PortableDiscovery.Contents) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(contents) { mutableStateOf(false) }
    var said by remember(contents) { mutableStateOf<String?>(null) }
    PartHeading(tr("portable_settings_file.discover_lists_in_the_file", "Discover lists in the file"))
    contents.feeds.forEach { Text(tr("portable_settings_file.feed", "Feed: {name} · {host}", it.name, it.host)) }
    contents.filters.forEach { Text(tr("portable_settings_file.filter", "Filter: {value}", it)) }
    contents.searches.forEach { Text(tr("portable_settings_file.search", "Search: {value}", it)) }
    val done = said
    if (done != null) { Text(done, Modifier.semantics { liveRegion = LiveRegionMode.Polite }); return }
    Text(tr("portable_settings_file.adding_them_does_not_turn_discover_on",
        "Adding them does not turn Discover on. If feeds are already checked in the background, new ones are checked too."),
        style = MaterialTheme.typography.bodySmall)
    OutlinedButton({
        busy = true
        scope.launch {
            try {
                val added = withContext(Dispatchers.IO) { PortableDiscovery.add(context, contents) }
                val count = added.feeds + added.filters + added.searches
                said = when {
                    count > 0 -> tr("portable_settings_file.added_feeds_filters_and_searches_some_could",
                        "Added {feeds} feeds, {filters} filters and {searches} searches.{problem, select, yes { Some could not be " +
                        "saved, or a list is full.} other {}}",
                        added.feeds, added.filters, added.searches, added.problem)
                    added.problem -> tr("portable_settings_file.these_could_not_be_saved_or_a",
                        "These could not be saved, or a list is full. Your saved lists were not changed.")
                    else -> tr("portable_settings_file.these_are_already_saved", "These are already saved.")
                }
            } finally { busy = false }
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !busy) { Text(tr("portable_settings_file.add_to_discover",
        "Add to Discover")) }
}

@Composable
private fun TemplatePart(rules: List<LocalCompletionWatches.Rule>) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(rules) { mutableStateOf(false) }
    var said by remember(rules) { mutableStateOf<String?>(null) }
    PartHeading(tr("portable_settings_file.download_templates_in_the_file", "Download templates in the file"))
    rules.forEach { Text(it.templateDescription()) }
    val done = said
    if (done != null) { Text(done, Modifier.semantics { liveRegion = LiveRegionMode.Polite }); return }
    Text(tr("portable_settings_file.a_template_does_nothing_until_you_choose",
        "A template does nothing until you choose it for a download."), style = MaterialTheme.typography.bodySmall)
    OutlinedButton({
        busy = true
        scope.launch {
            try {
                said = withContext(Dispatchers.IO) { addTemplates(context, rules) }
            } finally { busy = false }
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !busy) { Text(tr("portable_settings_file.add_download_templates",
        "Add download templates")) }
}

private fun addTemplates(context: Context, rules: List<LocalCompletionWatches.Rule>): String {
    val (requested, added) = LocalCompletionTemplates.addPortable(context, rules)
        ?: return tr("portable_settings_file.the_saved_templates_could_not_be_read",
            "The saved templates could not be read, so nothing was added.")
    return when {
        requested == 0 -> tr("portable_settings_file.these_templates_are_already_saved", "These templates are already saved.")
        added == requested -> tr("portable_settings_file.added_download_templates", "Added {added} download templates.", added)
        else -> tr("portable_settings_file.added_of_download_templates_the_others_could",
            "Added {added} of {requested} download templates. The others could not be saved, or the list is full.",
            added, requested)
    }
}

@Composable
private fun RoutingPart(routes: List<PortableSettingsFile.Route>, known: PortableClients) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(routes) { mutableStateOf(false) }
    var said by remember(routes) { mutableStateOf<String?>(null) }
    val targets = remember(routes) { routes.map { it.target }.distinct() }
    var chosen by remember(routes, known.targets) {
        mutableStateOf(targets.mapNotNull { t -> PortableSettingsFile.suggested(t, known)?.let { t to it } }.toMap())
    }
    PartHeading(tr("portable_settings_file.smart_routing_rules_in_the_file", "Smart Routing rules in the file"))
    routes.forEach { route ->
        Text(tr("portable_settings_file.sends_to",
            "{plus}\nSends to {targetName}",
            listOfNotNull(route.kind?.name?.lowercase()?.replaceFirstChar(Char::uppercase)?.let { "$it, ${route.minimumConfidence}% sure" })
            .plus(route.conditions.mapNotNull { SmartRoutingConditionInput.from(it)?.let { (type, value) -> "${type.label}: $value" } })
            .joinToString(" · "), route.target.name ?: tr("common.this_device_2", "This device")))
    }
    val done = said
    if (done != null) { Text(done, Modifier.semantics { liveRegion = LiveRegionMode.Polite }); return }
    targets.forEach { target ->
        Text(tr("portable_settings_file.use_which_client_here_for",
            "Use which client here for {targetName}?",
            target.name?.let { "$it (${RemoteProtocolLabels.kind(requireNotNull(target.client))})" } ?: tr("common.this_device_2",
            "This device")))
        known.targets.forEach { choice ->
            FilterChip(selected = chosen[target] == choice.environmentId, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp),
                onClick = { chosen = if (chosen[target] == choice.environmentId) chosen - target else chosen + (target to choice.environmentId) },
                label = { Text(choice.label) })
        }
    }
    val ready = routes.count { it.target in chosen }
    Text(tr("portable_settings_file.added_rules_rank_after_your_own_they",
        "Added rules rank after your own. They only suggest a client in Add, and only while Smart Routing is on. Changing the rules " +
        "ends any saved automatic job copy."), style = MaterialTheme.typography.bodySmall)
    OutlinedButton({
        val picked = chosen
        busy = true
        scope.launch {
            try {
                said = withContext(Dispatchers.IO) {
                    val store = SmartRoutingPolicyStore(context)
                    val read = store.read() as? SmartRoutingPolicyStore.Read.Ready
                        ?: return@withContext tr("portable_settings_file.the_saved_routing_rules_could_not_be",
                            "The saved routing rules could not be read, so nothing was added.")
                    val rules = PortableSettingsFile.merged(read.policy.rules, routes, picked)
                    val added = rules.size - read.policy.rules.size
                    if (added == 0) tr("portable_settings_file.these_rules_are_already_saved", "These rules are already saved.")
                    else if (store.save(read.revision, read.policy.copy(rules = rules)) == SmartRoutingPolicyStore.Save.SAVED)
                        tr("portable_settings_file.added_routing_rules", "Added {added} routing rules.", added) else tr("portable_settings_file.the_rules_could_not_be_saved",
                            "The rules could not be saved.")
                }
            } finally { busy = false }
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !busy && ready > 0) {
        Text(tr("portable_settings_file.add_of_routing_rules", "Add {ready} of {routesCount} routing rules", ready, routes.size))
    }
}

internal const val SETTINGS_FILE_TAG = "chunks.options.settings_file"
