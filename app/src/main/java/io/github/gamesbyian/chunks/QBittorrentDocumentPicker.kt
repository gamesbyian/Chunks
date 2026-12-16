package io.github.gamesbyian.chunks

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity

/** Kept at the exact Details route while its privacy gate reloads. No persistent URI grant. */
internal class QBittorrentDocumentPicker {
    lateinit var launch: () -> Unit
    class Request(val registration: QBittorrentReportedIdentity, val stop: Boolean) {
        private val credentials = RemoteCredentialLock.capture()
        fun current() = RemoteCredentialLock.current(credentials)
    }

    private var pending by mutableStateOf<Request?>(null)
    var selected by mutableStateOf<Pair<Request, Uri>?>(null)
        private set
    val busy get() = pending != null

    fun choose(registration: QBittorrentReportedIdentity, stop: Boolean) {
        if (busy) return
        selected = null
        pending = Request(registration, stop)
        try {
            launch()
        } catch (failure: android.content.ActivityNotFoundException) {
            pending = null
            throw failure
        }
    }

    fun receive(uri: Uri?) {
        val request = pending ?: return
        pending = null
        if (uri != null && request.current()) selected = request to uri
    }

    fun clear() {
        pending = null
        selected = null
    }
}

@Composable
internal fun rememberRunDocumentPicker(admitted: Boolean?): QBittorrentDocumentPicker {
    val latest by rememberUpdatedState(admitted)
    val picker = remember { QBittorrentDocumentPicker() }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        picker.receive(uri.takeUnless { latest == false })
    }
    SideEffect {
        if (admitted == false) picker.clear()
        picker.launch = { launcher.launch(arrayOf("application/x-bittorrent", "application/octet-stream", "*/*")) }
    }
    return picker
}
