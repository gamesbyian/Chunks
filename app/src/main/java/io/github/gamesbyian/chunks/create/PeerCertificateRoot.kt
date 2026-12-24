package io.github.gamesbyian.chunks.create

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * O223: the one public certificate that decides who can join an SSL torrent. It becomes part of the torrent and its
 * info hash. [pem] is re-encoded from the parsed certificate, so nothing else in the chosen file is ever published.
 */
class PeerCertificateRoot private constructor(val pem: String, val subject: String, val sha256: String, val notAfter: Date) {
    companion object {
        const val MAX_FILE = 64 * 1024
        private const val MAX_DER = 16 * 1024
        private val PEM_BLOCK = Regex("-----BEGIN CERTIFICATE-----[^-]*-----END CERTIFICATE-----")

        /** Refuses with a reason the person can act on. A file holding a private key is refused before it is parsed. */
        fun read(file: ByteArray, now: Date = Date()): PeerCertificateRoot {
            require(file.size in 1..MAX_FILE) { "Choose a certificate file of at most 64 KB." }
            val text = String(file, Charsets.ISO_8859_1)
            require("PRIVATE KEY-----" !in text) {
                "This file holds a private key. Choose the issuer’s certificate alone; its key must stay with the issuer."
            }
            val all = try {
                CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(certificatesOnly(file, text)))
            } catch (_: Exception) { emptyList() }
            require(all.isNotEmpty()) { "This is not a PEM or DER certificate." }
            val root = requireNotNull(all.singleOrNull() as? X509Certificate) { "Choose a file with exactly one certificate." }
            require(root.encoded.size <= MAX_DER) { "This certificate is too large to put in a torrent." }
            require(root.basicConstraints >= 0 && root.keyUsage?.getOrNull(5) != false) {
                "This certificate cannot issue others. Choose the issuer’s (CA) certificate, not a peer’s."
            }
            val selfSigned = root.subjectX500Principal == root.issuerX500Principal &&
                try { root.verify(root.publicKey); true } catch (_: Exception) { false }
            require(selfSigned) { "Choose the self-signed root certificate, not an intermediate one." }
            try { root.checkValidity(now) } catch (_: Exception) {
                throw IllegalArgumentException("This certificate is expired or not yet valid.")
            }
            val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(root.encoded)
            return PeerCertificateRoot("-----BEGIN CERTIFICATE-----\n$body\n-----END CERTIFICATE-----\n",
                root.subjectX500Principal.name,
                MessageDigest.getInstance("SHA-256").digest(root.encoded).joinToString("") { "%02x".format(it.toInt() and 255) },
                root.notAfter)
        }

        /** Certificate tools often write notes around the PEM block, and older Android providers read none of such a file. */
        private fun certificatesOnly(file: ByteArray, text: String): ByteArray {
            val blocks = PEM_BLOCK.findAll(text).map { it.value }.toList()
            return if (blocks.isEmpty()) file else blocks.joinToString("\n", postfix = "\n").toByteArray(Charsets.ISO_8859_1)
        }

        fun read(context: Context, uri: Uri): PeerCertificateRoot {
            val bytes = requireNotNull(context.contentResolver.openInputStream(uri)) { "This file could not be read." }.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (out.size() <= MAX_FILE) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    out.write(buffer, 0, count)
                }
                out.toByteArray()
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
            try { change(withContext(Dispatchers.IO) { PeerCertificateRoot.read(context, uri) }) }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (refused: IllegalArgumentException) { problem = refused.message }
            catch (_: Exception) { problem = "This file could not be read." }
        }
    }
    OutlinedButton(onClick = { open = !open }, enabled = enabled, modifier = button) {
        Text(if (open) "Hide peer certificates" else "Only peers with a certificate (SSL torrent)…")
    }
    if (open) {
        Text("Only peers holding a certificate from one issuer can exchange this torrent’s files. Choose the issuer’s " +
            "root certificate. Everyone with the .torrent can read it. Give each peer, and this device, its own PKCS #12 " +
            "certificate naming this torrent or *. Chunks does not issue them.", style = MaterialTheme.typography.bodySmall)
        Text("Few apps support this. Web seeds, magnet links, browser peers and seeding through another client are not " +
            "available for it. File names and sizes in the .torrent stay readable.", style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = enabled, modifier = button) {
            Text(if (root == null) "Choose the root certificate" else "Choose a different root certificate")
        }
    }
    if (root != null) {
        Text("Peers need a certificate from ${root.subject}\nSHA-256 ${root.sha256}\nValid until " +
            java.text.DateFormat.getDateInstance().format(root.notAfter), style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { problem = null; change(null) }, enabled = enabled, modifier = button) {
            Text("Remove the certificate requirement")
        }
    }
    problem?.let {
        Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
    }
}
