package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import io.github.gamesbyian.chunks.media.ui.MediaTechnicalDetails
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun MappedMediaReview(file: MappingCheck.Found, owner: DetailCopyOwner, close: () -> Unit,
                               load: suspend (() -> Boolean) -> MediaByteSource?) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val policy = remember { TransferPrivacyPolicyStore.revision }
    val foreground = remember { TransferPrivacyRuntime.lifecycleRevision }
    val scope = rememberCoroutineScope()
    var source by remember(file, owner.generation) { mutableStateOf<MediaByteSource?>(null) }
    var reading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    fun allowed() = lifecycle.currentState == Lifecycle.State.RESUMED && owner.current() &&
        policy == TransferPrivacyPolicyStore.revision && foreground == TransferPrivacyRuntime.lifecycleRevision
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) close() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    AlertDialog(onDismissRequest = close, title = { Text("Mapped media") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(file.path)
            val checked = source
            when {
                !allowed() -> Text("Access changed. Reopen this review.")
                reading -> Text("Checking the mapped file…")
                failed -> Text("Could not confirm this file. Check every piece again before inspecting it.")
                checked == null -> {
                    Text("Read ${file.node.size} bytes from this device’s mapped folder and compare them with the full piece check. The provider may download the file. The copy stays in memory for this review.")
                    OutlinedButton(onClick = {
                        if (!reading && allowed()) {
                            reading = true
                            scope.launch {
                                val result = withContext(Dispatchers.IO) { load(::allowed) }
                                if (allowed()) {
                                    source = result
                                    failed = result == null
                                }
                                reading = false
                            }
                        }
                    }) { Text("Read and compare file") }
                }
                else -> {
                    Text("Matches the checked payload. Inspection uses this snapshot.")
                    MediaTechnicalDetails(file.node.name, { checked }, copyOwner = owner,
                        readAllowed = ::allowed, relativePathForNaming = file.path)
                }
            }
        }
    }, confirmButton = { OutlinedButton(onClick = close) { Text("Close") } })
}
