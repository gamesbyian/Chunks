package io.github.gamesbyian.chunks

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun TransferOutcomeReceiptCopy(
    scope: String, infoHash: String, store: TransferOutcomeStore, receipt: OutcomeReceipt, owner: DetailCopyOwner
) {
    val coroutine = rememberCoroutineScope()
    val activeOwner by rememberUpdatedState(owner)
    val activeReceipt by rememberUpdatedState(receipt)
    var reading by remember(owner.generation, receipt) { mutableStateOf(false) }
    var review by remember(owner.generation, receipt) { mutableStateOf<TransferOutcomeStore.ReviewedReceipt?>(null) }
    var notice by remember(owner.generation, receipt) { mutableStateOf<String?>(null) }
    val revision by TransferOutcomeStore.receiptRevision.collectAsState()
    val viewed = review
    LaunchedEffect(revision, viewed) {
        if (viewed != null && viewed.revision != revision) {
            review = null
            notice = "The saved receipt changed. Review it again."
        }
    }
    if (viewed != null && viewed.revision == revision) {
        val text = "Data verified: complete. " + viewed.receipt.source.label + ", " +
            outcomeTime(viewed.receipt.observedAtMillis) + "."
        val clipboard = rememberInformationClipboard(owner.generation to viewed.revision, sensitive = true) {
            activeOwner.generation == owner.generation && activeOwner.current() &&
                activeReceipt == viewed.receipt && review === viewed &&
                TransferOutcomeStore.receiptRevision.value == viewed.revision
        }
        BackHandler { review = null }
        Text("Verified data receipt", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        SelectableInformation(clipboard) { Text(text) }
        OutlinedButton(onClick = { clipboard.copy(text) }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Copy verified data receipt")
        }
        OutlinedButton(onClick = { review = null }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Close receipt review")
        }
    } else OutlinedButton(enabled = !reading, modifier = Modifier.heightIn(min = 48.dp), onClick = {
        if (reading || !owner.current()) return@OutlinedButton
        reading = true
        notice = null
        coroutine.launch {
            try {
                val prepared = withContext(Dispatchers.IO) { store.reviewReceipt(scope, infoHash, receipt) }
                if (prepared != null && activeOwner.generation == owner.generation && activeOwner.current() &&
                    activeReceipt == receipt && TransferOutcomeStore.receiptRevision.value == prepared.revision) {
                    review = prepared
                } else notice = "The saved receipt could not be confirmed."
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: RuntimeException) {
                notice = "The saved receipt is unavailable."
            } finally {
                reading = false
            }
        }
    }) { Text("Review copy of data receipt") }
    notice?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}
