package io.github.gamesbyian.chunks.create

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import io.github.gamesbyian.chunks.CertificateFile
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.security.MessageDigest
import java.util.Base64
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O223: the one public certificate that decides who can join an SSL torrent. It becomes part of the torrent and its
 * info hash. [pem] is re-encoded from the parsed certificate, so nothing else in the chosen file is ever published.
 */
class PeerCertificateRoot private constructor(val pem: String, val subject: String, val sha256: String, val notAfter: Date) {
    companion object {
        const val MAX_FILE = 64 * 1024
        private const val MAX_DER = 16 * 1024

        /** Refuses with a reason the person can act on. A file holding a private key is refused before it is parsed. */
        fun read(file: ByteArray, now: Date = Date()): PeerCertificateRoot {
            require(file.size in 1..MAX_FILE) { tr("common.choose_a_certificate_file_of_at_most",
                "Choose a certificate file of at most 64 KB.") }
            val text = String(file, Charsets.ISO_8859_1)
            require("PRIVATE KEY-----" !in text) {
                tr("create.peer_certificate_root.this_file_holds_a_private_key_choose",
                    "This file holds a private key. Choose the issuer’s certificate alone; its key must stay with the issuer.")
            }
            val all = try {
                CertificateFile.read(file)
            } catch (_: Exception) { emptyList() }
            require(all.isNotEmpty()) { tr("create.peer_certificate_root.this_is_not_a_pem_or_der", "This is not a PEM or DER certificate.") }
            val root = requireNotNull(all.singleOrNull()) { tr("create.peer_certificate_root.choose_a_file_with_exactly_one_certificate",
                "Choose a file with exactly one certificate.") }
            val encoded = root.encoded
            require(encoded.size <= MAX_DER) { tr("create.peer_certificate_root.this_certificate_is_too_large_to_put",
                "This certificate is too large to put in a torrent.") }
            require(root.basicConstraints >= 0 && root.keyUsage?.getOrNull(5) != false) {
                tr("create.peer_certificate_root.this_certificate_cannot_issue_others_choose_the",
                    "This certificate cannot issue others. Choose the issuer’s (CA) certificate, not a peer’s.")
            }
            val selfSigned = root.subjectX500Principal == root.issuerX500Principal &&
                try { root.verify(root.publicKey); true } catch (_: Exception) { false }
            require(selfSigned) { tr("create.peer_certificate_root.choose_the_self_signed_root_certificate_not",
                "Choose the self-signed root certificate, not an intermediate one.") }
            try { root.checkValidity(now) } catch (_: Exception) {
                throw IllegalArgumentException(tr("common.this_certificate_is_expired_or_not_yet",
                    "This certificate is expired or not yet valid."))
            }
            val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(encoded)
            return PeerCertificateRoot("-----BEGIN CERTIFICATE-----\n$body\n-----END CERTIFICATE-----\n",
                root.subjectX500Principal.name,
                MessageDigest.getInstance("SHA-256").digest(encoded).toHexString(),
                root.notAfter)
        }

        internal suspend fun readDocument(context: Context, uri: Uri): PeerCertificateRoot {
            val bytes = requireNotNull(CertificateFile.readDocument(context.contentResolver, uri, MAX_FILE)) {
                tr("create.peer_certificate_root.this_file_could_not_be_read", "This file could not be read.")
            }
            return read(bytes)
        }
    }
}

/** Expert, optional and off. [change] receives null when the person returns to an open torrent. */
@Composable
internal fun PeerCertificateRootSection(root: PeerCertificateRoot?, enabled: Boolean, change: (PeerCertificateRoot?) -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            problem = null
            try { change(withContext(Dispatchers.IO) { PeerCertificateRoot.readDocument(context, uri) }) }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (refused: IllegalArgumentException) { problem = refused.message }
            catch (_: Exception) { problem = tr("create.peer_certificate_root.this_file_could_not_be_read", "This file could not be read.") }
        }
    }
    OutlinedButton(onClick = { open = !open }, enabled = enabled, modifier = button) {
        Text(if (open) tr("create.peer_certificate_root.hide_peer_certificates", "Hide peer certificates") else tr("create.peer_certificate_root.only_peers_with_a_certificate_ssl_torrent",
            "Only peers with a certificate (SSL torrent)…"))
    }
    if (open) {
        Text(tr("create.peer_certificate_root.only_peers_holding_a_certificate_from_one",
            "Only peers holding a certificate from one issuer can exchange this torrent’s files. Choose the issuer’s root " +
            "certificate. Everyone with the .torrent can read it. Give each peer, and this device, its own PKCS #12 certificate " +
            "naming this torrent or *. Chunks does not issue them."), style = MaterialTheme.typography.bodySmall)
        Text(tr("create.peer_certificate_root.few_apps_support_this_web_seeds_magnet",
            "Few apps support this. Web seeds, magnet links, browser peers and seeding through another client are not available for " +
            "it. File names and sizes in the .torrent stay readable."), style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = enabled, modifier = button) {
            Text(if (root == null) tr("create.peer_certificate_root.choose_the_root_certificate", "Choose the root certificate") else tr("create.peer_certificate_root.choose_a_different_root_certificate",
                "Choose a different root certificate"))
        }
    }
    if (root != null) {
        Text(tr("create.peer_certificate_root.peers_need_a_certificate_from_sha_256",
            "Peers need a certificate from {subject}\nSHA-256 {sha256}\nValid until {getDateInstanceFormat}",
            root.subject, root.sha256, java.text.DateFormat.getDateInstance().format(root.notAfter)), style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { problem = null; change(null) }, enabled = enabled, modifier = button) {
            Text(tr("create.peer_certificate_root.remove_the_certificate_requirement", "Remove the certificate requirement"))
        }
    }
    problem?.let {
        Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
    }
}
