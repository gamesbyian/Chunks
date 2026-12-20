package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import kotlinx.coroutines.*

@Composable
internal fun DeliveryFolderPanel(sources: List<LocalWebDavDelivery.Source>, destination: WebDavDelivery.ReviewedPlace,
                                current: () -> Boolean, choose: (LocalWebDavDelivery.Source) -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    val fence = remember(sources) { LocalMutationFence.revision.snapshot() }
    var start by remember(sources) { mutableStateOf(0) }
    val shown = remember(sources, start) { sources.drop(start).take(5) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember(shown, foreground) { mutableStateOf(false) }
    var plan by remember(shown, foreground) { mutableStateOf<List<DeliveryFolderCheck.Plan>?>(null) }
    var results by remember(shown, foreground) { mutableStateOf<List<DeliveryFolderCheck.Result>?>(null) }
    val button = Modifier.heightIn(min = 48.dp)
    fun active() = current() && foreground == TransferPrivacyRuntime.lifecycleRevision &&
        LocalMutationFence.revision.isCurrent(fence)
    fun run(review: List<DeliveryFolderCheck.Plan>?) {
        if (busy || !active()) return
        busy = true
        failed = false
        results = null
        scope.launch {
            try {
                val (rows, checked) = withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext()
                    fun allowed() = job.isActive && active()
                    val folder = DeliveryFolderCheck(LocalWebDavReceiptJournal(context), destination.place.scope)
                    val members = shown.map { DeliveryFolderCheck.Member(it.scope, it.size) }
                    val rows = folder.plan(members)
                    if (review == null) rows to null else {
                        check(rows == review)
                        val byScope = shown.associateBy { it.scope }
                        rows to folder.compare(rows, ::allowed, { member ->
                            LocalWebDavDelivery.read(byScope.getValue(member.scope), ::allowed)?.sha256
                        }) { receipt ->
                            val member = byScope.getValue(receipt.source)
                            destination.owner.readback(destination, receipt.name, receipt.size, receipt.digest, receipt.etag) {
                                allowed() && LocalWebDavDelivery.matches(member)
                            }
                        }
                    }
                }
                if (active() && (review == null || checked != null)) {
                    plan = rows
                    results = checked
                } else failed = true
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failed = true
            } finally { busy = false }
        }
    }

    Text("Choose one completed file. Only eligible direct files up to 8 MiB are shown. Choosing a file does not upload it.")
    Text(destination.place.collection.toASCIIString() + " · " + destination.place.principal)
    Text("Files ${start + 1}–${start + shown.size} of ${sources.size}")
    if (start > 0) OutlinedButton({ start -= 5 }, button, enabled = !busy) { Text("Previous files") }
    val rows = plan
    val checked = results
    shown.forEachIndexed { index, source ->
        OutlinedButton({ if (!busy && active()) choose(source) }, button, enabled = !busy) {
            Text("${source.memberPath} · ${source.size} bytes")
        }
        rows?.get(index)?.let { row ->
            row.receipt?.let { Text("Saved copy · ${it.name}") }
            (checked?.get(index)?.message ?: row.reason)?.let { Text(it) }
        }
    }
    if (start + shown.size < sources.size) OutlinedButton({ start += 5 }, button, enabled = !busy) { Text("More files") }
    val feedback = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    when {
        busy -> Text("Checking files…", feedback)
        failed -> Text("Could not confirm the reviewed files. Reopen the folder to check again.", feedback)
        rows == null -> OutlinedButton({ run(null) }, button) { Text("Find saved receipts for these files") }
        else -> {
            val eligible = rows.mapNotNull { it.receipt }
            if (checked != null) Text("${checked.count { it.matched }} of ${shown.size} files matched in the last check. No files changed by Chunks.", feedback)
            if (eligible.isNotEmpty()) {
                Text("Verify Local bytes and read up to ${eligible.sumOf { it.size }} bytes from ${eligible.size} saved WebDAV copies. No uploads or replacements.")
                OutlinedButton({ run(rows) }, button) { Text("Compare these files with WebDAV") }
            }
        }
    }
}
