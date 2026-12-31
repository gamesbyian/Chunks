package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalVerifiedInfohashes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun LocalVerifiedInfohashReview(
    infoHash: String, owner: DetailCopyOwner, engine: () -> LocalDetailsPort?,
    reviewedRegistration: io.github.gamesbyian.chunks.model.UnifiedTransferObservation? = null
) = key(owner.generation, reviewedRegistration?.key, reviewedRegistration?.localRegistration) {
        val scope = rememberCoroutineScope()
        val provider by rememberUpdatedState(engine)
        val allowed by rememberUpdatedState(owner.current)
        fun read(port: LocalDetailsPort?): LocalVerifiedInfohashes? {
            val expected = reviewedRegistration ?: return port?.verifiedInfohashes(infoHash)
            if (expected.key.infoHash != infoHash || expected.localRegistration.isNullOrBlank()) return null
            return port?.verifiedInfohashes(expected.key.identity.legacyLocator())?.takeIf {
                it.identity == expected.key.identity && it.nativeRegistration == expected.localRegistration
            }
        }
        var reading by remember { mutableStateOf(false) }
        var observed by remember { mutableStateOf<LocalVerifiedInfohashes?>(null) }
        var status by remember { mutableStateOf<String?>(null) }
        val action = Modifier.heightIn(min = 48.dp)
        OutlinedButton(onClick = {
            if (reading || !allowed()) return@OutlinedButton
            reading = true
            observed = null
            status = null
            scope.launch {
                try {
                    val result = withContext(Dispatchers.IO) { read(provider()) }
                    if (allowed()) {
                        observed = result
                        if (result == null) status = tr("local_verified_infohash_review.full_infohashes_are_unavailable_for_this_registration",
                            "Full infohashes are unavailable for this registration.")
                    }
                } finally {
                    reading = false
                }
            }
        }, enabled = !reading && allowed(), modifier = action) {
            Text(if (reading) tr("local_verified_infohash_review.checking_full_infohashes", "Checking full infohashes…") else tr("local_verified_infohash_review.check_full_infohashes",
                "Check full infohashes"))
        }
        status?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        val reviewed = observed
        if (reviewed != null && allowed()) {
            val current = { allowed() && observed === reviewed }
            val clipboard = rememberInformationClipboard(owner.generation to reviewed, sensitive = true, authorized = current)
            val digests = listOfNotNull(reviewed.identity.v1?.let { "v1" to it }, reviewed.identity.v2?.let { "v2" to it })
            SelectableInformation(clipboard) {
                Column {
                    digests.forEach { (version, hash) -> Text(tr("local_verified_infohash_review.infohash",
                        "{version} infohash · {hash}",
                        version, hash)) }
                }
            }
            OutlinedButton(onClick = {
                if (reading || !current()) return@OutlinedButton
                reading = true
                status = null
                scope.launch {
                    try {
                        val result = withContext(Dispatchers.IO) {
                            val port = provider()
                            if (read(port) != reviewed) null else port?.recoveryRecord(reviewed)
                        }
                        if (current()) status = result?.report()
                            ?: tr("local_verified_infohash_review.no_matching_saved_recovery_record_could_be",
                                "No matching saved recovery record could be confirmed. Nothing was changed.")
                    } finally { reading = false }
                }
            }, enabled = !reading, modifier = action) { Text(tr("local_verified_infohash_review.check_saved_recovery_record",
                "Check saved recovery record")) }
            LocalWantedMagnetReview(reviewed, { provider() }) { current() && !reading }
            if (reviewed.identity.v2 != null && reviewedRegistration != null) {
                if (reviewed.identity.v1 != null &&
                    reviewedRegistration.key.environment == io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL) {
                    EarlierLocalAliasReview(reviewed, { current() && !reading }, { read(provider()) }) { store, candidate, active ->
                        provider()?.copyEarlierAlias(store, candidate, active)
                    }
                }
                LocalV2ShareReview(reviewed, { provider() }, { current() && !reading })
            }
            digests.forEach { (version, hash) ->
                OutlinedButton(onClick = {
                    if (!reading && current()) {
                        reading = true
                        scope.launch {
                            try {
                                val latest = withContext(Dispatchers.IO) { read(provider()) }
                                if (current()) {
                                    if (latest == reviewed) clipboard.copy(hash)
                                    else {
                                        observed = null
                                        status = tr("local_verified_infohash_review.the_registration_changed_check_its_full_infohashes",
                                            "The registration changed. Check its full infohashes again.")
                                    }
                                }
                            } finally {
                                reading = false
                            }
                        }
                    }
                }, enabled = !reading, modifier = action) { Text(tr("local_verified_infohash_review.copy_infohash",
                    "Copy {version} infohash",
                    version)) }
            }
        }
    }

/** Private to this verified Local review. No lookup while scrolling or loading the transfer list. */
@Composable
private fun EarlierLocalAliasReview(
    reviewed: LocalVerifiedInfohashes,
    allowed: () -> Boolean,
    observe: () -> LocalVerifiedInfohashes?,
    copy: (TransferAliasStore, TransferAliasStore.EarlierAlias, () -> Boolean) -> Boolean?
) = key(reviewed) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val store = remember(context) { TransferAliasStore(context) }
    val scope = rememberCoroutineScope()
    val current by rememberUpdatedState(allowed)
    val latest by rememberUpdatedState(observe)
    val apply by rememberUpdatedState(copy)
    var choice by remember { mutableStateOf<TransferAliasStore.EarlierAlias?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val touch = Modifier.heightIn(min = 48.dp)

    fun check(candidate: TransferAliasStore.EarlierAlias?) {
        if (busy || !current()) return
        busy = true
        message = ""
        choice = null
        scope.launch {
            try {
                if (candidate == null) {
                    val observed = withContext(Dispatchers.IO) {
                        latest()?.takeIf { it == reviewed && isActive && current() }?.let { proof ->
                            proof to store.earlierAlias(proof)
                        }
                    }
                    if (!current()) return@launch
                    choice = observed?.second
                    if (observed == null) message = tr("local_verified_infohash_review.the_transfer_changed_check_its_full_infohashes",
                        "The transfer changed. Check its full infohashes again.")
                    else if (choice == null) message = tr("local_verified_infohash_review.no_earlier_name_is_available_to_copy",
                        "No earlier name is available to copy. Existing names are kept.")
                } else {
                    val copied = withContext(Dispatchers.IO) { apply(store, candidate) { isActive && current() } }
                    if (!current()) return@launch
                    message = when (copied) {
                        true -> tr("local_verified_infohash_review.copied_the_display_name_the_earlier_name",
                            "Copied the display name. The earlier name was kept.")
                        false -> tr("local_verified_infohash_review.the_copy_could_not_be_confirmed_check",
                            "The copy could not be confirmed. Check both names before trying again.")
                        null -> tr("local_verified_infohash_review.the_transfer_changed_check_its_full_infohashes",
                            "The transfer changed. Check its full infohashes again.")
                    }
                }
            } finally { busy = false }
        }
    }

    val candidate = choice
    if (candidate == null) {
        OutlinedButton(onClick = { check(null) }, enabled = !busy, modifier = touch) {
            Text(tr("local_verified_infohash_review.review_earlier_local_display_name", "Review earlier Local display name"))
        }
    } else {
        Text(tr("local_verified_infohash_review.earlier_name_saved_for_this_v1_hash",
            "Earlier name saved for this v1 hash: {candidateLabel}",
            candidate.label))
        Text(tr("local_verified_infohash_review.it_may_belong_to_an_earlier_registration",
            "It may belong to an earlier registration. Copy it to this hybrid transfer only if you recognize it. The earlier record " +
            "and files stay unchanged."))
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(onClick = { check(candidate) }, enabled = !busy, modifier = place) {
                Text(tr("local_verified_infohash_review.copy_name_to_this_hybrid_transfer", "Copy name to this hybrid transfer"))
            }
            OutlinedButton(onClick = { choice = null }, enabled = !busy, modifier = place) { Text(tr("common.cancel", "Cancel")) }
        }
    }
    if (message.isNotEmpty()) Text(message, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
internal fun LocalStartReceiptReview(
    selected: io.github.gamesbyian.chunks.model.UnifiedTransferKey,
    registration: String?,
    engine: io.github.gamesbyian.chunks.engine.LocalTorrentEngine,
    detail: DetailCopyOwner,
    current: Boolean
) {
    val owner = ProtocolOperationReceipts.owner
    val receipt = owner.receipt(ProtocolOperationReceiptOwner.Key(selected.environment.value, selected.storedIdentity()))
        ?: return
    if (!receipt.ticket.kind.checkedInLocalDetails) return
    Text(receipt.description(), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    if (!receipt.canReconcile || registration.isNullOrBlank()) return
    val scope = rememberCoroutineScope()
    val allowed by rememberUpdatedState { current && detail.current() && LocalEngineHolder.current() === engine }
    var checking by remember(receipt.ticket, registration) { mutableStateOf(false) }
    var failed by remember(receipt.ticket, registration) { mutableStateOf(false) }
    OutlinedButton(enabled = current && !checking, modifier = Modifier.heightIn(min = 48.dp), onClick = {
        if (checking || !allowed()) return@OutlinedButton
        checking = true
        scope.launch {
            try {
                failed = !withContext(Dispatchers.IO) {
                    checkLocalStartReceipt(owner, receipt.ticket, selected, registration, engine, allowed)
                }
            } finally {
                checking = false
            }
        }
    }) { Text(if (checking) tr("local_verified_infohash_review.checking_transfer", "Checking transfer…") else if (receipt.ticket.kind == ProtocolOperationKind.START)
        tr("local_verified_infohash_review.check_transfer_without_starting", "Check transfer without starting") else if (receipt.ticket.kind == ProtocolOperationKind.FILE_PRIORITIES)
        tr("local_verified_infohash_review.check_transfer_without_changing_files", "Check transfer without changing files") else if (receipt.ticket.kind == ProtocolOperationKind.FULL_REMOVE_JOB)
        tr("local_verified_infohash_review.check_transfer_without_removing_it", "Check transfer without removing it") else tr("local_verified_infohash_review.check_transfer_without_changing_queue",
            "Check transfer without changing queue")) }
    if (failed) Text(tr("local_verified_infohash_review.could_not_confirm_this_registration_refresh_transfers",
        "Could not confirm this registration. Refresh Transfers and check again."),
        Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}
