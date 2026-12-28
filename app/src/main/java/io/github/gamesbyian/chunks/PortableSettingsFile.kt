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
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** The saved remote clients, by exact ID, for naming and choosing them; [address] is null when it is not portable. */
internal data class SavedClientName(val id: String, val client: RemoteBackendKind, val label: String, val address: String?) {
    override fun toString() = "SavedClientName(private)"
}

internal class PortableClients(val clients: List<SavedClientName>, val targets: List<SmartRoutingTargetChoice>,
                               /** Clients read from a file continue in Connections, where each one needs a fresh sign-in. */
                               val setup: SetupImportReview?)

internal val LocalPortableClients = compositionLocalOf { PortableClients(emptyList(), emptyList(), null) }

/**
 * O087/O098: everything Chunks can move to another device, in one document. Each part keeps its own existing format and
 * its own review; nothing in the file is applied by reading it. No sign-in, token, folder, transfer or client ID is in it.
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

    data class Contents(val preferences: String?, val setup: PortableSetup.Parsed.Ok?, val seeding: List<PortableSeedingRules.Entry>,
                        val routes: List<Route>, val unknownParts: Int, val proxies: List<PortableProxies.Entry> = emptyList(),
                        val discovery: PortableDiscovery.Contents? = null,
                        val templates: List<LocalCompletionWatches.Rule> = emptyList())

    data class Export(val text: String, val notes: List<String>)

    fun export(preferences: Map<String, String>?, clients: List<SavedClientName>?, seeding: List<SeedingRule>?,
               routing: List<SmartRoutingPreview.Rule>?, names: List<SavedClientName>, proxies: PortableProxies.Saved? = null,
               discovery: PortableDiscovery.Saved? = null,
               templates: List<LocalCompletionTemplates.Template>? = null): Export? {
        val parts = JSONObject()
        val notes = mutableListOf<String>()
        fun left(count: Int, what: String) { if (count > 0) notes += "$count $what left out." }
        preferences?.takeIf { it.isNotEmpty() }?.let {
            parts.put("devicePreferences", PortableDevicePreferences.export(it))
            left(DevicePreferences.all.size - it.size, "preferences that could not be read were")
        }
        clients?.let { rows ->
            val plan = PortableSetup.savedExportPlan(rows.filter { it.address != null }.map { PortableSetup.Entry(it.client, it.label, it.address!!) },
                rows.filter { it.address != null }.map { it.id })
            if (plan.entries.isNotEmpty()) parts.put("clients", JSONObject(PortableSetup.export(plan.entries)))
            left(rows.size - plan.entries.size, "clients without a portable HTTPS address were")
        }
        seeding?.let { rules ->
            val rows = PortableSeedingRules.encode(rules)
            if (rows != null) parts.put("seedingRules", JSONObject(rows.text))
            left(rows?.left ?: rules.size, "seeding rules without a portable condition were")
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
            left(rules.size - rows.length(), "routing rules for a client that is no longer saved were")
        }
        proxies?.let { saved ->
            val (peers, others) = saved.entries.partition { it.peers }
            peers.singleOrNull()?.let { parts.put("peerProxy", it.text) }
            val rows = PortableProxies.encode(others)
            if (rows != null) parts.put("proxies", rows)
            left(saved.unreadable + if (rows == null) others.size else 0, "proxies that could not be read were")
        }
        discovery?.let { saved ->
            PortableDiscovery.encode(saved.contents)?.let { parts.put("discovery", it) }
            left(saved.left, "feeds or indexers with private or unclear addresses were")
            left(saved.unreadable, "Discover lists that could not be read were")
        }
        templates?.let { saved ->
            // A file selection belongs to one job on this device, so a restricted template is never widened by moving it.
            val rows = saved.filter { it.selection == null }.map { JSONObject(PortableCompletionTemplate.encode(it.rule)) }
            if (rows.isNotEmpty()) parts.put("completionTemplates", JSONArray(rows))
            left(saved.size - rows.size, "download templates limited to one file selection were")
        }
        if (parts.length() == 0) return null
        val text = JSONObject().put("format", FORMAT).put("version", VERSION).put("parts", parts).toString(2)
        return if (text.length > MAX_CHARS) null else Export(text, notes)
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
                "completionTemplates")
            fun part(name: String): JSONObject? = if (parts.has(name)) parts.getJSONObject(name) else null
            val preferences = if (parts.has("devicePreferences")) parts.get("devicePreferences") as String else null
            require(preferences == null || PortableDevicePreferences.parse(preferences) is PortableDevicePreferences.Parsed.Ok)
            Contents(preferences,
                part("clients")?.let { PortableSetup.parse(it.toString()) as PortableSetup.Parsed.Ok },
                part("seedingRules")?.let { requireNotNull(PortableSeedingRules.decode(it.toString())) }.orEmpty(),
                if (parts.has("routingRules")) routes(parts.getJSONArray("routingRules")) else emptyList(),
                parts.keys().asSequence().count { it !in known },
                (if (parts.has("peerProxy")) listOf(PortableProxies.Entry(null, null, (parts.get("peerProxy") as String)
                    .also { requireNotNull(PortableProxies.peerProxy(it)) })) else emptyList()) +
                    if (parts.has("proxies")) PortableProxies.decode(parts.getJSONArray("proxies")) else emptyList(),
                part("discovery")?.let(PortableDiscovery::decode),
                if (parts.has("completionTemplates")) templates(parts.getJSONArray("completionTemplates")) else emptyList())
        } catch (_: Exception) { null }
    }

    private fun templates(rows: JSONArray): List<LocalCompletionWatches.Rule> {
        require(rows.length() in 1..LocalCompletionTemplates.LIMIT)
        return List(rows.length()) { requireNotNull(PortableCompletionTemplate.decode(rows.getJSONObject(it).toString())) }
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

    /** Bounded, strict UTF-8; null when the document is too large or is not text. */
    fun readText(input: java.io.InputStream): String? = input.use { stream ->
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = stream.read(buffer)
            if (count == -1) break
            out.write(buffer, 0, count)
            if (out.size() > MAX_CHARS * 4) return null
        }
        try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(out.toByteArray())).toString()
        } catch (_: java.nio.charset.CharacterCodingException) { null }
    }
}

private enum class FilePart(val label: String, val detail: String) {
    PREFERENCES("Device preferences", "Settings of this device, without proxies or folders"),
    CLIENTS("Remote clients", "Type, name and HTTPS address. No sign-ins"),
    SEEDING("Seeding rules", "Names, tracker hosts and limits. No clients or assignments"),
    ROUTING("Smart Routing rules", "Conditions, and the type and name of each client"),
    PROXIES("Proxies", "Addresses for web traffic, clients and this device's peers, and any fixed host addresses. No sign-ins"),
    DISCOVERY("Discover feeds, filters and searches", "Public feed addresses and your saved words. No indexers, sign-ins or private addresses"),
    TEMPLATES("Download templates", "Conditions only. No downloads or file selections, and nothing is turned on")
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
    var importing by remember { mutableStateOf(false) }
    var pasted by remember { mutableStateOf("") }
    var contents by remember { mutableStateOf<PortableSettingsFile.Contents?>(null) }
    var notice by remember { mutableStateOf("") }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)

    fun work(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        notice = ""
        scope.launch {
            try { block() } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { notice = "That did not work, and nothing was changed." }
            finally { busy = false }
        }
    }
    suspend fun review(text: String?) {
        contents = text?.let { withContext(Dispatchers.Default) { PortableSettingsFile.parse(it) } }
        if (contents == null) notice = "This is not a usable Chunks settings file, so none of it was used."
        else { importing = false; pasted = "" }
    }
    val picker = rememberLauncherForActivityResult(remember { androidx.activity.result.contract.ActivityResultContracts.OpenDocument() }) { uri ->
        if (uri != null) work {
            review(withContext(Dispatchers.IO) {
                if (uri.scheme != "content") null else context.contentResolver.openInputStream(uri)?.let(PortableSettingsFile::readText)
            })
        }
    }

    Column(modifier.fillMaxWidth().testTag(SETTINGS_FILE_TAG), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("One settings file", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Text("Move your preferences, client list and rules to another device in one file. It has no usernames, passwords or " +
            "transfers. The other device reviews each part before anything changes.", style = MaterialTheme.typography.bodySmall)
        OutlinedButton({
            chosen = if (chosen == null) FilePart.entries.toSet() - FilePart.PROXIES - FilePart.DISCOVERY else null
            exported = null; importing = false; contents = null; notice = ""
        }, target, enabled = !busy) { GlyphLabel(R.drawable.chunks_glyph_save, if (chosen == null) "Export a settings file" else "Cancel export") }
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
            OutlinedButton({ work {
                val preferences = if (FilePart.PREFERENCES in parts) DevicePreferences.read(context) else null
                val next = withContext(Dispatchers.IO) {
                    val rules = if (FilePart.SEEDING in parts) SeedingRuleStore(context).load().also { check(!it.unreadable) }.rules else null
                    val routing = if (FilePart.ROUTING in parts) (SmartRoutingPolicyStore(context).read() as SmartRoutingPolicyStore.Read.Ready).policy.rules else null
                    // Null while this device's downloads are locked or the list is damaged; the other parts still export.
                    val templates = if (FilePart.TEMPLATES in parts) LocalCompletionTemplates.read(context) else null
                    PortableSettingsFile.export(preferences, known.clients.takeIf { FilePart.CLIENTS in parts }, rules, routing, known.clients,
                        if (FilePart.PROXIES in parts) PortableProxies.read(context) else null,
                        if (FilePart.DISCOVERY in parts) PortableDiscovery.read(context) else null, templates)
                        ?.let { if (FilePart.TEMPLATES in parts && templates == null)
                            it.copy(notes = it.notes + "Download templates could not be read and were left out.") else it }
                }
                exported = next
                if (next == null) notice = "There is nothing to export in the chosen parts, or it is too large for one file."
            } }, target, enabled = !busy && parts.isNotEmpty()) { GlyphLabel(R.drawable.chunks_glyph_preview, "Review settings file") }
            exported?.let { export ->
                export.notes.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                Text("Names, addresses and tracker hosts can be private. Share this only with a device or app you trust.")
                val clipboard = rememberInformationClipboard(export.text, sensitive = true) { exported === export && current() }
                SelectableInformation(clipboard) {
                    Text(export.text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("$SETTINGS_FILE_TAG.text"))
                }
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton({ clipboard.copy(export.text) }, place) { Text("Copy settings") }
                    OutlinedButton({ if (current()) SaveFile.start(context, "chunks-settings.json", "application/json", export.text.toByteArray(Charsets.UTF_8)) },
                        place, enabled = !busy) { Text("Save file") }
                }
                SaveFileNotice("chunks-settings.json")
                OutlinedButton({ work {
                    OwnedDiagnosticShare.shareReviewed(context, "chunks-settings.json", export.text.toByteArray(Charsets.UTF_8),
                        "application/json", "settings file") { exported === export && current() }
                    notice = "Opened sharing. Saving depends on the receiving app."
                } }, target, enabled = !busy) { Text("Share settings file") }
            }
        }
        OutlinedButton({
            importing = !importing; pasted = ""; chosen = null; exported = null; contents = null; notice = ""
        }, target, enabled = !busy) { Text(if (importing) "Cancel settings import" else "Import a settings file") }
        if (importing) {
            OutlinedButton({
                try { picker.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }
                catch (_: android.content.ActivityNotFoundException) { notice = "No document picker available." }
            }, target, enabled = !busy) { GlyphLabel(R.drawable.chunks_glyph_browse_file, "Open settings file") }
            OutlinedTextField(pasted, { pasted = it.take(PortableSettingsFile.MAX_CHARS + 1) }, Modifier.fillMaxWidth(),
                enabled = !busy, label = { Text("Or paste a settings file") }, maxLines = 6)
            Button({ val text = pasted; work { review(text) } }, target, enabled = !busy && pasted.isNotBlank()) { GlyphLabel(R.drawable.chunks_glyph_preview, "Read settings") }
        }
        contents?.let { file ->
            if (file.unknownParts > 0) Text("${file.unknownParts} parts are from a newer Chunks version and are not used.")
            file.preferences?.let { PreferencePart(it) }
            file.setup?.let { ClientPart(it, known) }
            if (file.seeding.isNotEmpty()) SeedingPart(file.seeding)
            if (file.routes.isNotEmpty()) RoutingPart(file.routes, known)
            if (file.proxies.isNotEmpty()) ProxyPart(file.proxies)
            file.discovery?.let { DiscoveryPart(it) }
            if (file.templates.isNotEmpty()) TemplatePart(file.templates)
            OutlinedButton({ contents = null; notice = "" }, target, enabled = !busy) { Text("Close settings file") }
        }
        if (notice.isNotEmpty()) Text(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

@Composable
private fun PartHeading(text: String) =
    Text(text, style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })

@Composable
private fun PreferencePart(text: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(text) { mutableStateOf(false) }
    var comparison by remember(text) { mutableStateOf<PreferenceComparison?>(null) }
    var results by remember(text) { mutableStateOf<List<String>>(emptyList()) }
    PartHeading("Device preferences in the file")
    val shown = comparison
    if (shown == null) OutlinedButton({
        busy = true
        scope.launch {
            try {
                (PortableDevicePreferences.parse(text) as? PortableDevicePreferences.Parsed.Ok)?.let {
                    comparison = preferenceComparison(it, DevicePreferences.read(context))
                }
            } finally { busy = false }
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !busy) { Text("Compare with this device") }
    else PreferenceDifferences(shown, busy) { chosen ->
        busy = true
        scope.launch {
            try {
                val outcome = DevicePreferences.apply(context, shown.current, shown.other.filterKeys { it in chosen })
                comparison = shown.copy(current = DevicePreferences.read(context))
                results = DevicePreferences.all.mapNotNull { field -> outcome[field.id]?.let { "${field.label} · ${it.text}" } }
            } finally { busy = false }
        }
    }
    results.forEach { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}

@Composable
private fun ClientPart(setup: PortableSetup.Parsed.Ok, known: PortableClients) {
    val review = known.setup
    PartHeading("Remote clients in the file")
    setup.entries.forEach { Text("${it.label} · ${PortableSetup.clientName(it.client)} · ${it.address}") }
    if (setup.skipped > 0) Text("${setup.skipped} unusable or repeated entries were skipped.")
    if (review == null) return
    if (review.templates == setup) Text("Ready in Connections > More offline tools. Each client needs its own sign-in, and " +
        "leaving the app clears the list.", Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    else OutlinedButton({ review.templates = setup }, Modifier.fillMaxWidth().heightIn(min = 48.dp),
        enabled = setup.entries.isNotEmpty()) { Text("Set these up in Connections") }
}

@Composable
private fun SeedingPart(entries: List<PortableSeedingRules.Entry>) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(entries) { mutableStateOf(false) }
    var said by remember(entries) { mutableStateOf<String?>(null) }
    PartHeading("Seeding rules in the file")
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
                        saved.unreadable -> "The saved seeding rules could not be read, so nothing was added."
                        added.isEmpty() -> "These rules are already saved."
                        store.save(saved.copy(rules = saved.rules + added)) ->
                            "Added ${added.size} rules that apply to no client yet. Edit each one in Smart Seeding to choose clients."
                        else -> "The rules could not be saved."
                    }
                }
            } finally { busy = false }
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !busy) { Text("Add seeding rules, applying to no client") }
}

@Composable
private fun DiscoveryPart(contents: PortableDiscovery.Contents) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(contents) { mutableStateOf(false) }
    var said by remember(contents) { mutableStateOf<String?>(null) }
    PartHeading("Discover lists in the file")
    contents.feeds.forEach { Text("Feed: ${it.name} · ${it.host}") }
    contents.filters.forEach { Text("Filter: $it") }
    contents.searches.forEach { Text("Search: $it") }
    val done = said
    if (done != null) { Text(done, Modifier.semantics { liveRegion = LiveRegionMode.Polite }); return }
    Text("Adding them does not turn Discover on. If feeds are already checked in the background, new ones are checked too.",
        style = MaterialTheme.typography.bodySmall)
    OutlinedButton({
        busy = true
        scope.launch {
            try {
                val added = withContext(Dispatchers.IO) { PortableDiscovery.add(context, contents) }
                val count = added.feeds + added.filters + added.searches
                said = when {
                    count > 0 -> "Added ${added.feeds} feeds, ${added.filters} filters and ${added.searches} searches." +
                        if (added.problem) " Some could not be saved, or a list is full." else ""
                    added.problem -> "These could not be saved, or a list is full. Your saved lists were not changed."
                    else -> "These are already saved."
                }
            } finally { busy = false }
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !busy) { Text("Add to Discover") }
}

@Composable
private fun TemplatePart(rules: List<LocalCompletionWatches.Rule>) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(rules) { mutableStateOf(false) }
    var said by remember(rules) { mutableStateOf<String?>(null) }
    PartHeading("Download templates in the file")
    rules.forEach { Text(it.templateDescription()) }
    val done = said
    if (done != null) { Text(done, Modifier.semantics { liveRegion = LiveRegionMode.Polite }); return }
    Text("A template does nothing until you choose it for a download.", style = MaterialTheme.typography.bodySmall)
    OutlinedButton({
        busy = true
        scope.launch {
            try {
                said = withContext(Dispatchers.IO) { addTemplates(context, rules) }
            } finally { busy = false }
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !busy) { Text("Add download templates") }
}

private fun addTemplates(context: Context, rules: List<LocalCompletionWatches.Rule>): String {
    var saved = LocalCompletionTemplates.read(context) ?: return "The saved templates could not be read, so nothing was added."
    val wanted = rules.distinct().filter { rule -> saved.none { it.selection == null && it.rule == rule } }
    var added = 0
    for (rule in wanted) {
        // Saving refuses a rule already kept for one file selection; the copy for any selection is a separate template.
        val bound = saved.firstOrNull { it.rule == rule }
        saved = (if (bound == null) LocalCompletionTemplates.save(context, saved, rule)
            else LocalCompletionTemplates.copyForAnySelection(context, saved, bound)) ?: break
        added++
    }
    return when {
        wanted.isEmpty() -> "These templates are already saved."
        added == wanted.size -> "Added $added download templates."
        else -> "Added $added of ${wanted.size} download templates. The others could not be saved, or the list is full."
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
    PartHeading("Smart Routing rules in the file")
    routes.forEach { route ->
        Text(listOfNotNull(route.kind?.name?.lowercase()?.replaceFirstChar(Char::uppercase)?.let { "$it, ${route.minimumConfidence}% sure" })
            .plus(route.conditions.mapNotNull { SmartRoutingConditionInput.from(it)?.let { (type, value) -> "${type.label}: $value" } })
            .joinToString(" · ") + "\nSends to ${route.target.name ?: "This device"}")
    }
    val done = said
    if (done != null) { Text(done, Modifier.semantics { liveRegion = LiveRegionMode.Polite }); return }
    targets.forEach { target ->
        Text("Use which client here for ${target.name?.let { "$it (${PortableSetup.clientName(requireNotNull(target.client))})" } ?: "This device"}?")
        known.targets.forEach { choice ->
            FilterChip(selected = chosen[target] == choice.environmentId, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp),
                onClick = { chosen = if (chosen[target] == choice.environmentId) chosen - target else chosen + (target to choice.environmentId) },
                label = { Text(choice.label) })
        }
    }
    val ready = routes.count { it.target in chosen }
    Text("Added rules rank after your own. They only suggest a client in Add, and only while Smart Routing is on. " +
        "Changing the rules ends any saved automatic job copy.", style = MaterialTheme.typography.bodySmall)
    OutlinedButton({
        val picked = chosen
        busy = true
        scope.launch {
            try {
                said = withContext(Dispatchers.IO) {
                    val store = SmartRoutingPolicyStore(context)
                    val read = store.read() as? SmartRoutingPolicyStore.Read.Ready
                        ?: return@withContext "The saved routing rules could not be read, so nothing was added."
                    val rules = PortableSettingsFile.merged(read.policy.rules, routes, picked)
                    val added = rules.size - read.policy.rules.size
                    if (added == 0) "These rules are already saved."
                    else if (store.save(read.revision, read.policy.copy(rules = rules)) == SmartRoutingPolicyStore.Save.SAVED)
                        "Added $added routing rules." else "The rules could not be saved."
                }
            } finally { busy = false }
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !busy && ready > 0) {
        Text("Add $ready of ${routes.size} routing rules")
    }
}

internal const val SETTINGS_FILE_TAG = "chunks.options.settings_file"
