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
import io.github.gamesbyian.chunks.l10n.tr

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
    var refresh by remember(infoHash) { mutableIntStateOf(0) }
    val view = rememberLocalDetailsRead(infoHash, expected, shown = true, refresh = refresh to locked) {
        engine()?.let { port ->
            port.readVerifiedSources(expected) { hash ->
                port.sslStatus(hash)?.let { it to LocalSslCredentialStore.open(app).has(hash) }
            }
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
            .semantics { stateDescription = if (expanded) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }) {
        Text(if (expanded) tr("local_details_ssl_certificate.hide_ssl_torrent_certificate", "Hide SSL torrent certificate") else tr("local_details_ssl_certificate.ssl_torrent_certificate",
            "SSL torrent certificate…"))
    }
    if (!expanded) return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(SSL_EXPLANATION, style = MaterialTheme.typography.bodySmall)
        val rootLine = remember(status.rootPem) { sslRootLine(status.rootPem) }
        Text(rootLine, style = MaterialTheme.typography.bodySmall)
        Text(sslStateLine(status, stored), style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { pick.launch(arrayOf("application/x-pkcs12", "application/octet-stream", "*/*")) },
            enabled = !locked, modifier = touch) {
            Text(if (file == null) tr("local_details_ssl_certificate.choose_a_pkcs_12_certificate_file",
                "Choose a PKCS #12 certificate file") else tr("local_details_ssl_certificate.choose_a_different_certificate_file",
                "Choose a different certificate file"))
        }
        if (file != null) {
            SecurePasswordInput(value = password, onValueChange = { password = it }, label = tr("local_details_ssl_certificate.file_password",
                "File password"), modifier = Modifier.fillMaxWidth())
            OutlinedButton(onClick = {
                val chosen = file ?: return@OutlinedButton
                val secret = password.toCharArray()
                password = ""
                file = null
                change { port -> try { installFrom(app, port, expected, status.rootPem, chosen, secret) } finally { secret.fill(' ') } }
            }, enabled = !locked, modifier = touch.testTag(ChunksSemantics.DETAILS_LOCAL_SSL_CERTIFICATE_INSTALL)) {
                Text(tr("local_details_ssl_certificate.check_and_use_this_certificate", "Check and use this certificate"))
            }
        }
        ResponsiveActionGroup(maxColumns = 2) { place ->
            if (stored) OutlinedButton(onClick = {
                change { port ->
                    val live = port.readVerifiedSources(expected, port::sslStatus)
                    if (live?.rootPem != status.rootPem) return@change sslFeedback(LocalSslOutcome.CHANGED)
                    if (LocalSslCredentialStore.open(app).delete(infoHash))
                        tr("local_details_ssl_certificate.removed_from_this_device_this_transfer_keeps",
                            "Removed from this device. This transfer keeps its certificate until it is removed or Chunks restarts.")
                    else tr("local_details_ssl_certificate.not_removed_the_stored_certificate_could_not",
                        "Not removed. The stored certificate could not be deleted.")
                }
            }, enabled = !locked, modifier = place) { Text(tr("local_details_ssl_certificate.forget_the_stored_certificate",
                "Forget the stored certificate")) }
            OutlinedButton(onClick = refresh, modifier = place) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("local_details_ssl_certificate.refresh_certificate_state",
                "Refresh certificate state")) }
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
        ?: return tr("local_details_ssl_certificate.not_changed_the_file_could_not_be",
            "Not changed. The file could not be read or is larger than 64 KB.")
    if (bytes.size > limit) {
        bytes.fill(0)
        return tr("local_details_ssl_certificate.not_changed_the_file_could_not_be",
            "Not changed. The file could not be read or is larger than 64 KB.")
    }
    val accepted = try {
        when (val result = LocalSslCredentialImport.read(bytes, password, root, row.name)) {
            is LocalSslCredentialImport.Result.Refused -> return tr("common.not_changed", "Not changed. {reason}", result.reason)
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
            return tr("local_details_ssl_certificate.not_changed_the_certificate_could_not_be",
                "Not changed. The certificate could not be stored securely on this device.")
        }
        val outcome = port.installSslCertificate(row, root, credential)
        if (outcome != LocalSslOutcome.INSTALLED) {
            store.discard(key)
            return sslFeedback(outcome)
        }
        if (!store.commit(key, root, credential)) {
            store.discard(key)
            return tr("local_details_ssl_certificate.certificate_given_to_this_transfer_for_now",
                "Certificate given to this transfer for now, but it could not be stored. Choose it again after Chunks restarts.")
        }
        return sslFeedback(outcome)
    } finally { credential.wipe() }
}

internal val SSL_EXPLANATION: String get() =
    tr("local_details_ssl_certificate.this_torrent_only_exchanges_data_with_peers",
        "This torrent only exchanges data with peers whose certificate was issued by its own root certificate. Choose the PKCS #12 " +
        "(.p12 or .pfx) file you were given for it. Chunks checks that it was issued by this torrent's root, names this torrent and " +
        "matches its key, then keeps it encrypted by Android's keystore and uses it again after a restart. The certificate is sent to " +
        "the peers this transfer connects with.")

internal fun sslRootLine(rootPem: String): String = try {
    val root = LocalSslCredentialImport.certificate(rootPem)
    tr("local_details_ssl_certificate.root_certificate_sha_256",
        "Root certificate: {subjectX500PrincipalName}, SHA-256 {root}…",
        root.subjectX500Principal.name, LocalSslCredentialImport.fingerprint(root).take(16))
} catch (_: Exception) { tr("local_details_ssl_certificate.the_torrents_root_certificate_could_not_be",
    "The torrent's root certificate could not be read.") }

internal fun sslStateLine(status: LocalSslStatus, stored: Boolean): String = when {
    status.installed && status.listening -> tr("local_details_ssl_certificate.a_certificate_is_in_use_peers_can",
        "A certificate is in use. Peers can also connect on SSL port {sslPort}.",
        status.sslPort)
    status.installed -> tr("local_details_ssl_certificate.a_certificate_is_in_use_incoming_ssl",
        "A certificate is in use. Incoming SSL connections are closed by a proxy, VPN hold or pause.")
    stored -> tr("local_details_ssl_certificate.a_stored_certificate_is_waiting_for_the",
        "A stored certificate is waiting for the engine to ask for it. Start the transfer or refresh.")
    status.needsCertificate -> tr("local_details_ssl_certificate.the_engine_needs_a_certificate_before_this",
        "The engine needs a certificate before this transfer can exchange data with any peer.")
    else -> tr("local_details_ssl_certificate.no_certificate_has_been_given_to_this", "No certificate has been given to this transfer.")
}

internal fun sslFeedback(outcome: LocalSslOutcome): String = when (outcome) {
    LocalSslOutcome.INSTALLED -> tr("local_details_ssl_certificate.certificate_given_to_this_transfer_and_stored",
        "Certificate given to this transfer and stored encrypted. libtorrent cannot read it back; peers accept it only if it matches " +
        "this torrent's root.")
    LocalSslOutcome.NOT_SSL -> tr("local_details_ssl_certificate.not_changed_this_torrent_has_no_root",
        "Not changed. This torrent has no root certificate.")
    LocalSslOutcome.NOT_FOUND -> tr("common.not_changed_this_transfer_is_no_longer",
        "Not changed. This transfer is no longer in the local engine.")
    LocalSslOutcome.CHANGED -> tr("local_details_ssl_certificate.not_changed_this_transfer_or_its_root",
        "Not changed. This transfer or its root certificate changed. Refresh and review it again.")
    LocalSslOutcome.NOT_LISTENING -> tr("local_details_ssl_certificate.not_changed_the_engine_could_not_open",
        "Not changed. The engine could not open its SSL listener.")
    LocalSslOutcome.UNAVAILABLE -> tr("local_details_ssl_certificate.not_changed_the_local_engine_is_not",
        "Not changed. The local engine is not available.")
}
