package io.github.gamesbyian.chunks

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.storage.SftpDelivery
import io.github.gamesbyian.chunks.storage.SftpReadPlace
import io.github.gamesbyian.chunks.storage.SftpReadTree
import io.github.gamesbyian.chunks.storage.SftpSeedUpload
import java.io.IOException
import java.io.InputStream
import net.schmizz.sshj.SSHClient

/** One pinned account held in memory. Each connection follows the current SFTP routing choice; a changed choice ends it. */
internal class SftpSession(
    private val place: SftpReadPlace, password: String,
    authenticate: (String, () -> Boolean) -> SftpDelivery.Login =
        { secret, live -> SftpDelivery.passwordLogin(secret) { live() } }
) : java.io.Closeable {
    private val secret = password.toCharArray()
    private val lease = WebTraffic.SFTP.lease()
    @Volatile var open = true
        private set
    val route = SftpDelivery.Route { host, port, current ->
        val proxy = lease.route() ?: return@Route null
        val ip = proxy.resolve(host).single()
        SftpDelivery.Tunnel(ip, PinnedTorrentSocketFactory(setOf(ip), port, proxy) {
            if (!lease.current() || !current.asBoolean) throw IOException("Route changed")
        })
    }
    val login = SftpDelivery.Login { ssh, user ->
        authenticate(String(secret)) { open }.authenticate(ssh, user)
    }

    fun live() = open && lease.current()

    fun connect(current: () -> Boolean): SSHClient =
        SftpDelivery.connect(place.host, place.port, place.user, place.pin, route, login, { live() && current() }, false)

    override fun close() {
        open = false
        secret.fill('\u0000')
    }
}

/**
 * SFTP as another way to reach a client's files, saved as an ordinary path rule. The rule holds no password. A
 * sign-in lives in memory until the person ends it, removes the folder, or Chunks closes.
 */
internal object SftpReadRoutes {
    private class SignIn(val tree: SftpReadTree, val session: SftpSession)
    private val signIns = HashMap<String, SignIn>()
    private val changes = mutableIntStateOf(0)

    fun isSftp(value: String) = value.startsWith("sftp:")

    fun encode(place: SftpReadPlace): String = Uri.Builder().scheme("sftp")
        .encodedAuthority("${place.user}@${place.host}:${place.port}").path(place.root).fragment(place.pin).build().toString()

    fun place(value: String): SftpReadPlace? {
        if (!isSftp(value)) return null
        val uri = Uri.parse(value)
        val place = SftpReadPlace.of("${uri.host}:${uri.port}", uri.userInfo.orEmpty(), uri.fragment.orEmpty(), uri.path.orEmpty())
        return place?.takeIf { encode(it) == value }
    }

    fun signedIn(value: String): Boolean {
        changes.intValue
        return synchronized(signIns) { value in signIns }
    }

    /** Every route with a sign-in held now. */
    fun signedIn(): List<String> {
        changes.intValue
        return synchronized(signIns) { signIns.keys.sorted() }
    }

    /** A separate connection as this sign-in. It ends with the sign-in. */
    fun connect(value: String, current: () -> Boolean): SSHClient {
        val entry = synchronized(signIns) { signIns[value] } ?: throw IOException("Sign in first")
        return entry.session.connect(current)
    }

    fun signIn(value: String, password: String): Boolean {
        val place = place(value) ?: return false
        if (password.length !in 1..512) return false
        signOut(value)
        val session = SftpSession(place, password)
        val entry = SignIn(SftpReadTree(place, session.route, session::live, session.login), session)
        synchronized(signIns) { signIns[value] = entry }
        changes.intValue++
        return true
    }

    /** Off main when a connection may be open. Every reader using it stops. */
    fun signOut(value: String) {
        val old = synchronized(signIns) { signIns.remove(value) } ?: return
        old.session.close()
        changes.intValue++
        old.tree.close()
    }

    fun tree(value: String): MappedTree = synchronized(signIns) { signIns[value]?.tree } ?: SignedOut

    /** A recovery review stays bound to the exact pinned sign-in used for discovery. */
    class RecoveryAccess(val tree: SftpReadTree, val current: () -> Boolean)

    fun recoveryAccess(value: String): RecoveryAccess? {
        val place = place(value) ?: return null
        val session = synchronized(signIns) { signIns[value]?.session } ?: return null
        fun current() = synchronized(signIns) { signIns[value]?.session === session && session.live() }
        return RecoveryAccess(SftpReadTree(place, session.route, ::current, session.login, strict = true), ::current)
    }

    /** Separately confirmed: one new folder under this route's root, on its own connection. The read tree never writes. */
    fun upload(value: String, name: String, current: () -> Boolean): SftpSeedUpload {
        val place = place(value) ?: throw IOException("Not an SFTP folder")
        val entry = synchronized(signIns) { signIns[value] } ?: throw IOException("Sign in first")
        return SftpSeedUpload({ entry.session.connect(current) }, place.root, name) { entry.session.open && current() }
    }

    private object SignedOut : MappedTree {
        override fun root(): MappedTree.Node? = null
        override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit): MappedTree.Listing =
            throw IOException("Sign in first")
        override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream = throw IOException("Sign in first")
    }
}

@Composable
internal fun SftpReadSetup(remoteRoot: String, enabled: Boolean, saved: SftpReadPlace?,
                           suggested: SeedboxFileAccess.Companion.Sftp? = null, test: (String, String) -> Unit) {
    var open by remember { mutableStateOf(saved != null) }
    if (!open) {
        OutlinedButton(onClick = { open = true }, enabled = enabled,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$REMOTE_PATHS_TAG.sftp")) { Text("Use SFTP…") }
        return
    }
    var server by remember { mutableStateOf(saved?.let { "${it.host}:${it.port}" } ?: suggested?.server.orEmpty()) }
    var user by remember { mutableStateOf(saved?.user ?: suggested?.user.orEmpty()) }
    var pin by remember { mutableStateOf(saved?.pin.orEmpty()) }
    val secret = remember { SecretDraft() }
    var folder by remember(remoteRoot) { mutableStateOf(saved?.root ?: remoteRoot) }
    val place = SftpReadPlace.of(server, user.trim(), pin.trim(), folder.trim())
        ?.takeUnless { saved == null && suggested?.needsPort == true && ':' !in server.removePrefix("sftp://") }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("SFTP", style = MaterialTheme.typography.titleSmall)
        Text(if (saved == null && suggested?.needsPort == true)
            "Enter the server port and host fingerprint shown by your provider."
        else "Get the host fingerprint from your provider.", style = MaterialTheme.typography.bodySmall)
        RestoredServerChoice(webDav = false, enabled) { restored ->
            SftpReadRoutes.place(restored.route)?.let {
                server = "${it.host}:${it.port}"; user = it.user; pin = it.pin; folder = it.root; secret.useSaved(restored.password) }
        }
        SftpField("Server or server:port", "server", server, enabled) { secret.moved(); server = it }
        SftpField("SFTP account", "user", user, enabled) { secret.moved(); user = it }
        SftpField("Host fingerprint (SHA256:…)", "pin", pin, enabled) { secret.moved(); pin = it }
        SftpField("The same folder as SFTP shows it", "folder", folder, enabled) { folder = it }
        SecretInput(secret, Modifier.testTag("$REMOTE_PATHS_TAG.sftp.password"), enabled, "SFTP password", 512)
        OutlinedButton(onClick = {
            val route = place?.let(SftpReadRoutes::encode)
            if (route != null && SftpReadRoutes.signIn(route, secret.use())) test(route, secret.use())
            secret.clear()
        }, enabled = enabled && place != null && !secret.isEmpty && remoteRoot.isNotBlank(),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$REMOTE_PATHS_TAG.sftp.test")) {
            Text("Test & save")
        }
    }
}

@Composable
private fun SftpField(label: String, tag: String, value: String, enabled: Boolean, change: (String) -> Unit) =
    OutlinedTextField(value, change, enabled = enabled, singleLine = true, label = { Text(label) },
        modifier = Modifier.fillMaxWidth().testTag("$REMOTE_PATHS_TAG.sftp.$tag"))
