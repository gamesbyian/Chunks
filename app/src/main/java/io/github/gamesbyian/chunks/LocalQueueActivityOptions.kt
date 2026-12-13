package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalQueueActivity
import io.github.gamesbyian.chunks.rpc.ClientQueueEditor
import io.github.gamesbyian.chunks.rpc.NativeQueue

@Composable
internal fun LocalQueueActivityOptions(
    modifier: Modifier = Modifier,
    read: (() -> LocalQueueActivity?)? = null
) {
    val context = LocalContext.current.applicationContext
    val client = remember(context) { LocalTorrentClient.forApp(context) }
    val editor = remember(client) { ClientQueueEditor(client) }
    var open by remember { mutableStateOf(false) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Queue activity", Modifier.semantics { heading() })
        Text("Check this device’s running engine. Automatic limits and manually started transfers can differ.")
        OutlinedButton(modifier = Modifier.heightIn(min = 48.dp), onClick = { open = !open }) {
            Text(if (open) "Close queue activity" else "Check queue activity")
        }
        val policy = TransferPrivacyPolicyStore.revision
        val lifecycle = TransferPrivacyRuntime.lifecycleRevision
        if (open) key(policy, lifecycle) {
            if (!remember(context, policy) { LocalPayloadAccess.available(context) }) {
                Text("Queue review unavailable while this device’s transfers are protected.")
            } else NativeQueueSettings("This device", "This device", editor, ownerCurrent = {
                policy == TransferPrivacyPolicyStore.revision && lifecycle == TransferPrivacyRuntime.lifecycleRevision &&
                    LocalPayloadAccess.available(context)
            }) {
                if (read == null) client.nativeQueue() else read()?.asNativeQueue()
            }
        }
    }
}

internal fun LocalQueueActivity.asNativeQueue(): NativeQueue {
    fun limit(count: Int): NativeQueue.Limit {
        require(count >= -1)
        return NativeQueue.Limit(count >= 0, count.toLong())
    }
    return NativeQueue(null, limit(downloads), limit(seeds), limit(overall), limit(checking), this)
}
