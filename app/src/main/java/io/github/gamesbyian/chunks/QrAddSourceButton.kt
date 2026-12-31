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
import io.github.gamesbyian.chunks.l10n.tr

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
        message = if (publicQr != null) tr("qr_add_source_button.review_changed_choose_the_image_again",
            "Review changed. Choose the image again.") else tr("qr_add_source_button.the_add_draft_changed_choose_the_qr",
            "The Add draft changed. Choose the QR code again to use it here.")
    }

    fun readImage(read: suspend () -> QrAddSource) {
        val ticket = request ?: return
        if (!open || !reading) return
        if (!stillEnabled || !ticket()) return sourceChanged()
        message = tr("qr_add_source_button.reading_image", "Reading image…")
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
        GlyphLabel(R.drawable.chunks_glyph_scan, if (publicQr != null) tr("qr_add_source_button.read_qr_code",
            "Read {publicQrLabel} QR code",
            publicQr.label) else tr("qr_add_source_button.use_a_qr_code",
            "Use a QR code"))
    }
    if (!open) return
    val link = result as? QrAddSource.Link
    val browser = result as? QrAddSource.BrowserDefinition
    ReviewableAlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text(if (publicQr != null) tr("qr_add_source_button.public_qr_code", "Public {publicQrLabel} QR code", publicQr.label) else tr("qr_add_source_button.torrent_qr_code",
            "Torrent QR code")) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = message ?: when (result) {
                        null -> tr("qr_add_source_button.choose_an_image_or_take_a_photo",
                            "Choose an image or take a photo of one QR code.")
                        is QrAddSource.BrowserDefinition -> if (onBrowserDefinition == null)
                            tr("qr_add_source_button.clear_the_current_source_before_using_a",
                                "Clear the current source before using a browser definition.")
                        else tr("qr_add_source_button.public_browser_definition_compare_the_v1_hash",
                            "Public browser definition. Compare the V1 hash with the sender before adding. Local needs native peers.")
                        is QrAddSource.Link -> if (publicQr != null) tr("qr_add_source_button.review_this_address_before_fetching_no_request",
                            "Review this address before fetching. No request has been sent.") else tr("qr_add_source_button.a_torrent_link_is_ready_to_review",
                            "A torrent link is ready to review.")
                        QrAddSource.UnreadableImage -> tr("qr_add_source_button.this_image_could_not_be_read_try",
                            "This image could not be read. Try a smaller image.")
                        QrAddSource.NoCode -> tr("qr_add_source_button.no_qr_code_was_found", "No QR code was found.")
                        QrAddSource.MultipleCodes -> tr("qr_add_source_button.this_image_contains_more_than_one_qr",
                            "This image contains more than one QR code.")
                        QrAddSource.UnsupportedLink -> if (publicQr != null) tr("qr_add_source_button.choose_a_public_https_address_without_sign",
                            "Choose a public HTTPS {publicQrLabel} address without sign-in or query parameters.",
                            publicQr.label) else tr("qr_add_source_button.the_qr_code_must_contain_a_supported",
                            "The QR code must contain a supported magnet or HTTPS torrent link.")
                    },
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                )
                if (publicQr != null && link != null) Text(link.value)
                if (browser != null && onBrowserDefinition != null) Text(browser.draft.preview.expectedHash)
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton(
                        onClick = { requestImage({ pick.launch("image/*") }, tr("qr_add_source_button.no_image_picker_is_available",
                            "No image picker is available.")) },
                        enabled = enabled && !reading,
                        modifier = place
                    ) { Text(tr("qr_add_source_button.choose_image", "Choose image")) }
                    OutlinedButton(
                        onClick = { requestImage({ camera.launch(null) }, tr("qr_add_source_button.no_camera_app_is_available",
                            "No camera app is available.")) },
                        enabled = enabled && !reading,
                        modifier = place
                    ) { Text(tr("qr_add_source_button.take_photo", "Take photo")) }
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
            ) { Text(tr("qr_add_source_button.review_definition_in_add", "Review definition in Add")) }
            if (link != null) TextButton(
                onClick = {
                    if (result === link && stillEnabled && request?.invoke() == true) {
                        onUseLink(link.value)
                        dismiss()
                    } else sourceChanged()
                },
                enabled = enabled,
                modifier = Modifier.heightIn(min = 48.dp)
            ) { Text(if (publicQr != null) tr("qr_add_source_button.use_address_for_review", "Use address for review") else tr("qr_add_source_button.use_link_in_add", "Use link in Add")) }
        },
        dismissButton = {
            TextButton(onClick = ::dismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.close", "Close")) }
        }
    )
}
