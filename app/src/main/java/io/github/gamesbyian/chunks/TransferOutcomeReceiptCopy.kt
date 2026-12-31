package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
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
import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun TransferOutcomeReceiptCopy(
    scope: String, infoHash: String, store: TransferOutcomeStore, receipt: OutcomeReceipt, owner: DetailCopyOwner
) {
    OutcomeClipboardReview(receipt, owner, RECEIPT_LABELS) {
        store.reviewReceipt(scope, infoHash, receipt)?.let { saved ->
            val text = tr("common.data_verified_complete",
                "Data verified: complete. {sourceLabel}, {outcomeTime}.",
                saved.receipt.source.label, outcomeTime(saved.receipt.observedAtMillis))
            ReviewedOutcomeText(text, saved.revision)
        }
    }
}

@Composable
internal fun TransferNextStepCopy(
    scope: String, infoHash: String, store: TransferOutcomeStore, checkpoint: OutcomeCheckpoint, owner: DetailCopyOwner
) {
    OutcomeClipboardReview(checkpoint, owner, NEXT_STEP_LABELS) {
        store.reviewNextStep(scope, infoHash, checkpoint)?.let { ReviewedOutcomeText(checkpoint.nextStep, it) }
    }
}

private data class ReviewedOutcomeText(val text: String, val revision: Long)
private data class OutcomeCopyLabels(val title: String, val review: String, val copy: String, val close: String, val subject: String)

private val RECEIPT_LABELS by localized { OutcomeCopyLabels(
    tr("transfer_outcome_receipt_copy.verified_data_receipt", "Verified data receipt"), tr("transfer_outcome_receipt_copy.review_copy_of_data_receipt", "Review copy of data receipt"), tr("transfer_outcome_receipt_copy.copy_verified_data_receipt",
        "Copy verified data receipt"), tr("common.close_receipt_review",
        "Close receipt review"), tr("transfer_outcome_receipt_copy.saved_receipt",
        "saved receipt")) }
private val NEXT_STEP_LABELS by localized { OutcomeCopyLabels(
    tr("transfer_outcome_receipt_copy.private_next_step", "Private next step"), tr("transfer_outcome_receipt_copy.review_copy_of_next_step", "Review copy of next step"), tr("transfer_outcome_receipt_copy.copy_next_step", "Copy next step"), tr("transfer_outcome_receipt_copy.close_next_step_review",
        "Close next step review"), tr("transfer_outcome_receipt_copy.saved_next_step",
        "saved next step")) }

@Composable
private fun OutcomeClipboardReview(
    expected: Any, owner: DetailCopyOwner, labels: OutcomeCopyLabels, load: () -> ReviewedOutcomeText?
) {
    val coroutine = rememberCoroutineScope()
    val activeOwner by rememberUpdatedState(owner)
    val activeExpected by rememberUpdatedState(expected)
    var reading by remember(owner.generation, expected) { mutableStateOf(false) }
    var review by remember(owner.generation, expected) { mutableStateOf<ReviewedOutcomeText?>(null) }
    var notice by remember(owner.generation, expected) { mutableStateOf<String?>(null) }
    val revision by TransferOutcomeStore.receiptRevision.collectAsState()
    val viewed = review
    LaunchedEffect(revision, viewed) {
        if (viewed != null && viewed.revision != revision) {
            review = null
            notice = tr("transfer_outcome_receipt_copy.the_changed_review_it_again",
                "The {subject} changed. Review it again.",
                labels.subject)
        }
    }
    if (viewed != null && viewed.revision == revision) {
        val text = viewed.text
        val clipboard = rememberInformationClipboard(owner.generation to viewed.revision, sensitive = true) {
            activeOwner.generation == owner.generation && activeOwner.current() &&
                activeExpected == expected && review === viewed &&
                TransferOutcomeStore.receiptRevision.value == viewed.revision
        }
        PartBackHandler { review = null }
        Text(labels.title, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        SelectableInformation(clipboard) { Text(text) }
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(onClick = { clipboard.copy(text) }, modifier = place) {
                Text(labels.copy)
            }
            OutlinedButton(onClick = { review = null }, modifier = place) {
                Text(labels.close)
            }
        }
    } else OutlinedButton(enabled = !reading, modifier = Modifier.heightIn(min = 48.dp), onClick = {
        if (reading || !owner.current()) return@OutlinedButton
        reading = true
        notice = null
        coroutine.launch {
            try {
                val prepared = withContext(Dispatchers.IO) { load() }
                if (prepared != null && activeOwner.generation == owner.generation && activeOwner.current() &&
                    activeExpected == expected && TransferOutcomeStore.receiptRevision.value == prepared.revision) {
                    review = prepared
                } else notice = tr("transfer_outcome_receipt_copy.the_could_not_be_confirmed",
                    "The {subject} could not be confirmed.",
                    labels.subject)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: RuntimeException) {
                notice = tr("transfer_outcome_receipt_copy.the_is_unavailable", "The {subject} is unavailable.", labels.subject)
            } finally {
                reading = false
            }
        }
    }) { Text(labels.review) }
    notice?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}
