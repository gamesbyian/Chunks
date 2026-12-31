package io.github.gamesbyian.chunks.create

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

internal fun LanSeedTracker.Invitation.qrModules(): BitMatrix =
    QRCodeWriter().encode(magnet, BarcodeFormat.QR_CODE, 0, 0)

@Composable
internal fun LanInvitationQr(invitation: LanSeedTracker.Invitation, authorized: () -> Boolean) {
    ReviewedQr(invitation.magnet, "invitation", authorized, { invitation.qrModules() },
        description = tr("create.lan_invitation_qr.temporary_tracker_invitation_qr_code", "Temporary tracker invitation QR code")) {
        Text(tr("create.lan_invitation_qr.anyone_who_scans_this_code_can_copy",
            "Anyone who scans this code can copy the invitation. Use a compatible torrent app on the same network."))
    }
}

internal fun publicLinkModules(url: String): BitMatrix? {
    if (!url.startsWith("https://") || url.length > 1024 || url.any { it.code !in 33..126 }) return null
    return QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 0, 0)
}

@Composable
internal fun CheckedLinkQr(url: String, label: String, current: () -> Boolean) {
    if (url.length > 1024) {
        Text(tr("create.lan_invitation_qr.this_url_is_too_long_for_a", "This URL is too long for a QR code. Use the copy option instead."))
        return
    }
    ReviewedQr(url, label, current, ::publicLinkModules) {
        Text(tr("create.lan_invitation_qr.anyone_who_scans_this_code_can_open", "Anyone who scans this code can open the public URL."))
        Text(url)
    }
}

internal fun peerCodeModules(code: String): BitMatrix? {
    if (code.length !in 16..1024 || !code.startsWith("chunks-peer-v1:")) return null
    return QRCodeWriter().encode(code, BarcodeFormat.QR_CODE, 0, 0)
}

@Composable
internal fun BrowserDefinitionQr(code: String, current: () -> Boolean) {
    if (code.length > 1024) {
        Text(tr("create.lan_invitation_qr.this_definition_is_too_long_for_a",
            "This definition is too long for a QR code. Copy the code or share the definition file."))
        return
    }
    ReviewedQr(code, tr("create.lan_invitation_qr.browser_peer", "browser peer"), current, ::peerCodeModules) {
        Text(tr("create.lan_invitation_qr.choose_use_a_qr_code_in_an",
            "Choose Use a QR code in an empty Local Add, or open the screenshot on the browser peer page. Anyone who scans can copy " +
            "this definition. Share the WSS address separately."))
    }
}

@Composable
private fun ReviewedQr(valueToEncode: String, label: String, current: () -> Boolean,
                       encode: (String) -> BitMatrix?, description: String = tr("create.lan_invitation_qr.qr_code",
                           "{label} QR code",
                           label),
                       explanation: @Composable () -> Unit) {
    var shown by remember(valueToEncode) { mutableStateOf(false) }
    val authorized by rememberUpdatedState(current)
    LifecycleResumeEffect(valueToEncode) {
        onPauseOrDispose { shown = false }
    }
    OutlinedButton(onClick = { shown = !shown && authorized() },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(if (shown) tr("create.lan_invitation_qr.hide_qr_code", "Hide {label} QR code", label) else tr("create.lan_invitation_qr.show_qr_code", "Show {label} QR code", label))
    }
    if (!shown) return
    explanation()
    key(valueToEncode) {
        val matrix by produceState<BitMatrix?>(null) {
            val result = withContext(Dispatchers.Default) { encode(valueToEncode) }
            if (authorized()) value = result else shown = false
        }
        matrix?.let { ShareCode(it, description) }
    }
}

@Composable
internal fun ShareCode(qr: BitMatrix, description: String) {
    Box(Modifier.fillMaxWidth().aspectRatio(1f)
        .semantics { contentDescription = description }
        .drawWithCache {
            val scale = (size.minDimension / qr.width).toInt().toFloat()
            val margin = ((size.minDimension - qr.width * scale) / 2).toInt().toFloat()
            val modules = Path()
            for (y in 0 until qr.height) for (x in 0 until qr.width) {
                if (qr[x, y]) {
                    val left = margin + x * scale
                    val top = margin + y * scale
                    modules.addRect(Rect(left, top, left + scale, top + scale))
                }
            }
            onDrawBehind {
                drawRect(Color.White)
                drawPath(modules, Color.Black)
            }
        })
}
