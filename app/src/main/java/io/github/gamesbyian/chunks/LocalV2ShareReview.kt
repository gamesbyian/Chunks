package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalVerifiedInfohashes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun LocalV2ShareReview(reviewed: LocalVerifiedInfohashes, engine: () -> LocalDetailsPort?, current: () -> Boolean) {
    val provider by rememberUpdatedState(engine)
    VerifiedV2ShareReview(reviewed, current) {
        withContext(Dispatchers.IO) { LocalV2Share.prepare(provider(), reviewed) }
    }
    VerifiedV2AddressedShare(reviewed, current) {
        withContext(Dispatchers.IO) { V2AddressedShare.read(provider(), reviewed) }
    }
}

/** A separate choice after tracker-free sharing: the same definition with its addresses, confirmed again. */
@Composable
internal fun VerifiedV2AddressedShare(reviewed: Any, current: () -> Boolean, read: suspend () -> V2AddressedShare?) =
    key(reviewed) {
        val scope = rememberCoroutineScope()
        val allowed by rememberUpdatedState(current)
        val latest by rememberUpdatedState(read)
        var shown by remember { mutableStateOf<V2AddressedShare?>(null) }
        var busy by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf("") }
        OutlinedButton(onClick = {
            if (!busy && allowed()) {
                busy = true
                scope.launch {
                    try {
                        val fresh = latest()
                        shown = fresh.takeIf { allowed() }
                        message = if (shown == null)
                            tr("local_v2_share_review.there_are_no_tracker_or_web_seed",
                                "There are no tracker or web seed addresses that can be reviewed and shared.") else ""
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        shown = null
                        message = tr("local_v2_share_review.the_definition_could_not_be_read_nothing",
                            "The definition could not be read. Nothing was shared.")
                    } finally { busy = false }
                }
            }
        }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_v2_share_review.review_sharing_with_addresses",
            "Review sharing with addresses")) }
        shown?.let { share ->
            androidx.compose.runtime.key(share) {
                SensitiveDefinitionShare(share, ADDRESSED_V2_SHARE_TAG, { latest()?.document }, null, ::offerIdentityMagnet,
                    current = { shown === share && allowed() }, busy = { busy }, setBusy = { busy = it },
                    report = { message = it })
            }
        }
        if (message.isNotEmpty()) Text(message, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }

internal const val ADDRESSED_V2_SHARE_TAG = "chunks.details.share_addressed_v2"

@Composable
internal fun VerifiedV2ShareReview(reviewed: Any, current: () -> Boolean, prepare: suspend () -> LocalV2Share?) = key(reviewed) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val allowed by rememberUpdatedState(current)
    val latestPrepare by rememberUpdatedState(prepare)
    var shown by remember { mutableStateOf<LocalV2Share?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val touch = Modifier.heightIn(min = 48.dp)
    fun check(offer: (suspend (LocalV2Share) -> String)? = null) {
        if (busy || !allowed()) return
        val prior = shown
        busy = true
        message = tr("local_v2_share_review.checking_the_definition_and_piece_layers", "Checking the definition and piece layers…")
        scope.launch {
            try {
                val fresh = latestPrepare()
                if (!allowed()) {
                    shown = null
                    message = tr("local_v2_share_review.this_transfer_is_no_longer_current_review",
                        "This transfer is no longer current. Review it again before sharing.")
                    return@launch
                }
                if (fresh == null || offer != null && (prior == null || !fresh.bytes.contentEquals(prior.bytes))) {
                    shown = null
                    message = tr("local_v2_share_review.the_exact_definition_and_piece_layers_could",
                        "The exact definition and piece layers could not be confirmed for sharing. Nothing shared.")
                } else {
                    shown = fresh
                    message = offer?.invoke(fresh).orEmpty()
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                message = tr("local_v2_share_review.android_sharing_could_not_be_confirmed_no",
                    "Android sharing could not be confirmed. No action was repeated.")
            } finally { busy = false }
        }
    }
    OutlinedButton(onClick = { check() }, enabled = !busy, modifier = touch) {
        Text(tr("local_v2_share_review.review_tracker_free_sharing", "Review tracker-free sharing"))
    }
    shown?.let { review ->
        val definition = review.preview
        Text(tr("local_v2_share_review.files_bytes",
            "{definitionName} · {fileCount} files · {sizeBytes} bytes",
            definition.name, definition.fileCount, definition.sizeBytes))
        Text(tr("local_v2_share_review.the_copy_contains_file_names_the_original",
            "The copy contains file names, the original info dictionary and verified piece layers. Tracker addresses, web seeds and " +
            "comments are left out. The receiving app controls the copy."))
        if (definition.isPrivate) Text(tr("local_v2_share_review.private_torrent_the_recipient_needs_their_own",
            "Private torrent. The recipient needs their own tracker access. Share only if your tracker permits it."))
        OutlinedButton(modifier = touch, enabled = !busy, onClick = {
            check {
                offerMetainfoShareCopy(context, it.filename, it.bytes) { allowed() }
                tr("local_v2_share_review.opened_android_sharing_for_a_tracker_free", "Opened Android sharing for a tracker-free copy.")
            }
        }) { Text(tr("common.share_copy_without_trackers", "Share copy without trackers")) }
        if (review.magnet != null) {
            var includeName by remember(review) { mutableStateOf(false) }
            Text(tr("local_v2_share_review.the_magnet_contains_the_full_info_hashes",
                "The magnet contains the full info hashes. A recipient may still need the .torrent for piece layers."))
            androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Checkbox("LocalV2ShareReview.1", checked = includeName, onCheckedChange = { includeName = it }, enabled = !busy,
                    modifier = touch.semantics { contentDescription = tr("local_v2_share_review.include_the_torrent_name_in_the_magnet",
                        "Include the torrent name in the magnet") })
                Text(tr("local_v2_share_review.include_the_torrent_name_in_the_magnet", "Include the torrent name in the magnet"))
            }
            for (copy in listOf(false, true)) {
                OutlinedButton(modifier = touch, enabled = !busy, onClick = {
                    val named = includeName
                    check {
                        val offered = offerIdentityMagnet(context, requireNotNull(it.publicMagnet(named)), copy)
                        when {
                            !offered && copy -> tr("common.could_not_copy_the_magnet", "Could not copy the magnet.")
                            !offered -> tr("common.android_sharing_could_not_be_opened_nothing",
                                "Android sharing could not be opened. Nothing was shared.")
                            copy -> tr("local_v2_share_review.copied_the_tracker_free_magnet", "Copied the tracker-free magnet.")
                            else -> tr("local_v2_share_review.opened_android_sharing_for_the_magnet",
                                "Opened Android sharing for the magnet.")
                        }
                    }
                }) { Text(if (copy) tr("common.copy_magnet_link", "Copy magnet link") else tr("common.share_magnet_link", "Share magnet link")) }
            }
        }
    }
    if (message.isNotEmpty()) Text(message, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}
