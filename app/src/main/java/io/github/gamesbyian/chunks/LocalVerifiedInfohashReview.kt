package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
                        if (result == null) status = "Full infohashes are unavailable for this registration."
                    }
                } finally {
                    reading = false
                }
            }
        }, enabled = !reading && allowed(), modifier = action) {
            Text(if (reading) "Checking full infohashes…" else "Check full infohashes")
        }
        status?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        val reviewed = observed
        if (reviewed != null && allowed()) {
            val current = { allowed() && observed === reviewed }
            val clipboard = rememberInformationClipboard(owner.generation to reviewed, sensitive = true, authorized = current)
            val digests = listOfNotNull(reviewed.identity.v1?.let { "v1" to it }, reviewed.identity.v2?.let { "v2" to it })
            SelectableInformation(clipboard) {
                Column {
                    digests.forEach { (version, hash) -> Text("$version infohash · $hash") }
                }
            }
            if (reviewed.identity.v2 != null && reviewedRegistration != null) {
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
                                        status = "The registration changed. Check its full infohashes again."
                                    }
                                }
                            } finally {
                                reading = false
                            }
                        }
                    }
                }, enabled = !reading, modifier = action) { Text("Copy $version infohash") }
            }
        }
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
    if (!receipt.ticket.kind.localQueueReadback) return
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
    }) { Text(if (checking) "Checking transfer…" else if (receipt.ticket.kind == ProtocolOperationKind.START)
        "Check transfer without starting" else "Check transfer without changing queue") }
    if (failed) Text("Could not confirm this registration. Refresh Transfers and check again.",
        Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}
