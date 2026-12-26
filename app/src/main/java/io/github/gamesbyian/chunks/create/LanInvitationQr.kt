package io.github.gamesbyian.chunks.create

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun LanSeedTracker.Invitation.qrModules(): BitMatrix =
    QRCodeWriter().encode(magnet, BarcodeFormat.QR_CODE, 0, 0)

@Composable
internal fun LanInvitationQr(invitation: LanSeedTracker.Invitation, authorized: () -> Boolean) {
    var shown by remember(invitation) { mutableStateOf(false) }
    OutlinedButton(onClick = { shown = !shown && authorized() },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(if (shown) "Hide invitation QR code" else "Show invitation QR code")
    }
    if (!shown) return
    Text("Anyone who scans this code can copy the invitation. Use a compatible torrent app on the same network.")
    val matrix by produceState<BitMatrix?>(null, invitation) {
        val encoded = withContext(Dispatchers.Default) { invitation.qrModules() }
        if (authorized()) value = encoded else shown = false
    }
    val qr = matrix ?: return
    ShareCode(qr, "Temporary tracker invitation QR code")
}

internal fun publicLinkModules(url: String): BitMatrix? {
    if (!url.startsWith("https://") || url.length > 1024 || url.any { it.code !in 33..126 }) return null
    return QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 0, 0)
}

@Composable
internal fun CheckedLinkQr(url: String, label: String, current: () -> Boolean) {
    if (url.length > 1024) {
        Text("This URL is too long for a QR code. Use the copy option instead.")
        return
    }
    ReviewedQr(url, label, current, ::publicLinkModules) {
        Text("Anyone who scans this code can open the public URL.")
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
        Text("This definition is too long for a QR code. Copy the code or share the definition file.")
        return
    }
    ReviewedQr(code, "browser peer", current, ::peerCodeModules) {
        Text("Choose Use a QR code in an empty Local Add, or open the screenshot on the browser peer page. " +
            "Anyone who scans can copy this definition. Share the WSS address separately.")
    }
}

@Composable
private fun ReviewedQr(valueToEncode: String, label: String, current: () -> Boolean,
                       encode: (String) -> BitMatrix?, explanation: @Composable () -> Unit) {
    var shown by remember(valueToEncode) { mutableStateOf(false) }
    val authorized by rememberUpdatedState(current)
    LifecycleResumeEffect(valueToEncode) {
        onPauseOrDispose { shown = false }
    }
    OutlinedButton(onClick = { shown = !shown && authorized() },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(if (shown) "Hide $label QR code" else "Show $label QR code")
    }
    if (!shown) return
    explanation()
    key(valueToEncode) {
        val matrix by produceState<BitMatrix?>(null) {
            val result = withContext(Dispatchers.Default) { encode(valueToEncode) }
            if (authorized()) value = result else shown = false
        }
        matrix?.let { ShareCode(it, "$label QR code") }
    }
}

@Composable
internal fun ShareCode(qr: BitMatrix, description: String) {
    Canvas(Modifier.fillMaxWidth().aspectRatio(1f).semantics {
        contentDescription = description
    }) {
        drawRect(Color.White)
        val scale = (size.minDimension / qr.width).toInt().toFloat()
        val margin = ((size.minDimension - qr.width * scale) / 2).toInt().toFloat()
        for (y in 0 until qr.height) for (x in 0 until qr.width) {
            if (qr[x, y]) drawRect(Color.Black, Offset(margin + x * scale, margin + y * scale), Size(scale, scale))
        }
    }
}
