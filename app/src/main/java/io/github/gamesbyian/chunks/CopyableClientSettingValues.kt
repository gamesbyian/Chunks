package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime

/** Only the already visible values of this settings panel can be selected or copied. */
@Composable
internal fun CopyableClientSettingValues(
    owner: Any,
    displayed: List<String>,
    copyLabel: String,
    complete: List<String> = displayed,
    current: () -> Boolean
) {
    if (displayed.isEmpty()) return
    val rows: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            displayed.forEach { Text(it) }
        }
    }
    if (!current()) {
        rows()
        return
    }

    val policy = TransferPrivacyPolicyStore.revision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val credential = RemoteCredentialLock.capture()
    val clipboard = rememberInformationClipboard(listOf(owner, displayed, complete, policy, lifecycle, credential),
        sensitive = true) {
        current() && policy == TransferPrivacyPolicyStore.revision &&
            lifecycle == TransferPrivacyRuntime.lifecycleRevision && RemoteCredentialLock.current(credential)
    }
    SelectableInformation(clipboard, rows)
    if (complete.size <= 32 && complete.sumOf { it.length + 1 } <= 8192) {
        OutlinedButton(onClick = { clipboard.copy(complete.joinToString("\n")) },
            modifier = Modifier.heightIn(min = 48.dp)) { Text(copyLabel) }
    }
}
