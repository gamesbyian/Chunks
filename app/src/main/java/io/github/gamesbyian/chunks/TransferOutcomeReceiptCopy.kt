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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun TransferOutcomeReceiptCopy(
    scope: String, infoHash: String, store: TransferOutcomeStore, receipt: OutcomeReceipt, owner: DetailCopyOwner
) {
    OutcomeClipboardReview(receipt, owner, RECEIPT_LABELS) {
        store.reviewReceipt(scope, infoHash, receipt)?.let { saved ->
            val text = "Data verified: complete. " + saved.receipt.source.label + ", " +
                outcomeTime(saved.receipt.observedAtMillis) + "."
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

@Composable
internal fun TaskCheckpointEvidenceCopy(task: TransferTaskCheckpoint, store: TransferOutcomeStore, owner: DetailCopyOwner) {
    OutcomeClipboardReview(task, owner, TASK_LABELS, TransferOutcomeStore.taskReceiptRevision) {
        store.reviewTask(task)?.let { ReviewedOutcomeText(taskEvidenceReport(task), it) }
    }
}

internal fun taskEvidenceReport(task: TransferTaskCheckpoint): String = buildList {
    val verified = task.members.mapNotNull { it.dataReceipt }
    add("Data checks saved: ${verified.size} of ${task.members.size}.")
    verified.forEach { add("${it.source.label} · ${outcomeTime(it.observedAtMillis)}") }
    add(task.goalMarkedAtMillis?.let { "Goal marked done by you on ${outcomeTime(it)}." } ?: "Goal awaiting your confirmation.")
}.joinToString("\n")

private data class ReviewedOutcomeText(val text: String, val revision: Long)
private data class OutcomeCopyLabels(val title: String, val review: String, val copy: String, val close: String, val subject: String)

private val RECEIPT_LABELS = OutcomeCopyLabels(
    "Verified data receipt", "Review copy of data receipt", "Copy verified data receipt", "Close receipt review", "saved receipt")
private val NEXT_STEP_LABELS = OutcomeCopyLabels(
    "Private next step", "Review copy of next step", "Copy next step", "Close next step review", "saved next step")
private val TASK_LABELS = OutcomeCopyLabels(
    "Task evidence", "Review copy of task evidence", "Copy task evidence", "Close evidence review", "saved task evidence")

@Composable
private fun OutcomeClipboardReview(
    expected: Any, owner: DetailCopyOwner, labels: OutcomeCopyLabels,
    revisions: StateFlow<Long> = TransferOutcomeStore.receiptRevision, load: () -> ReviewedOutcomeText?
) {
    val coroutine = rememberCoroutineScope()
    val activeOwner by rememberUpdatedState(owner)
    val activeExpected by rememberUpdatedState(expected)
    var reading by remember(owner.generation, expected) { mutableStateOf(false) }
    var review by remember(owner.generation, expected) { mutableStateOf<ReviewedOutcomeText?>(null) }
    var notice by remember(owner.generation, expected) { mutableStateOf<String?>(null) }
    val revision by revisions.collectAsState()
    val viewed = review
    LaunchedEffect(revision, viewed) {
        if (viewed != null && viewed.revision != revision) {
            review = null
            notice = "The ${labels.subject} changed. Review it again."
        }
    }
    if (viewed != null && viewed.revision == revision) {
        val text = viewed.text
        val clipboard = rememberInformationClipboard(owner.generation to viewed.revision, sensitive = true) {
            activeOwner.generation == owner.generation && activeOwner.current() &&
                activeExpected == expected && review === viewed &&
                revisions.value == viewed.revision
        }
        BackHandler { review = null }
        Text(labels.title, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        SelectableInformation(clipboard) { Text(text) }
        OutlinedButton(onClick = { clipboard.copy(text) }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(labels.copy)
        }
        OutlinedButton(onClick = { review = null }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(labels.close)
        }
    } else OutlinedButton(enabled = !reading, modifier = Modifier.heightIn(min = 48.dp), onClick = {
        if (reading || !owner.current()) return@OutlinedButton
        reading = true
        notice = null
        coroutine.launch {
            try {
                val prepared = withContext(Dispatchers.IO) { load() }
                if (prepared != null && activeOwner.generation == owner.generation && activeOwner.current() &&
                    activeExpected == expected && revisions.value == prepared.revision) {
                    review = prepared
                } else notice = "The ${labels.subject} could not be confirmed."
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: RuntimeException) {
                notice = "The ${labels.subject} is unavailable."
            } finally {
                reading = false
            }
        }
    }) { Text(labels.review) }
    notice?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}
