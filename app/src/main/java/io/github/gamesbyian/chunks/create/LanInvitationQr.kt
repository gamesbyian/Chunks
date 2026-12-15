package io.github.gamesbyian.chunks.create

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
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
    Canvas(Modifier.fillMaxWidth().aspectRatio(1f).semantics {
        contentDescription = "Temporary tracker invitation QR code"
    }) {
        drawRect(Color.White)
        val scale = (size.minDimension / qr.width).toInt().toFloat()
        val margin = ((size.minDimension - qr.width * scale) / 2).toInt().toFloat()
        for (y in 0 until qr.height) for (x in 0 until qr.width) {
            if (qr[x, y]) drawRect(Color.Black, Offset(margin + x * scale, margin + y * scale), Size(scale, scale))
        }
    }
}
