package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.media.inspection.ByteArrayMediaByteSource
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import io.github.gamesbyian.chunks.media.ui.MediaTechnicalDetails
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.storage.sha256
import kotlinx.coroutines.*

internal fun verifiedMediaSnapshot(record: LocalWebDavReceiptJournal.Pending, current: () -> Boolean,
                                   fetch: () -> ByteArray?): MediaByteSource? {
    if (record.size !in 1..8388608L || !current()) return null
    val bytes = fetch() ?: return null
    if (bytes.size.toLong() != record.size || !current() || sha256(bytes) != record.digest || !current()) return null
    return ByteArrayMediaByteSource(bytes)
}

/** One read from a verified delivery. Neither the parser nor the frame decoder can open a network source. */
@Composable
internal fun DeliveryMediaReview(source: LocalWebDavDelivery.Source, record: LocalWebDavReceiptJournal.Pending,
                                 place: String, traffic: WebTraffic, enabled: Boolean, current: () -> Boolean,
                                 consume: () -> String = { "" }, fetch: (String, () -> Boolean) -> ByteArray?) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val visibility = TransferPrivacyRuntime.visibilityRevision
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    val route = remember(source, record, place) { traffic.lease() }
    val fence = remember(source, record, place) { LocalMutationFence.revision.snapshot() }
    val owner by rememberUpdatedState(current)
    var open by remember(source, record, place, visibility, foreground) { mutableStateOf(false) }
    fun authorized() = owner() && lifecycle.currentState == Lifecycle.State.RESUMED && route.current() &&
        visibility == TransferPrivacyRuntime.visibilityRevision && foreground == TransferPrivacyRuntime.lifecycleRevision &&
        LocalMutationFence.revision.isCurrent(fence)
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton({ if (enabled && authorized()) open = true }, button, enabled = enabled) {
        Text("Inspect media in ${record.name}…")
    }
    if (!open) return
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf<MediaByteSource?>(null) }
    var started by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    fun active() = open && authorized() && scope.coroutineContext[Job]?.isActive == true
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) open = false
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    AlertDialog(onDismissRequest = { open = false }, title = { Text("Inspect delivered copy") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("$place\n${record.name} · ${record.size} bytes\nFrom ${source.memberPath}")
                val checked = snapshot
                when {
                    !active() || failed -> Text("Could not confirm access or exact contents. Close and review the delivery again.")
                    checked != null -> {
                        Text("SHA-256 matched the receipt. Inspection and preview use this snapshot. The remote file may change later.")
                        MediaTechnicalDetails(source.name, { checked }, copyOwner = DetailCopyOwner(record, current = ::active),
                            readAllowed = ::active, relativePathForNaming = source.memberPath)
                    }
                    started -> Text("Reading and verifying the copy…")
                    else -> {
                        Text("Read the full ${record.size} bytes using this sign-in. Mobile data charges may apply. " +
                            "Keep the bytes in memory for this review only. No file is published or changed.")
                        OutlinedButton({
                            if (!active() || started || !enabled) return@OutlinedButton
                            started = true
                            val secret = consume()
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    val job = currentCoroutineContext()
                                    fun allowed() = job.isActive && active()
                                    try {
                                        verifiedMediaSnapshot(record, ::allowed) { fetch(secret, ::allowed) }
                                    } catch (cancel: CancellationException) { throw cancel }
                                    catch (_: Exception) { null }
                                }
                                if (active()) {
                                    snapshot = result
                                    failed = result == null
                                }
                            }
                        }, button) { Text("Read and verify once") }
                    }
                }
            }
        }, confirmButton = { OutlinedButton({ open = false }, button) { Text("Close") } })
}
