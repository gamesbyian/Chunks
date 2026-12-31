package io.github.gamesbyian.chunks.discovery

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.ReviewableAlertDialog
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import io.github.gamesbyian.chunks.OutlinedTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.ClearableTransferSearchField
import io.github.gamesbyian.chunks.rememberInformationClipboard
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import io.github.gamesbyian.chunks.ExternalAddSource
import io.github.gamesbyian.chunks.ProviderDocumentRead
import io.github.gamesbyian.chunks.PublicQr
import io.github.gamesbyian.chunks.QrAddSourceButton
import io.github.gamesbyian.chunks.create.PublicShareManifest
import io.github.gamesbyian.chunks.create.HostedAtom
import io.github.gamesbyian.chunks.create.snapshotDigest
import io.github.gamesbyian.chunks.create.publicAtomAddress
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Inspect a borrowed stream. Never follow a URL or retain the source for cleanup. */
internal fun readPublicCollection(input: InputStream, current: () -> Boolean): PublicShareManifest.CollectionPreview? {
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (current()) {
        val count = input.read(buffer, 0, minOf(buffer.size, PublicShareManifest.MAX_INPUT - bytes.size() + 1))
        if (count == -1) {
            if (!current()) return null
            return PublicShareManifest.previews(bytes.toByteArray())?.takeIf { current() }
        }
        if (count <= 0 || count > PublicShareManifest.MAX_INPUT - bytes.size()) return null
        bytes.write(buffer, 0, count)
    }
    return null
}

@Composable
internal fun PublicManifestReview(gate: DiscoveryGate, onReview: (ExternalAddSource) -> Unit,
                                  watch: DiscoveryWatchStore.Settings?, subscribe: (String) -> Unit) {
    var permission by remember(gate) { mutableStateOf<DiscoveryGate.Ticket?>(null) }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton(modifier = button, onClick = { permission = gate.begin() }) {
        Text(tr("discovery.public_manifest_review.read_a_shared_json_or_atom_collection", "Read a shared JSON or Atom collection"))
    }
    val ticket = permission?.takeIf(gate::stillAllowed) ?: return
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var text by remember(ticket) { mutableStateOf("") }
    var hosted by remember(ticket) { mutableStateOf(false) }
    var reading by remember(ticket) { mutableStateOf(false) }
    var error by remember(ticket) { mutableStateOf<String?>(null) }
    var rows by remember(ticket) { mutableStateOf<PublicShareManifest.CollectionPreview?>(null) }
    fun current() = permission === ticket && gate.stillAllowed(ticket) &&
        !DiscoveryResults.changingEnabled.value && lifecycle.currentState == Lifecycle.State.RESUMED
    val resolver = LocalContext.current.applicationContext.contentResolver
    var picked by remember(ticket) { mutableStateOf<Uri?>(null) }
    var choosing by remember(ticket) { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (choosing && permission === ticket && gate.stillAllowed(ticket)) {
            choosing = false
            picked = uri?.takeIf { it.scheme == "content" && !it.authority.isNullOrBlank() }
            error = if (uri != null && picked == null) tr("discovery.public_manifest_review.choose_a_readable_android_document",
                "Choose a readable Android document.") else null
        }
    }
    var expected by remember(ticket) { mutableStateOf("") }
    var baseline by remember(ticket) { mutableStateOf<PublicShareManifest.CollectionPreview?>(null) }
    val entries = rows
    ReviewableAlertDialog(onDismissRequest = { permission = null }, title = { Text(tr("discovery.public_manifest_review.shared_collection",
        "Shared collection")) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            val digestInput = expected
            key(ticket, entries) {
                CollectionComparisonPanel(entries, entries?.accepts(digestInput) == true) {
                    current() && rows === entries && digestInput == expected
                }
            }
            if (entries == null) {
                baseline?.let {
                    Text(tr("discovery.public_manifest_review.comparing_with_earlier_items_sha_256",
                        "Comparing with {count} earlier items · SHA-256 {digest}",
                        it.size, it.digest))
                    Text(tr("discovery.public_manifest_review.read_another_collection_only_the_new_collection",
                        "Read another collection. Only the new collection can supply items to Add."))
                    if (expected.isNotEmpty()) Text(tr("discovery.public_manifest_review.the_earlier_checksum_stays_in_place_check",
                        "The earlier checksum stays in place. Check the new checksum with the sender."))
                    TextButton(onClick = { baseline = null }, enabled = !choosing && !reading, modifier = button) {
                        Text(tr("discovery.public_manifest_review.forget_earlier_collection", "Forget earlier collection"))
                    }
                }
                if (picked == null && text.isEmpty()) OutlinedButton(
                    enabled = !reading && !choosing, modifier = button,
                    onClick = { hosted = !hosted; error = null }
                ) { Text(if (hosted) tr("discovery.public_manifest_review.use_file_or_paste_instead", "Use file or paste instead") else tr("discovery.public_manifest_review.read_from_a_public_atom_url",
                    "Read from a public Atom URL…")) }
                if (hosted) {
                    Text(tr("discovery.public_manifest_review.use_a_public_chunks_atom_export_up",
                        "Use a public Chunks Atom export up to 256 KiB without tokens or sign-in. The server sees your IP address. " +
                        "Fetch once without subscribing or following redirects."))
                    if (text.isEmpty()) QrAddSourceButton(
                        enabled = !reading && !choosing, publicQr = PublicQr.ATOM,
                        captureSource = {
                            { permission === ticket && gate.stillAllowed(ticket) && hosted &&
                                text.isEmpty() && !reading && !choosing && rows == null }
                        },
                        onUseLink = { address ->
                            if (current() && text.isEmpty() && hosted) {
                                text = address
                                error = null
                            }
                        }
                    )
                    OutlinedTextField(text, {
                        text = it.takeIf { value -> value.length <= 4096 }.orEmpty()
                        error = if (it.length > 4096) tr("discovery.public_manifest_review.url_too_long", "URL too long.") else null
                    }, enabled = !reading, singleLine = true, label = { Text(tr("discovery.public_manifest_review.public_https_atom_url",
                        "Public HTTPS Atom URL")) },
                        modifier = Modifier.fillMaxWidth())
                } else {
                    Text(tr("discovery.public_manifest_review.choose_an_original_chunks_json_or_atom",
                        "Choose an original Chunks JSON or Atom export up to 256 KiB, or paste it below. Saving comparison checksums " +
                        "is optional. A cloud document provider may download the file."))
                    OutlinedButton(modifier = button, enabled = !reading && !choosing && text.isEmpty(), onClick = {
                        if (!current()) return@OutlinedButton
                        if (picked != null) picked = null else {
                            choosing = true
                            try { picker.launch(arrayOf("*/*")) } catch (_: RuntimeException) {
                                choosing = false
                                error = tr("discovery.public_manifest_review.the_document_picker_is_unavailable",
                                    "The document picker is unavailable.")
                            }
                        }
                    }) { Text(if (picked == null) tr("discovery.public_manifest_review.choose_collection_file", "Choose collection file") else tr("discovery.public_manifest_review.clear_selected_file",
                        "Clear selected file")) }
                    if (picked == null) OutlinedTextField(text, {
                        text = it.takeIf { value -> value.length <= PublicShareManifest.MAX_INPUT }.orEmpty()
                        error = if (it.length > PublicShareManifest.MAX_INPUT) tr("discovery.public_manifest_review.collection_too_large",
                            "Collection too large.") else null
                    }, enabled = !reading && !choosing, maxLines = 5, label = { Text(tr("discovery.public_manifest_review.public_share_json_or_atom",
                        "Public share JSON or Atom")) },
                        modifier = Modifier.fillMaxWidth())
                }
                error?.let { Text(it) }
            } else {
                if (hosted && snapshotDigest(text) != null) Text(tr("discovery.public_manifest_review.snapshot_matches_the_sha_256_in_the",
                    "Snapshot matches the SHA-256 in the link."))
                Text(tr("common.collection_sha_256", "Collection SHA-256 · {digest}", entries.digest))
                val clipboard = rememberInformationClipboard(ticket to entries, sensitive = true) {
                    current() && rows === entries
                }
                OutlinedButton(modifier = button, onClick = { clipboard.copy(entries.digest) }) {
                    Text(tr("common.copy_collection_sha_256", "Copy collection SHA-256"))
                }
                OutlinedTextField(expected, { expected = it.take(65) }, singleLine = true,
                    label = { Text(tr("discovery.public_manifest_review.senders_collection_sha_256_optional",
                        "Sender’s collection SHA-256 (optional)")) }, modifier = Modifier.fillMaxWidth(),
                    isError = !entries.accepts(expected))
                if (expected.isNotEmpty()) Text(if (entries.accepts(expected)) tr("discovery.public_manifest_review.collection_matches_the_supplied_sha_256",
                    "Collection matches the supplied SHA-256.")
                    else tr("discovery.public_manifest_review.incomplete_or_different_sha_256_check_the",
                        "Incomplete or different SHA-256. Check the exact export with the sender."))
                Text(tr("discovery.public_manifest_review.the_comparison_stays_on_this_device_it",
                    "The comparison stays on this device. It covers the collection text including formatting. Sender, torrent " +
                    "contents and availability are unverified."))
                if (hosted && watch != null && entries.canSubscribe(text, expected)) {
                    PublicFeedSubscription(text, watch) {
                        gate.publishIfAllowed(ticket) {
                            if (current() && hosted && rows === entries && entries.canSubscribe(text, expected)) {
                                permission = null
                                subscribe(text)
                            }
                        }
                    }
                }
                OutlinedButton(modifier = button, enabled = entries.accepts(expected), onClick = {
                    if (current() && rows === entries && entries.accepts(expected)) {
                        baseline = entries
                        rows = null
                        picked = null
                        if (!hosted) text = ""
                        error = null
                    }
                }) { Text(tr("discovery.public_manifest_review.compare_this_with_another_collection",
                    "Compare this with another collection…")) }
                SharedCollectionItems(entries, expected, { current() && rows === entries && entries.accepts(expected) },
                    baseline) { item ->
                    gate.publishIfAllowed(ticket) {
                        if (current() && rows === entries && entries.accepts(expected)) {
                            permission = null
                            onReview(ExternalAddSource.Magnet(item.magnet))
                        }
                    }
                }
            }
        }
    }, confirmButton = {
        if (entries == null) TextButton(modifier = button, enabled = !reading && !choosing && (text.isNotEmpty() || picked != null), onClick = {
            if (!current() || reading) return@TextButton
            val input = text
            val file = picked
            val remote = hosted
            val revision = TransferPrivacyRuntime.lifecycleRevision
            fun permitted() = current() && picked == file && text == input && remote == hosted &&
                (!remote || revision == TransferPrivacyRuntime.lifecycleRevision)
            reading = true
            error = null
            scope.launch {
                try {
                    if (!permitted()) return@launch
                    val parsed = if (file != null && !remote) {
                        ProviderDocumentRead.read<PublicShareManifest.CollectionPreview?>(resolver, file, { null }, { null }) { stream, read ->
                            readPublicCollection(stream) { read.active && permitted() }
                        }
                    } else withContext(Dispatchers.IO) {
                        val job = currentCoroutineContext()
                        fun authorized() = job.isActive && permitted()
                        if (!authorized()) return@withContext null
                        if (remote) HostedAtom().receive(input, ::authorized)
                        else PublicShareManifest.previews(input)
                    }
                    if (permitted()) {
                        rows = parsed
                        if (parsed == null) error = tr("discovery.public_manifest_review.could_not_read_a_complete_chunks_collection",
                            "Could not read a complete Chunks collection. Check the original export.")
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    if (permitted()) error = if (remote) tr("discovery.public_manifest_review.could_not_verify_the_public_https_export",
                        "Could not verify the public HTTPS export.")
                        else tr("discovery.public_manifest_review.could_not_read_this_file_choose_the",
                            "Could not read this file. Choose the original export again.")
                } finally { reading = false }
            }
        }) { Text(if (reading) tr("common.reading", "Reading…") else if (hosted) tr("discovery.public_manifest_review.fetch_public_atom_once",
            "Fetch public Atom once") else if (picked != null) tr("discovery.public_manifest_review.read_selected_file",
            "Read selected file") else tr("discovery.public_manifest_review.read_offline",
            "Read offline")) }
    }, dismissButton = {
        TextButton(modifier = button, onClick = { permission = null }) { Text(tr("common.close", "Close")) }
    })
}

// A snapshot has a permanent content identity. Never convert it into an unpinned feed.
internal fun PublicShareManifest.CollectionPreview.canSubscribe(address: String, expected: String) =
    accepts(expected) && snapshotDigest(address) == null && publicAtomAddress(address) != null

@Composable
private fun PublicFeedSubscription(address: String, watch: DiscoveryWatchStore.Settings, save: () -> Unit) {
    var reviewing by remember(address, watch) { mutableStateOf(false) }
    val button = Modifier.heightIn(min = 48.dp)
    if (!reviewing) {
        OutlinedButton(modifier = button, onClick = { reviewing = true }) { Text(tr("discovery.public_manifest_review.review_feed_subscription",
            "Review feed subscription…")) }
        return
    }
    Text(address)
    Text(tr("discovery.public_manifest_review.save_this_address_in_feeds_for_future",
        "Save this address in Feeds for future RSS or Atom updates. The server sees your IP address on refresh. Future items can " +
        "change and are not covered by this collection’s checksum."))
    Text(when {
        watch.selectedSources != null -> tr("discovery.public_manifest_review.this_feed_will_be_outside_your_selected",
            "This feed will be outside your selected background sources.")
        watch.enabled -> tr("discovery.public_manifest_review.your_background_checks_include_all_feeds_chunks",
            "Your background checks include all feeds. Chunks will also contact this address automatically.")
        else -> tr("discovery.public_manifest_review.background_checks_are_off_turning_on_checks",
            "Background checks are off. Turning on checks for all feeds will include this address.")
    })
    Text(tr("discovery.public_manifest_review.subscribing_does_not_create_an_automatic_intake",
        "Subscribing does not create an automatic intake rule."))
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(modifier = place, onClick = save) { Text(tr("discovery.public_manifest_review.subscribe_to_this_address",
            "Subscribe to this address")) }
        TextButton(modifier = place, onClick = { reviewing = false }) { Text(tr("discovery.public_manifest_review.keep_one_time_preview",
            "Keep one-time preview")) }
    }
}

/** Both parsers reconstruct a canonical tracker-free magnet containing the full topic set. */
internal class SharedChanges(before: PublicShareManifest.CollectionPreview, after: PublicShareManifest.CollectionPreview) {
    private val earlier = before.associateBy { it.magnet }
    private val now = after.associateBy { it.magnet }
    val removed = before.filter { it.magnet !in now }
    val added = after.count { it.magnet !in earlier }
    val revised = after.count { entry -> earlier[entry.magnet]?.let { !sameText(it, entry) } == true }
    private fun sameText(a: PublicShareManifest.Preview, b: PublicShareManifest.Preview) =
        a.title == b.title && a.description == b.description

    fun earlierRevision(item: PublicShareManifest.Preview) = earlier[item.magnet]?.takeUnless { sameText(it, item) }
    fun isNew(item: PublicShareManifest.Preview) = item.magnet !in earlier

    fun label(item: PublicShareManifest.Preview): String {
        val old = earlier[item.magnet] ?: return tr("discovery.public_manifest_review.new_torrent_identity", "New torrent identity")
        return if (sameText(old, item)) tr("discovery.public_manifest_review.same_torrent_and_text", "Same torrent and text") else tr("discovery.public_manifest_review.same_torrent_revised_text",
            "Same torrent · revised text")
    }
}

@Composable
internal fun SharedCollectionItems(entries: PublicShareManifest.CollectionPreview, expected: String,
                                   current: () -> Boolean, baseline: PublicShareManifest.CollectionPreview? = null,
                                   review: (PublicShareManifest.Preview) -> Unit) {
    val changes = remember(baseline, entries) { baseline?.let { SharedChanges(it, entries) } }
    if (changes != null && baseline != null) {
        Text(tr("discovery.public_manifest_review.compared_with_sha_256", "Compared with SHA-256 {digest}", baseline.digest))
        Text(tr("discovery.public_manifest_review.new_revised_text_no_longer_listed",
            "New · {added}   Revised text · {revised}   No longer listed · {removedCount}",
            changes.added, changes.revised, changes.removed.size),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        Text(tr("discovery.public_manifest_review.compares_all_torrent_topics_titles_and_descriptions",
            "Compares all torrent topics, titles and descriptions. Dates and order are ignored. Items absent here may still be " +
            "available elsewhere."))
        if (changes.removed.isNotEmpty()) {
            var show by remember(changes) { mutableStateOf(false) }
            TextButton(onClick = { show = !show }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (show) tr("discovery.public_manifest_review.hide_earlier_titles", "Hide earlier titles") else tr("discovery.public_manifest_review.show_titles_no_longer_listed",
                    "Show titles no longer listed"))
            }
            if (show) for (item in changes.removed) Text(tr("discovery.public_manifest_review.earlier_item",
                "Earlier item · {itemTitle}",
                item.title))
        }
    }
    var query by remember(entries) { mutableStateOf("") }
    var filter by remember(changes) { mutableIntStateOf(0) }
    if (changes != null) {
        FilterChip(filter == 1, { filter = if (filter == 1) 0 else 1 }, { Text(tr("discovery.public_manifest_review.only_new_identities",
            "Only new identities")) })
        FilterChip(filter == 2, { filter = if (filter == 2) 0 else 2 }, { Text(tr("discovery.public_manifest_review.only_revised_text",
            "Only revised text")) })
    }
    var start by remember(entries, query, changes, filter) { mutableStateOf(0) }
    val matches = remember(entries, query, changes, filter) {
        val term = query.trim()
        entries.withIndex().filter { (_, item) ->
            if (filter == 1 && changes?.isNew(item) != true) return@filter false
            if (filter == 2 && changes?.earlierRevision(item) == null) return@filter false
            term.isEmpty() || item.title.contains(term, true) || item.description.contains(term, true) ||
                item.magnet.contains(term, true)
        }
    }
    val end = minOf(start + 5, matches.size)
    val button = Modifier.heightIn(min = 48.dp)
    if (entries.size > 1 || filter != 0) {
        ClearableTransferSearchField(query, { query = it.take(256) }, tr("discovery.public_manifest_review.search_title_description_or_hash",
            "Search title, description or hash"),
            semanticTag = "shared.collection.search")
        Text(if (matches.isEmpty()) tr("discovery.public_manifest_review.no_shared_items_match", "No shared items match.") else tr("discovery.public_manifest_review.showing_of_shared_items",
            "Showing {start}–{end} of {matchesCount} shared items",
            start + 1, end, matches.size),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
    if (start > 0) OutlinedButton(modifier = button, onClick = { start -= 5 }) { Text(tr("discovery.public_manifest_review.previous_shared_items",
        "Previous shared items")) }
    val accepted = entries.accepts(expected)
    for ((index, item) in matches.subList(start, end)) {
        key(index, item) {
            val clipboard = rememberInformationClipboard(item, sensitive = true) { accepted && current() }
            HorizontalDivider()
            Text(tr("discovery.public_manifest_review.item_of", "Item {index} of {entriesCount}", index + 1, entries.size))
            changes?.let { Text(it.label(item)) }
            Text(item.title, style = MaterialTheme.typography.titleMedium)
            if (item.description.isNotEmpty()) Text(item.description)
            changes?.earlierRevision(item)?.let { old ->
                var expanded by remember(old) { mutableStateOf(false) }
                TextButton(onClick = { expanded = !expanded }, modifier = button) {
                    Text(if (expanded) tr("discovery.public_manifest_review.hide_earlier_text", "Hide earlier text") else tr("discovery.public_manifest_review.compare_earlier_text_for_item",
                        "Compare earlier text for item {index}",
                        index + 1))
                }
                if (expanded) {
                    if (old.title != item.title) Text(tr("discovery.public_manifest_review.earlier_title",
                        "Earlier title · {oldTitle}",
                        old.title))
                    if (old.description != item.description) Text(tr("discovery.public_manifest_review.earlier_description",
                        "Earlier description · {oldDescription}",
                        old.description.ifEmpty { "(empty)" }))
                }
            }
            Text(item.magnet)
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton(modifier = place, enabled = accepted, onClick = { clipboard.copy(item.title) }) {
                    Text(tr("discovery.public_manifest_review.copy_title_for_item", "Copy title for item {index}", index + 1))
                }
                if (item.description.isNotEmpty()) OutlinedButton(modifier = place, enabled = accepted,
                    onClick = { clipboard.copy(item.description) }) {
                    Text(tr("discovery.public_manifest_review.copy_description_for_item", "Copy description for item {index}", index + 1))
                }
                OutlinedButton(modifier = place, enabled = accepted, onClick = { clipboard.copy(item.magnet) }) {
                    Text(tr("discovery.public_manifest_review.copy_magnet_for_item", "Copy magnet for item {index}", index + 1))
                }
                OutlinedButton(modifier = place, enabled = accepted, onClick = {
                    if (current()) review(item)
                }) { Text(tr("discovery.public_manifest_review.review_item_in_add", "Review item {index} in Add", index + 1)) }
            }
        }
    }
    if (end < matches.size) OutlinedButton(modifier = button, onClick = { start = end }) { Text(tr("discovery.public_manifest_review.more_shared_items",
        "More shared items")) }
}
