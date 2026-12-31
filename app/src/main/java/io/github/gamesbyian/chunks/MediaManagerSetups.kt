package io.github.gamesbyian.chunks

import android.content.Context
import android.util.Base64
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.media.CompletionHandoff
import io.github.gamesbyian.chunks.media.MediaManagerCheckResult
import io.github.gamesbyian.chunks.media.MediaManagerConnectionCheck
import io.github.gamesbyian.chunks.media.MediaManagerKind
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The person's own Sonarr and Radarr: the category each watches on the torrent client, and the address and sealed
 * API key for imports asked for by hand. Either half can stand alone. Nothing here runs by itself.
 */
internal class MediaManagerSetups internal constructor(context: Context, private val keys: SealingKeys) {
    constructor(context: Context) : this(context, AndroidKeystoreSealingKeys("chunks_media_managers_v1"))

    /** [address] is set only together with a sealed key. */
    data class Setup(val address: String?, val category: String?) {
        override fun toString() = "Media manager setup (redacted)"
    }

    private val prefs = context.applicationContext.getSharedPreferences("chunks_media_managers_v1", Context.MODE_PRIVATE)

    fun all(): Map<MediaManagerKind, Setup> = synchronized(LOCK) {
        MediaManagerKind.entries.mapNotNull { kind ->
            val address = prefs.getString("${kind.name}.address", null)?.takeIf { prefs.contains("${kind.name}.key") }
            val category = prefs.getString("${kind.name}.category", null)
            if (address == null && category == null) null else kind to Setup(address, category)
        }.toMap()
    }

    /** The key saved for exactly this manager and address, or null when there is none or it cannot be opened. */
    fun key(kind: MediaManagerKind, address: String): String? = synchronized(LOCK) {
        try {
            val parts = String(SealedBlob.open(requireNotNull(keys.decryptionKey()),
                Base64.decode(requireNotNull(prefs.getString("${kind.name}.key", null)), Base64.NO_WRAP)), Charsets.UTF_8).split('\n')
            parts[2].takeIf { parts.size == 3 && parts[0] == kind.name && parts[1] == address }
        } catch (_: Exception) { null }
    }

    /** With a null [key] the saved one stays, and only for the same address. False when nothing was changed. */
    fun save(kind: MediaManagerKind, setup: Setup, key: String?): Boolean = synchronized(LOCK) {
        val name = kind.name
        val before = all()[kind]
        if (setup.address != null && key == null && before?.address != setup.address) return@synchronized false
        val sealed = if (setup.address == null || key == null) null else try {
            Base64.encodeToString(SealedBlob.seal(keys.encryptionKey(), "$name\n${setup.address}\n$key".toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        } catch (_: Exception) { return@synchronized false }
        prefs.edit().putString("$name.address", setup.address).putString("$name.category", setup.category).apply {
            if (setup.address == null) remove("$name.key") else if (sealed != null) putString("$name.key", sealed)
        }.commit()
    }

    fun forget(kind: MediaManagerKind): Boolean = save(kind, Setup(null, null), null)

    companion object {
        private val LOCK = Any()

        /** qBittorrent's category, and Deluge's and rTorrent's label, are what the managers watch. On Transmission they
         *  go by folder, and Chunks does not offer aria2 or BiglyBT labels. */
        fun watches(kind: TorrentClientKind) = kind == TorrentClientKind.QBITTORRENT || kind == TorrentClientKind.DELUGE ||
            kind == TorrentClientKind.RTORRENT

        /** The managers that can be asked for an import: set up here, or used by an automatic rule. */
        fun configured(context: Context): Set<MediaManagerKind> =
            MediaManagerSetups(context).all().filterValues { it.address != null }.keys +
                CompletionHandoff.Store(context).rules().mapNotNull { it.kind }
    }
}

/** What is set up, read off the main thread. Null until it is read. [revision] reads it again. */
@Composable
internal fun rememberMediaManagerSetups(revision: Int = 0): Map<MediaManagerKind, MediaManagerSetups.Setup>? {
    val context = LocalContext.current
    return produceState<Map<MediaManagerKind, MediaManagerSetups.Setup>?>(null, revision) {
        value = withContext(Dispatchers.IO) { MediaManagerSetups(context).all() }
    }.value
}

/** One tap puts the category a manager watches in the Add form's own label field. Nothing is chosen by itself. */
@Composable
internal fun ManagerCategoryChoices(client: TorrentClientKind, text: String, enabled: Boolean, onText: (String) -> Unit) {
    if (!MediaManagerSetups.watches(client)) return
    val choices = rememberMediaManagerSetups().orEmpty().mapNotNull { (kind, setup) -> setup.category?.let { kind to it } }
    if (choices.isEmpty()) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        choices.forEach { (kind, category) ->
            val chosen = text.trim() == category
            FilterChip(selected = chosen, enabled = enabled, onClick = { onText(if (chosen) "" else category) },
                label = { Text("${kind.title}: $category") }, modifier = Modifier.heightIn(min = 48.dp).testTag("$MANAGER_CATEGORY_TAG.${kind.name}"))
        }
    }
    choices.firstOrNull { text.trim() == it.second }?.let { (kind, _) ->
        Text(tr("media_manager_setups.can_import_this_by_itself_if_it",
            "{kindTitle} can import this by itself if it watches this client and recognises the name.",
            kind.title),
            style = MaterialTheme.typography.bodySmall)
    }
}

internal const val MANAGER_CATEGORY_TAG = "chunks.add.manager_category"

@Composable
internal fun MediaManagerSetupDialog(kind: MediaManagerKind, existing: MediaManagerSetups.Setup?,
                                     check: suspend (String, String) -> MediaManagerCheckResult = { address, key ->
                                         MediaManagerConnectionCheck(kind).read(address, key) }, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val name = kind.title
    var category by remember { mutableStateOf(existing?.category.orEmpty()) }
    var address by remember { mutableStateOf(existing?.address.orEmpty()) }
    var key by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    var message by remember { mutableStateOf("") }
    val problem = AddClientLabel.problem(category)
    val keeps = existing?.address != null && key.isBlank() && address.trim() == existing.address
    val ready = job == null && problem == null &&
        if (address.isBlank()) key.isBlank() && category.isNotBlank() else key.isNotBlank() || keeps

    /** Null when saved, or why nothing was. */
    suspend fun saved(address: String, typed: String, category: String?, keep: Boolean): String? {
        val store = MediaManagerSetups(context)
        suspend fun store(base: String?, secret: String?) =
            if (withContext(Dispatchers.IO) { store.save(kind, MediaManagerSetups.Setup(base, category), secret) }) null
            else tr("media_manager_setups.this_could_not_be_stored_securely_on",
                "This could not be stored securely on this device, so nothing was changed.")
        if (address.isBlank()) return store(null, null)
        if (keep) return store(existing?.address, null)
        val base = normalServiceBase(address) ?: return tr("media_manager_setups.nothing_was_saved",
            "{addressMessage} Nothing was saved.",
            MediaManagerCheckResult.Refused.ADDRESS.message(kind))
        val checked = try { check(base, typed) } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
        return when (checked) {
            is MediaManagerCheckResult.Checked -> store(base, typed.trim())
            is MediaManagerCheckResult.Refused -> tr("common.nothing_was_saved",
                "{checkedMessage} Nothing was saved.",
                checked.message(kind))
            else -> tr("media_manager_setups.did_not_confirm_this_key_nothing_was",
                "{name} did not confirm this key. Nothing was saved.",
                name)
        }
    }

    fun run(work: suspend () -> String?) {
        if (job != null) return
        message = ""
        job = scope.launch {
            val failure = work()
            job = null
            if (failure == null) close() else message = failure
        }
    }
    val dismiss = { job?.cancel(); key = ""; close() }

    ReviewableAlertDialog(onDismissRequest = dismiss, title = { Text(if (existing == null) tr("media_manager_setups.set_up",
        "Set up {name}",
        name) else tr("media_manager_setups.change",
        "Change {name}",
        name)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr("media_manager_setups.imports_finished_downloads_by_itself_from_the",
                    "{name} imports finished downloads by itself from the category it watches on your torrent client.",
                    name))
                OutlinedTextField(category, { category = it; message = "" }, singleLine = true, enabled = job == null, isError = problem != null,
                    label = { Text(tr("media_manager_setups.category_watches_optional", "Category {name} watches (optional)", name)) },
                    supportingText = { Text(problem ?: tr("media_manager_setups.copy_it_from_settings_download_clients_in",
                        "Copy it from Settings, Download Clients in {name}. Add then offers it with one tap.",
                        name)) },
                    modifier = Modifier.fillMaxWidth().testTag("$MANAGER_SETUP_TAG.category"))
                Text(tr("media_manager_setups.it_is_the_category_on_qbittorrent_and",
                    "It is the category on qBittorrent and the label on Deluge or rTorrent. On Transmission {name} goes by folder, so " +
                    "it is not offered there.",
                    name),
                    style = MaterialTheme.typography.bodySmall)
                Text(tr("media_manager_setups.import_by_hand_optional", "Import by hand (optional)"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
                Text(tr("media_manager_setups.for_downloads_outside_that_category_this_adds",
                    "For downloads outside that category. This adds an import button to finished transfers."), style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(address, { if (it.length <= 2048) { address = it; key = ""; message = "" } }, singleLine = true, enabled = job == null,
                    label = { Text(tr("common.https_address", "{name} HTTPS address", name)) }, modifier = Modifier.fillMaxWidth().testTag("$MANAGER_SETUP_TAG.address"),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
                HomeServiceAccess(address, HomeServices.Use.MEDIA, enabled = job == null)
                SecurePasswordInput(key, { if (it.length <= 128) { key = it; message = "" } }, label = tr("common.api_key",
                    "{name} API key",
                    name), enabled = job == null)
                Text(if (keeps) tr("media_manager_setups.a_key_is_saved_leave_this_empty", "A key is saved. Leave this empty to keep it.") else tr("media_manager_setups.the_key_is_checked_with_then_stored",
                    "The key is checked with {name}, then stored encrypted on this device and never shown.",
                    name),
                    style = MaterialTheme.typography.bodySmall)
                if (job != null) Text(tr("media_manager_setups.checking", "Checking {name}…", name), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (message.isNotEmpty()) Text(message, color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (existing != null) TextButton(enabled = job == null, modifier = Modifier.heightIn(min = 48.dp), onClick = { run {
                    if (withContext(Dispatchers.IO) { MediaManagerSetups(context).forget(kind) }) null else tr("media_manager_setups.could_not_be_forgotten",
                        "{name} could not be forgotten.",
                        name) } }) {
                    Text(tr("media_manager_setups.forget", "Forget {name}", name)) }
            }
        },
        confirmButton = { TextButton(enabled = ready, onClick = {
            val at = address; val typed = key; val label = AddClientLabel.chosen(category); val keep = keeps
            key = ""
            run { saved(at, typed, label, keep) }
        }) { Text(if (address.isBlank() || keeps) tr("common.save", "Save") else tr("common.check_and_save", "Check and save")) } },
        dismissButton = { TextButton(onClick = dismiss) { Text(tr("common.cancel", "Cancel")) } })
}

internal const val MANAGER_SETUP_TAG = "chunks.media_manager.setup"
