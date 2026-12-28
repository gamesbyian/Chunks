package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun RTorrentJobSettings(
    remote: RTorrentRemote, job: RemoteTransfer, permitted: Boolean,
    acquire: () -> Boolean, settle: () -> Unit
) {
    if (job.started || job.metadataPending == true || job.completedBytes !in 0L until job.sizeBytes) return
    val policy = TransferPrivacyPolicyStore.revision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val ticket = RemoteCredentialLock.capture()
    val allowed by rememberUpdatedState(permitted)
    key(remote, job, policy, ticket) {
        val scope = rememberCoroutineScope()
        val editor = remember { RTorrentTransferEditor(remote, job) }
        var busy by remember { mutableStateOf(false) }
        var limits by remember { mutableStateOf<RTorrentTransferLimits?>(null) }
        var message by remember(TransferPrivacyRuntime.visibilityRevision) { mutableStateOf("") }
        val comparison = rememberSettingsComparison(editor, "rtorrent-transfer")
        fun owned() = policy == TransferPrivacyPolicyStore.revision &&
            lifecycle == TransferPrivacyRuntime.lifecycleRevision && RemoteCredentialLock.current(ticket)
        fun available() = allowed && owned() && !busy
        Column {
            OutlinedButton(enabled = available(), onClick = {
                if (!available()) return@OutlinedButton
                message = ""
                if (limits != null) {
                    limits = null
                    return@OutlinedButton
                }
                busy = true
                scope.launch {
                    try {
                        val fresh = withTimeoutOrNull(30_000) { editor.read() }
                        if (owned() && allowed) {
                            limits = fresh
                            if (fresh == null) message = "Check that this transfer is stopped and either closed or fully checked on rTorrent 0.9.8 or 0.16.17."
                        }
                    } finally { busy = false }
                }
            }) { Text(when {
                busy -> "Checking transfer limits…"
                limits != null -> "Hide peer and slot limits"
                else -> "Review peer and slot limits"
            }) }
            if (message.isNotEmpty()) Text(message)
            val before = limits ?: return@Column
            fun current() = available() && limits === before
            if (!before.open) Text("Closed transfer · progress may be rounded until rTorrent opens the files again.")
            Text("These limits apply to this download only. Seeding or reloading may replace them with client defaults.")
            RTorrentLimitDraft(before, lifecycle, comparison, { current() }) { field, value ->
                if (current() && acquire()) {
                    // Acquiring the exclusive session marks the main inventory stale until settlement.
                    limits = null
                    busy = true
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            val result = withTimeoutOrNull(60_000) {
                                withContext(RemoteWriteOwnerFence { owned() }) { editor.edit.apply(before, field, value) }
                            }
                            message = when (result) {
                                is SettingEditOutcome.Verified -> "Verified ${field.label.lowercase()} at $value."
                                is SettingEditOutcome.Unchanged -> "Already set."
                                is SettingEditOutcome.ChangedSinceReview, is SettingEditOutcome.Refused ->
                                    "Nothing sent. Read the current limits again."
                                else -> "Change unconfirmed. Read the limits again before retrying."
                            }
                        } finally {
                            busy = false
                            settle()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RTorrentLimitDraft(
    before: RTorrentTransferLimits, lifecycle: Int, comparison: MutableState<Map<String, Long>?>,
    current: () -> Boolean, apply: (RTorrentTransferField, Long) -> Unit
) {
    var selected by remember(before, TransferPrivacyRuntime.visibilityRevision) { mutableStateOf<RTorrentTransferField?>(null) }
    var input by remember(before, TransferPrivacyRuntime.visibilityRevision) { mutableStateOf("") }
    val keys = RTorrentTransferField.entries.associateBy { it.method }
    fun valid(field: RTorrentTransferField, value: Long) =
        value != before.values[field] && before.proposed(field, value).valid()
    PortableNativeSettingsControls(PortableNativeSettings.Client.RTORRENT_TRANSFER, before,
        before.values.mapKeys { it.key.method }, comparison = comparison,
        reviewable = { name, value -> valid(keys.getValue(name), value) },
        onReview = { selected = keys.getValue(it.key); input = it.value.toString() }, current = current)
    for ((field, value) in before.values) {
        OutlinedButton(enabled = current(), onClick = { selected = field; input = value.toString() }) {
            Text("${field.label} · $value")
        }
        if (selected != field) continue
        OutlinedTextField(input, { if (it.length <= 5 && it.all { ch -> ch in '0'..'9' }) input = it },
            label = { Text("${field.label} (${field.range})") }, singleLine = true)
        val target = input.toLongOrNull()
        if (target != null && valid(field, target)) {
            OutlinedButton(enabled = current(), onClick = { apply(field, target) }) {
                Text("Confirm ${field.label.lowercase()} · $value → $target")
            }
        } else if (target != value) Text("Choose a value in range with minimum no higher than maximum.")
    }
}
