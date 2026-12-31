package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.SelectableInformation
import io.github.gamesbyian.chunks.rememberInformationClipboard
import io.github.gamesbyian.chunks.create.HostedAtom.Check
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun HostedAtomPanel(enabled: Boolean, revision: AtomDelivery.ReviewedRevision,
                             snapshotName: String? = null, current: () -> Boolean) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val authorized by rememberUpdatedState(current)
    var address by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    var matched by remember(revision) { mutableStateOf<Triple<String, Check, String?>?>(null) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    val input = address
    val candidate = if (snapshotName == null) input else publicSnapshotAddress(input, snapshotName)
    if (snapshotName != null) Text(tr("create.hosted_atom_panel.if_this_file_is_already_public_enter",
        "If this file is already public, enter its public HTTPS folder without tokens or sign-in. The host sees your IP address and " +
        "snapshot filename. Chunks checks the file once without your WebDAV credentials."))
    else Text(tr("create.hosted_atom_panel.already_hosting_this_atom_export_enter_a",
        "Already hosting this Atom export? Enter a public HTTPS file URL you control, without tokens or sign-in. The host sees your " +
        "IP address. Chunks downloads the file once and compares it on this device."))
    OutlinedTextField(address, { address = it.take(4097); matched = null }, singleLine = true,
        label = { Text(if (snapshotName == null) tr("create.hosted_atom_panel.public_atom_url", "Public Atom URL") else tr("create.hosted_atom_panel.public_https_folder",
            "Public HTTPS folder")) }, enabled = enabled && !checking, modifier = Modifier.fillMaxWidth())
    if (snapshotName != null && address.isNotEmpty()) Text(candidate ?: tr("create.hosted_atom_panel.check_the_public_folder_url_and_remove",
        "Check the public folder URL and remove any query or fragment."))
    OutlinedButton(onClick = {
        if (checking || address != input || !authorized()) return@OutlinedButton
        val target = candidate ?: return@OutlinedButton
        checking = true
        matched = null
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext()
                    fun active() = job.isActive && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                        authorized() && address == input
                    val expected = revision.currentPayload() ?: return@withContext Triple(target, Check.Unconfirmed, null)
                    val check = HostedAtom().inspect(target, expected.bytes, ::active)
                    Triple(target, check, expected.digest.takeIf { check == Check.Exact })
                }
                if (address == input && authorized() && lifecycle.currentState == Lifecycle.State.RESUMED)
                    matched = result
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (address == input) matched = Triple(target, Check.Unconfirmed, null)
            } finally { checking = false }
        }
    }, enabled = enabled && !checking && !candidate.isNullOrBlank(), modifier = button) {
        Text(if (checking) tr("create.hosted_atom_panel.checking_hosted_feed", "Checking hosted feed…") else tr("create.hosted_atom_panel.check_hosted_atom_feed", "Check hosted Atom feed"))
    }
    val observed = remember(matched) { matched?.third?.let { it to java.time.Instant.now() } }
    if (candidate != null) key(revision) {
        AtomMatchControls(candidate, { revision.currentPayload()?.digest }, enabled && !checking,
            observed?.takeIf { matched?.first == candidate }) {
            authorized() && address == input && lifecycle.currentState == Lifecycle.State.RESUMED
        }
    }
    matched?.takeIf { it.first == candidate }?.let { outcome ->
        val (verified, check, digest) = outcome
        val message = when (check) {
            Check.Exact -> tr("create.hosted_atom_panel.the_public_file_matched_this_selection_at",
                "The public file matched this selection at last check. Seeding is unverified.")
            Check.Unconfirmed -> tr("create.hosted_atom_panel.could_not_confirm_the_public_file_check",
                "Could not confirm the public file. Check the URL and access before retrying.")
            Check.Different -> tr("create.hosted_atom_panel.the_public_file_differs_could_not_compare",
                "The public file differs. Could not compare all entries. Upload the unchanged export.")
            is Check.Changes -> tr("create.hosted_atom_panel.the_public_file_differs_comparing_complete_chunks",
                "The public file differs. Comparing complete Chunks entries, {missingCount} selected torrents are missing, " +
                "{additionalCount} are extra and {revisedCount} have a different title, description or date. Entry order can also " +
                "differ.",
                check.missing.size, check.additional.size, check.revised.size)
        }
        Text(message, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (check is Check.Changes) {
            val rows = remember(check) {
                buildList {
                    check.missing.forEach { add(it to tr("create.hosted_atom_panel.missing_from_public_feed", "Missing from public feed")) }
                    check.additional.forEach { add(it to tr("create.hosted_atom_panel.only_on_public_feed", "Only on public feed")) }
                    check.revised.forEach { (id, fields) ->
                        add(id to (tr("create.hosted_atom_panel.same_torrent_different",
                            "Same torrent · different {fields}",
                            fields.joinToString())))
                    }
                    check.details.forEach { (id, item) ->
                        if (id !in check.revised && item.selected != null && item.published != null)
                            add(id to tr("create.hosted_atom_panel.same_torrent_and_text_different_position",
                                "Same torrent and text · different position"))
                    }
                }
            }
            if (rows.isNotEmpty()) {
                var index by remember(outcome) { mutableIntStateOf(0) }
                val (id, status) = rows[index]
                val copy = rememberInformationClipboard(id, sensitive = true) {
                    authorized() && matched === outcome && address == input && rows[index].first == id &&
                        lifecycle.currentState == Lifecycle.State.RESUMED
                }
                Text(tr("create.hosted_atom_panel.difference_of",
                    "Difference {index} of {rowsCount} · {status}",
                    index + 1, rows.size, status))
                val detail = check.details.getValue(id)
                detail.chronology()?.let { Text(it) }
                SelectableInformation(copy) { Text(id) }
                detail.selected?.let { ComparedListing(tr("common.selected", "Selected"), it, copy) }
                detail.published?.let { ComparedListing(tr("create.hosted_atom_panel.public_feed", "Public feed"), it, copy) }
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton({ copy.copy(id) }, place, enabled = enabled && !checking) { Text(tr("create.hosted_atom_panel.copy_share_id",
                        "Copy share ID")) }
                    if (index > 0) OutlinedButton({ index = (index - 1).coerceAtLeast(0) }, place) { Text(tr("create.hosted_atom_panel.previous_difference",
                        "Previous difference")) }
                    if (index < rows.lastIndex) OutlinedButton({ index = (index + 1).coerceAtMost(rows.lastIndex) }, place) { Text(tr("create.hosted_atom_panel.next_difference",
                        "Next difference")) }
                }
            }
        }
        if (check == Check.Exact && digest != null) {
            val stillChecked: () -> Boolean = {
                authorized() && matched === outcome && address == input
            }
            val clipboard = rememberInformationClipboard(verified, sensitive = true) { stillChecked() }
            OutlinedButton(onClick = { clipboard.copy(verified) }, enabled = enabled, modifier = button) {
                Text(tr("create.hosted_atom_panel.copy_checked_feed_url", "Copy checked feed URL"))
            }
            Text(tr("common.collection_sha_256", "Collection SHA-256 · {digest}", digest))
            OutlinedButton(onClick = { clipboard.copy(digest) }, enabled = enabled, modifier = button) {
                Text(tr("common.copy_collection_sha_256", "Copy collection SHA-256"))
            }
            if (enabled) CheckedLinkQr(verified, "feed", stillChecked)
        }
    }
}

@Composable
private fun ComparedListing(label: String, listing: HostedAtom.Listing,
                            clipboard: io.github.gamesbyian.chunks.InformationClipboard) {
    Text(tr("create.hosted_atom_panel.position", "{label} · position {position}", label, listing.position))
    SelectableInformation(clipboard) { Text(listing.date.toString()) }
    SelectableInformation(clipboard) { Text(listing.title) }
    if (listing.description.isEmpty()) Text(tr("create.hosted_atom_panel.no_description", "No description"))
    else SelectableInformation(clipboard) { Text(listing.description) }
}
