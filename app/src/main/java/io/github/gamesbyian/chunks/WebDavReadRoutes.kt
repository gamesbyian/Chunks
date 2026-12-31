package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.storage.FolderDelivery
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.WebDavPlace
import io.github.gamesbyian.chunks.storage.WebDavSeedUpload
import java.io.IOException
import java.io.InputStream
import io.github.gamesbyian.chunks.l10n.tr

/** A reviewed HTTPS folder read through WebDAV. It only lists and reads. */
internal class WebDavReadTree(
    private val place: WebDavPlace, private val server: WebDavDelivery, private val current: () -> Boolean
) : MappedTree {
    private fun path(node: MappedTree.Node) = if (node.id.isEmpty()) emptyList() else node.id.split('/')

    private fun node(path: List<String>, name: String, folder: Boolean, size: Long?) = path.joinToString("/").let {
        MappedTree.Node(it, name, folder, size, "webdav:$it", null)
    }

    /** Readers expect a failed read, whatever the server's reason was. */
    private fun <T> reading(action: () -> T): T = try { action() }
        catch (refused: FolderDelivery.Conflict) { throw IOException(refused.message, refused) }

    override fun root(): MappedTree.Node? {
        if (reading { server.entry(place, emptyList(), current) } != WebDavDelivery.Entry.FOLDER) return null
        return node(emptyList(), place.collection.path.trimEnd('/').substringAfterLast('/'), true, null)
    }

    override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit): MappedTree.Listing {
        checkActive()
        val parent = path(folder)
        val listing = reading { server.list(place, parent, rowLimit, current) }
        checkActive()
        return MappedTree.Listing(listing.rows.map { node(parent + it.name, it.name, it.folder, it.size) },
            listing.seen, listing.truncated)
    }

    override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream =
        reading { server.read(place, path(file), offset, length, current) }
}

/**
 * WebDAV as another way to reach a client's files, saved as an ordinary path rule that holds the address and account
 * but no password. A sign-in lives in memory until the person ends it, removes the folder, or Chunks closes.
 */
internal object WebDavReadRoutes {
    private class SignIn { @Volatile var open = true; lateinit var tree: MappedTree; lateinit var place: WebDavPlace }
    private val signIns = ReadRouteSignIns<SignIn> { it.open = false }

    @androidx.annotation.VisibleForTesting
    internal var server: () -> WebDavDelivery = { WebDavDelivery() }

    fun isWebDav(value: String) = value.startsWith("webdav:")

    fun route(folder: String, user: String): String? {
        val address = folder.trim().let { if (it.endsWith('/')) it else "$it/" }
        // The same review the sign-in uses, with a stand-in password, so only a usable address is saved.
        return LocalFolderDeliveries.DavRoute(address, user.trim()).takeIf { it.place("x") is WebDavPlace }?.encode()
    }

    fun label(value: String): String? = LocalFolderDeliveries.DavRoute.of(value)?.let { "${it.user} · ${it.folder}" }

    fun signedIn(value: String): Boolean = signIns.contains(value)

    fun signIn(value: String, password: String): Boolean {
        if (password.length !in 1..512) return false
        val place = LocalFolderDeliveries.DavRoute.of(value)?.place(password) as? WebDavPlace ?: return false
        val entry = SignIn()
        entry.place = place
        entry.tree = WebDavReadTree(place, server()) { entry.open }
        signIns.replace(value, entry)
        return true
    }

    fun signOut(value: String) {
        signIns.replace(value, null)
    }

    /** Separately confirmed: one new folder under this route's folder. The read tree never writes. */
    fun upload(value: String, name: String, current: () -> Boolean): WebDavSeedUpload {
        val entry = signIns[value] ?: throw IOException(tr("common.sign_in_first", "Sign in first"))
        return WebDavSeedUpload(server(), entry.place, name, signedIn = { entry.open }) { entry.open && current() }
    }

    fun tree(value: String): MappedTree = signIns[value]?.tree ?: SignedOut

    private object SignedOut : MappedTree {
        override fun root(): MappedTree.Node? = null
        override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit): MappedTree.Listing =
            throw IOException(tr("common.sign_in_first", "Sign in first"))
        override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream = throw IOException(tr("common.sign_in_first",
            "Sign in first"))
    }
}

/** A rule or file reached through a signed-in server instead of a folder on this device. */
internal fun isServerRoute(value: String) = isAccountRoute(value) || WebFolderReadRoutes.isWebFolder(value)

/** A server that always needs an account, and that files can also be sent to. */
internal fun isAccountRoute(value: String) = SftpReadRoutes.isSftp(value) || WebDavReadRoutes.isWebDav(value)

/** An existing WebDAV or FTPS folder that files may be written to. */
internal fun serverFolderRoute(address: String, user: String): String? =
    LocalFolderDeliveries.DavRoute(address.trim().let { if (it.endsWith('/')) it else "$it/" }, user.trim())
        .takeIf { it.place("x") != null }?.encode()

internal fun serverRouteLabel(value: String) = SftpReadRoutes.place(value)?.label ?: WebDavReadRoutes.label(value) ?: WebFolder.of(value)?.label

/** How a server's files are reached, in a word or two. */
internal fun serverRouteKind(value: String) = serverProtocol(value) ?: tr("file_access_editor.web_address", "Web address")

/** Null for an ordinary web address. */
internal fun serverProtocol(value: String) = when {
    SftpReadRoutes.isSftp(value) -> "SFTP"
    WebDavReadRoutes.isWebDav(value) -> "WebDAV"
    else -> null
}

internal fun signOutServerRoute(value: String) = when {
    SftpReadRoutes.isSftp(value) -> SftpReadRoutes.signOut(value)
    WebDavReadRoutes.isWebDav(value) -> WebDavReadRoutes.signOut(value)
    else -> WebFolderReadRoutes.signOut(value)
}

internal fun serverSignedIn(value: String): Boolean = when {
    SftpReadRoutes.isSftp(value) -> SftpReadRoutes.signedIn(value)
    WebDavReadRoutes.isWebDav(value) -> WebDavReadRoutes.signedIn(value)
    else -> WebFolderReadRoutes.signedIn(value)
}

internal fun signInServerRoute(value: String, password: String): Boolean = when {
    SftpReadRoutes.isSftp(value) -> SftpReadRoutes.signIn(value, password)
    WebDavReadRoutes.isWebDav(value) -> WebDavReadRoutes.signIn(value, password)
    else -> WebFolderReadRoutes.signIn(value, password)
}

@Composable
internal fun WebDavReadSetup(enabled: Boolean, address: String, account: String, test: (String, String) -> Unit) {
    var open by remember { mutableStateOf(address.isNotEmpty()) }
    if (!open) {
        OutlinedButton(onClick = { open = true }, enabled = enabled,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$REMOTE_PATHS_TAG.webdav")) {
            Text(tr("web_dav_read_routes.use_webdav", "Use WebDAV…"))
        }
        return
    }
    var folder by remember { mutableStateOf(address) }
    var user by remember { mutableStateOf(account) }
    val secret = remember { SecretDraft() }
    val route = WebDavReadRoutes.route(folder, user)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("common.webdav", "WebDAV"), style = MaterialTheme.typography.titleSmall)
        Text(tr("web_dav_read_routes.chunks_only_reads_unless_you_later_confirm",
            "Chunks only reads, unless you later confirm an upload. HTTPS with a certificate this device trusts is required."),
            style = MaterialTheme.typography.bodySmall)
        RestoredServerChoice(webDav = true, enabled) { restored ->
            LocalFolderDeliveries.DavRoute.of(restored.route)?.let { folder = it.folder; user = it.user; secret.useSaved(restored.password) }
        }
        OutlinedTextField(folder, { if (it.length <= 1400) { secret.clear(); folder = it } }, enabled = enabled, singleLine = true,
            label = { Text(tr("web_dav_read_routes.the_same_folders_https_address", "The same folder's HTTPS address")) },
            modifier = Modifier.fillMaxWidth().testTag("$REMOTE_PATHS_TAG.webdav.folder"))
        HomeServiceAccess(folder, HomeServices.Use.WEBDAV, enabled)
        OutlinedTextField(user, { if (it.length <= 128) { secret.clear(); user = it } }, enabled = enabled, singleLine = true,
            label = { Text(tr("web_dav_read_routes.webdav_account", "WebDAV account")) }, modifier = Modifier.fillMaxWidth().testTag("$REMOTE_PATHS_TAG.webdav.user"))
        SecretInput(secret, label = tr("common.webdav_password", "WebDAV password"), enabled = enabled, max = 512)
        OutlinedButton(onClick = {
            if (route != null && WebDavReadRoutes.signIn(route, secret.use())) test(route, secret.use())
            secret.clear()
        }, enabled = enabled && route != null && !secret.isEmpty,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$REMOTE_PATHS_TAG.webdav.test")) {
            Text(tr("common.test_save", "Test & save"))
        }
    }
}
