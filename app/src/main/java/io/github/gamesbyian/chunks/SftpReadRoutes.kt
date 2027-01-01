package io.github.gamesbyian.chunks

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import io.github.gamesbyian.chunks.l10n.tr

/** One pinned account held in memory. Each connection follows the current SFTP routing choice; a changed choice ends it. */
internal class SftpSession(
    private val place: SftpReadPlace, password: String,
    authenticate: (String, () -> Boolean) -> SftpDelivery.Login =
        { secret, live -> SftpDelivery.passwordLogin(secret) { live() } }
) : java.io.Closeable {
    val label: String get() = place.label
    private val secret = password.toCharArray()
    private val lease = WebTraffic.SFTP.lease()
    @Volatile var open = true
        private set
    val route = SftpDelivery.Route { host, port, current ->
        val proxy = lease.route() ?: return@Route null
        val ip = proxy.resolve(host).single()
        SftpDelivery.Tunnel(ip, PinnedTorrentSocketFactory(setOf(ip), port, proxy) {
            if (!lease.current() || !current.asBoolean) throw IOException(tr("common.route_changed", "Route changed"))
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
    private val signIns = ReadRouteSignIns<SignIn> { it.session.close() }

    /** One observed visit to a signed-in folder; see [visitSftpFolder]. */
    @androidx.annotation.VisibleForTesting
    internal var visit: (String, () -> Boolean, (FileAccessStep) -> Unit) -> FileAccessRefusal? = ::visitSftpFolder

    fun isSftp(value: String) = value.startsWith("sftp:")

    fun encode(place: SftpReadPlace): String = Uri.Builder().scheme("sftp")
        .encodedAuthority("${place.user}@${place.host}:${place.port}").path(place.root).fragment(place.pin).build().toString()

    fun place(value: String): SftpReadPlace? {
        if (!isSftp(value)) return null
        val uri = Uri.parse(value)
        val place = SftpReadPlace.of("${uri.host}:${uri.port}", uri.userInfo.orEmpty(), uri.fragment.orEmpty(), uri.path.orEmpty())
        return place?.takeIf { encode(it) == value }
    }

    fun signedIn(value: String): Boolean = signIns.contains(value)

    /** These sessions retire if the exact sign-in is replaced, even when its route text is unchanged. */
    fun reviewedSessions(): List<SftpSession> =
        signIns.routes().mapNotNull { route -> signIns[route]?.session?.takeIf(SftpSession::live) }

    /** A separate connection as this sign-in. It ends with the sign-in. */
    fun connect(value: String, current: () -> Boolean): SSHClient {
        val entry = signIns[value] ?: throw IOException(tr("common.sign_in_first", "Sign in first"))
        return entry.session.connect(current)
    }

    fun signIn(value: String, password: String): Boolean {
        val place = place(value) ?: return false
        if (password.length !in 1..512) return false
        val session = SftpSession(place, password)
        val entry = SignIn(SftpReadTree(place, session.route, session::live, session.login), session)
        signIns.replace(value, entry)?.tree?.close()
        return true
    }

    /** Off main when a connection may be open. Every reader using it stops. */
    fun signOut(value: String) {
        signIns.replace(value, null)?.tree?.close()
    }

    fun tree(value: String): MappedTree = signIns[value]?.tree ?: SignedOut

    /** A recovery review stays bound to the exact pinned sign-in used for discovery. */
    class RecoveryAccess(val tree: SftpReadTree, val current: () -> Boolean)

    fun recoveryAccess(value: String, /** The host key matched; the password goes next. */ atLogin: () -> Unit = {},
                       loggedIn: () -> Unit = {}): RecoveryAccess? {
        val place = place(value) ?: return null
        val session = signIns[value]?.session ?: return null
        fun current() = signIns[value]?.session === session && session.live()
        val login = SftpDelivery.Login { ssh, user ->
            atLogin()
            session.login.authenticate(ssh, user)
            loggedIn()
        }
        return RecoveryAccess(SftpReadTree(place, session.route, ::current, login, strict = true), ::current)
    }

    /** Separately confirmed: one new folder under this route's root, on its own connection. The read tree never writes. */
    fun upload(value: String, name: String, current: () -> Boolean): SftpSeedUpload {
        val place = place(value) ?: throw IOException(tr("sftp_read_routes.not_an_sftp_folder", "Not an SFTP folder"))
        val entry = signIns[value] ?: throw IOException(tr("common.sign_in_first", "Sign in first"))
        return SftpSeedUpload({ entry.session.connect(current) }, place.root, name) { entry.session.live() && current() }
    }

    private object SignedOut : MappedTree {
        override fun root(): MappedTree.Node? = null
        override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit): MappedTree.Listing =
            throw IOException(tr("common.sign_in_first", "Sign in first"))
        override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream = throw IOException(tr("common.sign_in_first",
            "Sign in first"))
    }
}

@Composable
internal fun SftpReadSetup(remoteRoot: String, enabled: Boolean, saved: SftpReadPlace?,
                           suggested: SeedboxFileAccess.Companion.Sftp? = null,
                           /** Starts with its fields showing, for a screen that asked for SFTP. */
                           opened: Boolean = false,
                           /** The client's own password, offered only for the documented server and account. Never shown. */
                           savedSignIn: (() -> String?)? = null,
                           /** States the suggested server and account in one line; their fields open on request. */
                           brief: Boolean = false,
                           action: String = tr("common.test_save", "Test & save"),
                           passwordHelp: @Composable () -> Unit = {}, beforeAction: @Composable () -> Unit = {},
                           afterAction: @Composable () -> Unit = {},
                           test: (String, String) -> Unit) {
    var open by remember { mutableStateOf(saved != null || opened) }
    var typing by remember { mutableStateOf(false) }
    if (!open) {
        OutlinedButton(onClick = { open = true }, enabled = enabled,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$REMOTE_PATHS_TAG.sftp")) { Text(tr("sftp_read_routes.use_sftp",
                "Use SFTP…")) }
        return
    }
    var server by remember { mutableStateOf(saved?.let { "${it.host}:${it.port}" } ?: suggested?.server.orEmpty()) }
    var user by remember { mutableStateOf(saved?.user ?: suggested?.user.orEmpty()) }
    var pin by remember { mutableStateOf(saved?.pin.orEmpty()) }
    val secret = remember { SecretDraft() }
    var folder by remember(remoteRoot) { mutableStateOf(saved?.root ?: remoteRoot) }
    var fields by remember { mutableStateOf(!brief || suggested == null || suggested.needsPort) }
    val place = SftpReadPlace.of(server, user.trim(), pin.trim(), folder.trim())
        ?.takeUnless { saved == null && suggested?.needsPort == true && ':' !in server.removePrefix("sftp://") }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("SFTP", style = MaterialTheme.typography.titleSmall)
        Text(if (saved == null && suggested?.needsPort == true)
            tr("sftp_read_routes.enter_the_server_port_and_host_fingerprint",
                "Enter the server port and host fingerprint shown by your provider.")
        else tr("sftp_read_routes.get_the_host_fingerprint_from_your_provider", "Get the host fingerprint from your provider."), style = MaterialTheme.typography.bodySmall)
        FingerprintHelp()
        RestoredServerChoice(webDav = false, enabled) { restored ->
            SftpReadRoutes.place(restored.route)?.let {
                server = "${it.host}:${it.port}"; user = it.user; pin = it.pin; folder = it.root; secret.useSaved(restored.password) }
        }
        if (fields) {
            SftpField(tr("common.server_or_server_port", "Server or server:port"), "server", server, enabled) { secret.moved(); server = it }
            SftpField(tr("common.sftp_account", "SFTP account"), "user", user, enabled) { secret.moved(); user = it }
        } else {
            Text(tr("sftp_read_routes.server_and_account", "Server {server}, account {account}", server, user), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { fields = true }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)
                .testTag("$REMOTE_PATHS_TAG.sftp.change")) {
                Text(tr("sftp_read_routes.change_server_or_account", "Change server or account"))
            }
        }
        SftpField(tr("common.host_fingerprint_sha256", "Host fingerprint (SHA256:…)"), "pin", pin, enabled) { secret.moved(); pin = it }
        // A search needs the client and SFTP to name the folder alike, so there is nothing to ask.
        if (!brief) SftpField(tr("sftp_read_routes.the_same_folder_as_sftp_shows_it", "The same folder as SFTP shows it"), "folder", folder, enabled) { folder = it }
        // The saved password goes to the documented server and account only; editing either asks for a password.
        passwordHelp()
        val reuse = savedSignIn != null && !typing && suggested != null && server == suggested.server && user == suggested.user &&
            secret.isEmpty
        if (reuse) {
            Text(tr("sftp_read_routes.uses_the_saved_sign_in",
                "Uses this client's saved sign-in for {account}. Chunks does not show it.", user),
                style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { typing = true }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("file_access_editor.use_a_different_password", "Use a different password"))
            }
        } else SecretInput(secret, Modifier.testTag("$REMOTE_PATHS_TAG.sftp.password"), enabled,
            tr("common.sftp_password", "SFTP password"), 512)
        beforeAction()
        val missing = when {
            pin.isBlank() -> tr("sftp_read_routes.enter_the_fingerprint", "Enter the host fingerprint to continue.")
            !pin.trim().matches(Regex("SHA256:[A-Za-z0-9+/]{43}")) -> tr("sftp_read_routes.fingerprint_form",
                "The fingerprint is SHA256: followed by 43 letters, digits, + or /.")
            place == null -> tr("sftp_read_routes.check_server_account_folder", "Check the server, port, account and folder.")
            !reuse && secret.isEmpty -> tr("sftp_read_routes.enter_the_password", "Enter the SFTP password to continue.")
            else -> null
        }
        OutlinedButton(onClick = {
            val route = place?.let(SftpReadRoutes::encode)
            val password = if (reuse) savedSignIn?.invoke().orEmpty() else secret.use()
            // A refused saved password is not offered twice.
            if (reuse) typing = true
            if (route != null && SftpReadRoutes.signIn(route, password)) test(route, password)
            secret.clear()
        }, enabled = enabled && place != null && (reuse || !secret.isEmpty) && remoteRoot.isNotBlank(),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$REMOTE_PATHS_TAG.sftp.test")) {
            Text(action)
        }
        if (enabled && missing != null) Text(missing, style = MaterialTheme.typography.bodySmall)
        afterAction()
    }
}

@Composable
private fun SftpField(label: String, tag: String, value: String, enabled: Boolean, change: (String) -> Unit) =
    OutlinedTextField(value, change, enabled = enabled, singleLine = true, label = { Text(label) },
        modifier = Modifier.fillMaxWidth().testTag("$REMOTE_PATHS_TAG.sftp.$tag"))
