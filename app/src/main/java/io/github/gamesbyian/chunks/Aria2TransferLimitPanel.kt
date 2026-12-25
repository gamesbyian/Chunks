package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.Aria2LimitOwner
import io.github.gamesbyian.chunks.rpc.Aria2Limit
import io.github.gamesbyian.chunks.rpc.Aria2TransferLimit
import io.github.gamesbyian.chunks.rpc.Aria2TransferLimits
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun Aria2TransferLimitPanel(
    client: Aria2LimitOwner, label: String, current: () -> Boolean,
    comparison: MutableState<Map<String, Long>?>,
    submit: (Aria2TransferLimits, Aria2TransferLimit, Long) -> Unit
) {
    val scope = rememberCoroutineScope()
    val credential = remember { RemoteCredentialLock.capture() }
    val owner by rememberUpdatedState(current)
    fun valid() = RemoteCredentialLock.current(credential) && owner()
    var review by remember { mutableStateOf<Aria2TransferLimits?>(null) }
    var reading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val before = review
    if (before == null) {
        OutlinedButton(onClick = {
            if (!valid() || reading) return@OutlinedButton
            reading = true
            failed = false
            scope.launch {
                try {
                    val observed = withTimeoutOrNull(38_000) { client.transferLimits() }
                    if (valid()) {
                        review = observed
                        failed = observed == null
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    failed = true
                } finally {
                    reading = false
                }
            }
        }, enabled = !reading, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (reading) "Reading transfer limits…" else "Review transfer limits")
        }
        if (failed) Text("Could not verify this transfer and its limits. Refresh the transfer list.")
    } else {
        if (client.waiting) Text("Waiting for a slot. This edit does not request Start. The queue may advance on its own.")
        var portableDraft by remember(before) { mutableStateOf<NativeSettingsDraft?>(null) }
        PortableNativeSettingsControls(PortableNativeSettings.Client.ARIA2_TRANSFER, before,
            PortableNativeSettings.capture(before), comparison = comparison,
            reviewable = { field, value -> PortableNativeSettings.reviewable(before, field, value) },
            onReview = { portableDraft = it }) { valid() && review === before }
        Aria2TransferLimitForm(before, label, close = { comparison.value = null; review = null }, draft = portableDraft) { field, target ->
            if (valid() && review === before) {
                review = null
                submit(before, field, target)
            }
        }
    }
}

@Composable
internal fun Aria2TransferLimitForm(
    before: Aria2TransferLimits, label: String, close: () -> Unit, draft: NativeSettingsDraft? = null,
    apply: (Aria2TransferLimit, Long) -> Unit
) = key(before, draft) {
    val proposed = draft?.takeIf { PortableNativeSettings.reviewable(before, it.key, it.value) }
    var editing by remember {
        mutableStateOf(proposed?.let { candidate -> before.available.singleOrNull { it.key == candidate.key } })
    }
    var input by remember { mutableStateOf(proposed?.let { editing?.wire(it.value) }.orEmpty()) }
    var confirming by remember { mutableStateOf(proposed != null) }
    val field = editing
    val touch = Modifier.heightIn(min = 48.dp)
    Column {
        Text("This transfer on $label")
        Text("Shared daemon caps · Download ${Aria2Limit.DOWNLOAD.display(before.overallDownload)} · " +
            "Upload ${Aria2Limit.UPLOAD.display(before.overallUpload)}")
        Text("A transfer may use less than its limit. Shared caps still apply. Restarting aria2 may reset these settings.")
        if (field == null) {
            val cleanup = Aria2TransferLimit.REMOVE_SKIPPED
            if (cleanup in before.available && before[cleanup] == 1L) {
                Text("aria2 can delete skipped files on completion. Turn off removal before skipping files or starting.")
                OutlinedButton(onClick = { editing = cleanup }, modifier = touch) { Text("Review keeping skipped files") }
            }
            before.available.filterNot { it == cleanup }.forEach { choice ->
                OutlinedButton(onClick = {
                    editing = choice
                    if (choice == Aria2TransferLimit.WEB_KEEP_ALIVE) {
                        input = choice.wire(1L - before[choice])
                        confirming = true
                    }
                }, modifier = touch) {
                    Text("${choice.label} · ${choice.display(before[choice])}")
                }
            }
        } else if (field == Aria2TransferLimit.REMOVE_SKIPPED) {
            Text("Turn off removal for this paused transfer on $label? The daemon default stays unchanged. " +
                "This does not start the transfer or recover deleted files.")
            Button(onClick = { apply(field, 0L) }, modifier = touch) { Text("Keep skipped files") }
        } else {
            val target = field.parse(input)?.takeIf { it in field.range && it != before[field] }
            if (confirming && target != null) {
                Text("${field.label} · ${field.display(before[field])} → ${field.display(target)}")
                if (field == Aria2TransferLimit.SEED_RATIO || field == Aria2TransferLimit.SEED_TIME) {
                    val other = if (field == Aria2TransferLimit.SEED_RATIO) Aria2TransferLimit.SEED_TIME else Aria2TransferLimit.SEED_RATIO
                    if (other in before.available) Text("${other.label} stays at ${other.display(before[other])}.")
                    else Text("No seed time reported. Without a ratio limit this transfer may seed indefinitely.")
                    Text("Seeding ends when either limit is met. The transfer stays paused until started.")
                } else if (field == Aria2TransferLimit.STOP_TIMEOUT)
                    Text("After Start, aria2 can end this transfer with an error if its download speed stays at zero this long. Zero disables the timeout.")
                else if (field == Aria2TransferLimit.WEB_SELECTOR) Aria2RangeExplanation()
                else if (field.webConnections) {
                    Text("After Start, aria2 may request several HTTP ranges at once. More connections can increase the web server's load. " +
                        "A range smaller than twice the minimum split size stays together.")
                    before.available.filter { it.webConnections && it != field }.forEach { other ->
                        Text("${other.label} stays at ${other.display(before[other])}.")
                    }
                } else if (field == Aria2TransferLimit.WEB_KEEP_ALIVE)
                    Text("After Start, keep-alive allows aria2 to reuse HTTP connections to web seeds. Turning it off requests a new connection each time.")
                else if (field == Aria2TransferLimit.WEB_LOW_SPEED)
                    Text("After Start, aria2 can close a web seed connection at or below this speed. The torrent may wait for peers. Zero disables the threshold.")
                else if (field == Aria2TransferLimit.WEB_NOT_FOUND)
                    Text("Missing file responses before any data arrives can end the whole torrent with error 4. " +
                        "A limit of one can do this after a single HTTP 404. Zero disables this limit.")
                else if (field.webSeed) Text("This affects HTTP and HTTPS web seed requests after Start. " +
                    "A positive retry delay allows another attempt after HTTP 503. Zero attempts means unlimited retries. " +
                    "Exhausting web seed attempts can leave the torrent waiting for peers.")
                else if (field == Aria2TransferLimit.PEER_SPEED)
                    Text("Below this speed aria2 may seek more peers for this transfer. Zero disables this threshold.")
                else Text("Chunks will request only this limit for this transfer. Shared caps still apply.")
                Button(onClick = { apply(field, target) }, modifier = touch) { Text("Apply transfer limit") }
            } else if (field == Aria2TransferLimit.WEB_SELECTOR) {
                Aria2RangeChoices(before[field]) { input = field.wire(it); confirming = true }
            } else {
                val units = if (field == Aria2TransferLimit.PEERS) "peers" else "bytes/s"
                OutlinedTextField(value = input, onValueChange = { value ->
                    val text = if (field == Aria2TransferLimit.SEED_RATIO) value.replace(',', '.') else value
                    if (text.length <= 10 && text.all { it in '0'..'9' ||
                        (field == Aria2TransferLimit.SEED_RATIO && it == '.') }) input = text
                }, label = { Text(field.label) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = if (field == Aria2TransferLimit.SEED_RATIO) KeyboardType.Decimal else KeyboardType.Number))
                Text(when (field) {
                    Aria2TransferLimit.SEED_RATIO -> "Enter 0 to 1000 with up to two decimals. Zero removes the ratio limit."
                    Aria2TransferLimit.SEED_TIME -> "Enter 0 to 525,600 minutes. Zero stops seeding after completion."
                    Aria2TransferLimit.STOP_TIMEOUT -> "Enter 0 to 604,800 seconds. Zero disables the timeout."
                    Aria2TransferLimit.WEB_SPLIT, Aria2TransferLimit.WEB_HOST -> "Enter 1 to 16 connections."
                    Aria2TransferLimit.WEB_MIN_SPLIT -> "Enter 1,048,576 to 1,073,741,824 bytes."
                    Aria2TransferLimit.WEB_LOW_SPEED -> "Enter 0 to 2,147,483,647 bytes/s. Zero disables this threshold."
                    Aria2TransferLimit.WEB_NOT_FOUND -> "Enter 1 to 1,000 missing file responses or 0 to disable."
                    Aria2TransferLimit.WEB_TRIES -> "Enter 0 to 1000 attempts. Zero is unlimited."
                    Aria2TransferLimit.WEB_RETRY -> "Enter 0 to 600 seconds. Zero disables retries after HTTP 503."
                    Aria2TransferLimit.WEB_CONNECT, Aria2TransferLimit.WEB_TIMEOUT,
                    Aria2TransferLimit.TRACKER_CONNECT, Aria2TransferLimit.TRACKER_TIMEOUT -> "Enter 1 to 600 seconds."
                    Aria2TransferLimit.PEER_SPEED -> "Enter 0 to ${field.maximum} bytes/s."
                    else -> "Enter 1 to ${field.maximum} $units or 0 for unlimited on this transfer."
                })
                Button(onClick = { confirming = true }, enabled = target != null, modifier = touch) {
                    Text("Review transfer limit")
                }
            }
        }
        TextButton(onClick = close, modifier = touch) { Text("Close transfer limits") }
    }
}
