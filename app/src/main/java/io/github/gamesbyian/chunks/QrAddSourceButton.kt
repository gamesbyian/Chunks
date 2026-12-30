package io.github.gamesbyian.chunks

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun QrAddSourceButton(
    modifier: Modifier = Modifier,
    enabled: Boolean, localDraft: Boolean = false, captureSource: () -> (() -> Boolean),
    publicQr: PublicQr? = null, onBrowserDefinition: ((PendingLocalAdd) -> Unit)? = null, onUseLink: (String) -> Unit
) {
    val context = LocalContext.current
    val resolver = context.contentResolver
    val scope = rememberCoroutineScope()
    val stillEnabled by rememberUpdatedState(enabled)
    var open by remember { mutableStateOf(false) }
    var request by remember { mutableStateOf<(() -> Boolean)?>(null) }
    var imageRead by remember { mutableStateOf<Job?>(null) }
    var reading by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<QrAddSource?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    fun dismiss() {
        imageRead?.cancel()
        imageRead = null
        open = false
        request = null
        reading = false
        result = null
        message = null
    }

    fun sourceChanged() {
        request = null
        reading = false
        result = null
        message = if (publicQr != null) "Review changed. Choose the image again." else "The Add draft changed. Choose the QR code again to use it here."
    }

    fun readImage(read: suspend () -> QrAddSource) {
        val ticket = request ?: return
        if (!open || !reading) return
        if (!stillEnabled || !ticket()) return sourceChanged()
        message = "Reading image…"
        imageRead?.cancel()
        imageRead = scope.launch {
            if (request !== ticket) return@launch
            if (!stillEnabled || !ticket()) return@launch sourceChanged()
            val decoded = try {
                read()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: RuntimeException) {
                QrAddSource.UnreadableImage
            }
            if (request === ticket) {
                if (!stillEnabled || !ticket()) sourceChanged()
                else {
                    reading = false
                    result = publicQr?.preview(decoded) ?: decoded
                    message = null
                }
            }
        }
    }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) { request = null; reading = false }
        else readImage { QrAddDecoder.read(resolver, uri, localDraft) }
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicturePreview()) { bitmap ->
        if (bitmap == null) { request = null; reading = false }
        else readImage { withContext(Dispatchers.Default) { QrAddDecoder.read(bitmap, localDraft) } }
    }
    fun requestImage(launch: () -> Unit, unavailable: String) {
        val captured = captureSource()
        if (!stillEnabled || !captured()) return sourceChanged()
        result = null
        message = null
        request = captured
        reading = true
        try {
            launch()
        } catch (_: ActivityNotFoundException) {
            request = null
            reading = false
            message = unavailable
        }
    }

    OutlinedButton(enabled = enabled, onClick = { open = true }, contentPadding = CompactButtonPadding,
        modifier = modifier.heightIn(min = 48.dp).testTag(ChunksSemantics.ADD_QR)) {
        GlyphLabel(R.drawable.chunks_glyph_scan, if (publicQr != null) "Read ${publicQr.label} QR code" else "Use a QR code")
    }
    if (!open) return
    val link = result as? QrAddSource.Link
    val browser = result as? QrAddSource.BrowserDefinition
    ReviewableAlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text(if (publicQr != null) "Public ${publicQr.label} QR code" else "Torrent QR code") },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = message ?: when (result) {
                        null -> "Choose an image or take a photo of one QR code."
                        is QrAddSource.BrowserDefinition -> if (onBrowserDefinition == null)
                            "Clear the current source before using a browser definition."
                        else "Public browser definition. Compare the V1 hash with the sender before adding. Local needs native peers."
                        is QrAddSource.Link -> if (publicQr != null) "Review this address before fetching. No request has been sent." else "A torrent link is ready to review."
                        QrAddSource.UnreadableImage -> "This image could not be read. Try a smaller image."
                        QrAddSource.NoCode -> "No QR code was found."
                        QrAddSource.MultipleCodes -> "This image contains more than one QR code."
                        QrAddSource.UnsupportedLink -> if (publicQr != null) "Choose a public HTTPS ${publicQr.label} address without sign-in or query parameters." else "The QR code must contain a supported magnet or HTTPS torrent link."
                    },
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                )
                if (publicQr != null && link != null) Text(link.value)
                if (browser != null && onBrowserDefinition != null) Text(browser.draft.preview.expectedHash)
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton(
                        onClick = { requestImage({ pick.launch("image/*") }, "No image picker is available.") },
                        enabled = enabled && !reading,
                        modifier = place
                    ) { Text("Choose image") }
                    OutlinedButton(
                        onClick = { requestImage({ camera.launch(null) }, "No camera app is available.") },
                        enabled = enabled && !reading,
                        modifier = place
                    ) { Text("Take photo") }
                }
            }
        },
        confirmButton = {
            if (browser != null && onBrowserDefinition != null) TextButton(
                onClick = {
                    if (result === browser && stillEnabled && request?.invoke() == true) {
                        onBrowserDefinition(browser.draft)
                        dismiss()
                    } else sourceChanged()
                }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)
            ) { Text("Review definition in Add") }
            if (link != null) TextButton(
                onClick = {
                    if (result === link && stillEnabled && request?.invoke() == true) {
                        onUseLink(link.value)
                        dismiss()
                    } else sourceChanged()
                },
                enabled = enabled,
                modifier = Modifier.heightIn(min = 48.dp)
            ) { Text(if (publicQr != null) "Use address for review" else "Use link in Add") }
        },
        dismissButton = {
            TextButton(onClick = ::dismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("Close") }
        }
    )
}
