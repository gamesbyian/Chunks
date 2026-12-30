package io.github.gamesbyian.chunks

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalSslOutcome
import io.github.gamesbyian.chunks.engine.LocalSslStatus
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * O223: certificate for one SSL torrent. Shown only when the torrent's info dictionary carries its
 * own root certificate. The person's PKCS #12 file is checked against that root, stored sealed by
 * Android's keystore and given to the engine in memory. Every read runs off the main thread.
 */
@Composable
internal fun LocalDetailsSslCertificate(
    expected: UnifiedTransferObservation,
    locked: Boolean,
    engine: () -> LocalDetailsPort?,
    change: (block: suspend (LocalDetailsPort) -> String?) -> Unit
) {
    val app = LocalContext.current.applicationContext
    val infoHash = expected.key.identity.legacyLocator()
    var view by remember(infoHash) { mutableStateOf<Pair<LocalSslStatus, Boolean>?>(null) }
    var refresh by remember(infoHash) { mutableIntStateOf(0) }
    val revision = LocalDetailsRuns.revisions[infoHash] ?: 0
    LaunchedEffect(infoHash, revision, refresh, locked) {
        view = withContext(Dispatchers.IO) {
            try {
                engine()?.let { port ->
                    port.readVerifiedSources(expected) { hash ->
                        port.sslStatus(hash)?.let { it to LocalSslCredentialStore.open(app).has(hash) }
                    }
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
    }
    val shown = view ?: return
    SslCertificatePanel(expected, locked, shown.first, shown.second, change) { refresh++ }
}

@Composable
private fun SslCertificatePanel(
    expected: UnifiedTransferObservation, locked: Boolean, status: LocalSslStatus, stored: Boolean,
    change: (block: suspend (LocalDetailsPort) -> String?) -> Unit,
    refresh: () -> Unit
) {
    val app = LocalContext.current.applicationContext
    val infoHash = expected.key.identity.legacyLocator()
    var expanded by rememberSaveable(infoHash) { mutableStateOf(false) }
    var file by remember(infoHash) { mutableStateOf<Uri?>(null) }
    var password by remember(infoHash) { mutableStateOf("") }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { file = it }
    val touch = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    OutlinedButton(onClick = { expanded = !expanded },
        modifier = touch.testTag(ChunksSemantics.DETAILS_LOCAL_SSL_CERTIFICATE)
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }) {
        Text(if (expanded) "Hide SSL torrent certificate" else "SSL torrent certificate…")
    }
    if (!expanded) return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(SSL_EXPLANATION, style = MaterialTheme.typography.bodySmall)
        val rootLine = remember(status.rootPem) { sslRootLine(status.rootPem) }
        Text(rootLine, style = MaterialTheme.typography.bodySmall)
        Text(sslStateLine(status, stored), style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { pick.launch(arrayOf("application/x-pkcs12", "application/octet-stream", "*/*")) },
            enabled = !locked, modifier = touch) {
            Text(if (file == null) "Choose a PKCS #12 certificate file" else "Choose a different certificate file")
        }
        if (file != null) {
            SecurePasswordInput(value = password, onValueChange = { password = it }, label = "File password", modifier = Modifier.fillMaxWidth())
            OutlinedButton(onClick = {
                val chosen = file ?: return@OutlinedButton
                val secret = password.toCharArray()
                password = ""
                file = null
                change { port -> try { installFrom(app, port, expected, status.rootPem, chosen, secret) } finally { secret.fill(' ') } }
            }, enabled = !locked, modifier = touch.testTag(ChunksSemantics.DETAILS_LOCAL_SSL_CERTIFICATE_INSTALL)) {
                Text("Check and use this certificate")
            }
        }
        ResponsiveActionGroup(maxColumns = 2) { place ->
            if (stored) OutlinedButton(onClick = {
                change { port ->
                    val live = port.readVerifiedSources(expected, port::sslStatus)
                    if (live?.rootPem != status.rootPem) return@change sslFeedback(LocalSslOutcome.CHANGED)
                    if (LocalSslCredentialStore.open(app).delete(infoHash))
                        "Removed from this device. This transfer keeps its certificate until it is removed or Chunks restarts."
                    else "Not removed. The stored certificate could not be deleted."
                }
            }, enabled = !locked, modifier = place) { Text("Forget the stored certificate") }
            OutlinedButton(onClick = refresh, modifier = place) { GlyphLabel(R.drawable.chunks_glyph_refresh, "Refresh certificate state") }
        }
    }
}

private suspend fun installFrom(
    app: android.content.Context,
    port: LocalDetailsPort,
    expected: UnifiedTransferObservation,
    root: String,
    uri: Uri,
    password: CharArray
): String {
    val row = port.sourceOwner(expected) ?: return sslFeedback(LocalSslOutcome.CHANGED)
    if (port.sslStatus(row.infoHash)?.rootPem != root) return sslFeedback(LocalSslOutcome.CHANGED)
    val limit = LocalSslCredentialImport.MAX_BYTES
    val bytes = CertificateFile.readDocument(app.contentResolver, uri, limit)
        ?: return "Not changed. The file could not be read or is larger than 64 KB."
    if (bytes.size > limit) {
        bytes.fill(0)
        return "Not changed. The file could not be read or is larger than 64 KB."
    }
    val accepted = try {
        when (val result = LocalSslCredentialImport.read(bytes, password, root, row.name)) {
            is LocalSslCredentialImport.Result.Refused -> return "Not changed. ${result.reason}"
            is LocalSslCredentialImport.Result.Accepted -> result
        }
    } finally { bytes.fill(0) }
    val credential = accepted.credential
    val key = row.infoHash
    val store = LocalSslCredentialStore.open(app)
    try {
        if (port.sourceOwner(expected) == null) return sslFeedback(LocalSslOutcome.CHANGED)
        // Staged beside any earlier certificate, which stays stored unless this one is given to the engine.
        if (!store.stage(key, root, credential)) {
            store.discard(key)
            return "Not changed. The certificate could not be stored securely on this device."
        }
        val outcome = port.installSslCertificate(row, root, credential)
        if (outcome != LocalSslOutcome.INSTALLED) {
            store.discard(key)
            return sslFeedback(outcome)
        }
        if (!store.commit(key, root, credential)) {
            store.discard(key)
            return "Certificate given to this transfer for now, but it could not be stored. Choose it again after Chunks restarts."
        }
        return sslFeedback(outcome)
    } finally { credential.wipe() }
}

internal const val SSL_EXPLANATION =
    "This torrent only exchanges data with peers whose certificate was issued by its own root certificate. " +
        "Choose the PKCS #12 (.p12 or .pfx) file you were given for it. Chunks checks that it was issued by this " +
        "torrent's root, names this torrent and matches its key, then keeps it encrypted by Android's keystore " +
        "and uses it again after a restart. The certificate is sent to the peers this transfer connects with."

internal fun sslRootLine(rootPem: String): String = try {
    val root = LocalSslCredentialImport.certificate(rootPem)
    "Root certificate: ${root.subjectX500Principal.name}, SHA-256 ${LocalSslCredentialImport.fingerprint(root).take(16)}…"
} catch (_: Exception) { "The torrent's root certificate could not be read." }

internal fun sslStateLine(status: LocalSslStatus, stored: Boolean): String = when {
    status.installed && status.listening -> "A certificate is in use. Peers can also connect on SSL port ${status.sslPort}."
    status.installed -> "A certificate is in use. Incoming SSL connections are closed by a proxy, VPN hold or pause."
    stored -> "A stored certificate is waiting for the engine to ask for it. Start the transfer or refresh."
    status.needsCertificate -> "The engine needs a certificate before this transfer can exchange data with any peer."
    else -> "No certificate has been given to this transfer."
}

internal fun sslFeedback(outcome: LocalSslOutcome): String = when (outcome) {
    LocalSslOutcome.INSTALLED -> "Certificate given to this transfer and stored encrypted. libtorrent cannot read " +
        "it back; peers accept it only if it matches this torrent's root."
    LocalSslOutcome.NOT_SSL -> "Not changed. This torrent has no root certificate."
    LocalSslOutcome.NOT_FOUND -> "Not changed. This transfer is no longer in the local engine."
    LocalSslOutcome.CHANGED -> "Not changed. This transfer or its root certificate changed. Refresh and review it again."
    LocalSslOutcome.NOT_LISTENING -> "Not changed. The engine could not open its SSL listener."
    LocalSslOutcome.UNAVAILABLE -> "Not changed. The local engine is not available."
}
