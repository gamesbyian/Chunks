package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.encodedSegment
import io.github.gamesbyian.chunks.storage.rangedBody
import java.io.IOException
import java.io.InputStream
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import java.net.InetAddress
import java.net.URI
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The web address under which a server shows one of its folders, such as a seedbox's download folder. [base] ends in a
 * slash and holds no account, query or fragment. [keyed] means the address had access parameters. They are a secret like
 * a password and are never part of this.
 */
internal data class WebFolder(val base: String, val user: String, val keyed: Boolean) {
    val needsSecret get() = keyed || user.isNotEmpty()
    val label get() = (if (user.isEmpty()) "" else "$user · ") + base

    fun encode() = PREFIX + JSONArray().put(base).put(user).put(keyed)

    /** Each name is one path segment, so no name can lead out of [base] or be read as anything but a name. */
    fun address(path: List<String>): URI {
        if (!path.all { RemotePaths.safeSegment(it) && '/' !in it }) throw MappedTree.Refused(tr("web_folder_read_routes.a_file_or_folder_name_cannot_be",
            "A file or folder name cannot be used in a web address."))
        return URI(base + path.joinToString("/", transform = ::encodedSegment))
    }

    sealed interface Review {
        data class Folder(val folder: WebFolder, /** Access parameters, kept as a secret. */ val access: String?) : Review
        data class Refused(val why: String) : Review
    }

    companion object {
        const val PREFIX = "web-folder:"
        /** Parameters that only sort or filter a server's own folder page. */
        private val LISTING = setOf("c", "o", "f", "v", "p", "sort", "order", "sortby", "sort_by", "orderby", "order_by", "view", "layout")
        /** A page with one of these shows a folder that its own path does not name. */
        private val NAMES_FOLDER = setOf("dir", "path", "folder", "directory", "file", "d", "r", "route")

        fun of(route: String): WebFolder? = if (!route.startsWith(PREFIX)) null else try {
            JSONArray(route.removePrefix(PREFIX)).let { WebFolder(it.getString(0), it.getString(1), it.getBoolean(2)) }
                .takeIf { it.encode() == route && (review(it.base, it.user) as? Review.Folder)?.folder?.base == it.base }
        } catch (_: JSONException) { null }

        fun review(address: String, user: String): Review {
            fun no(why: String) = Review.Refused(why)
            val uri = try { URI(address.trim().replace(" ", "%20")) } catch (_: Exception) { return no(tr("web_folder_read_routes.this_is_not_a_web_address_open",
                "This is not a web address. Open the folder in a browser and copy its address.")) }
            if (uri.scheme.equals("http", ignoreCase = true)) return no(tr("web_folder_read_routes.use_the_folders_https_address_over_plain",
                "Use the folder's https address. Over plain http, others on the way could read the files and the sign-in."))
            val path = URI(uri.rawPath.orEmpty()).toASCIIString().let { if (it.endsWith('/')) it else "$it/" }
            if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank() || uri.port == 0 || uri.port > 65535 || path.length > 1024)
                return no(tr("web_folder_read_routes.this_is_not_a_web_address_open",
                    "This is not a web address. Open the folder in a browser and copy its address."))
            if (uri.rawUserInfo != null) return no(tr("web_folder_read_routes.leave_the_account_and_password_out_of",
                "Leave the account and password out of the address. They have their own fields."))
            val names = path.trim('/').split('/')
            if ("//" in path || names.any { it == "." || it == ".." } || uri.path.any { it.isISOControl() || it == '\\' || it == '\uFFFD' } ||
                Regex("%(2f|5c|2e)", RegexOption.IGNORE_CASE).containsMatchIn(path) || Regex("%[0-9A-Fa-f]{2}").containsMatchIn(uri.path))
                return no(tr("web_folder_read_routes.this_address_does_not_name_one_exact", "This address does not name one exact folder."))
            val query = uri.rawQuery.orEmpty().split('&', ';').filter { it.isNotEmpty() }
            val kept = query.filter { it.substringBefore('=').lowercase(Locale.ROOT) !in LISTING }
            if (kept.any { it.substringBefore('=').lowercase(Locale.ROOT) in NAMES_FOLDER } || Regex("[.](php|cgi|aspx?|jsp)$", RegexOption.IGNORE_CASE).containsMatchIn(names.last()))
                return no(tr("web_folder_read_routes.this_is_a_page_that_lists_files",
                    "This is a page that lists files, not the folder's own address. Files must be reachable at the folder's address " +
                    "followed by their name."))
            val account = user.trim()
            if (account.length > 128 || ':' in account || account.any(Char::isISOControl)) return no(tr("web_folder_read_routes.this_account_name_cannot_be_used",
                "This account name cannot be used."))
            if (kept.isNotEmpty() && account.isNotEmpty()) return no(tr("web_folder_read_routes.use_either_the_access_key_in_the",
                "Use either the access key in the address or an account, not both."))
            val access = kept.joinToString("&").takeIf { it.isNotEmpty() }
            if (access != null && access.length > 512) return no(tr("web_folder_read_routes.the_access_key_in_this_address_is",
                "The access key in this address is too long."))
            val port = if (uri.port == -1 || uri.port == 443) "" else ":${uri.port}"
            return Review.Folder(WebFolder("https://${uri.host.lowercase(Locale.ROOT)}$port$path", account, access != null), access)
        }
    }
}

/** What the web server said about one file. */
internal class WebFolderReader(
    resolve: ((String) -> List<InetAddress>)? = null,
    transport: TorrentLinkTransport? = null
) {
    private val route = defaultTorrentLinkRoute(WebTraffic.DELIVERY, HomeServices.Use.WEBDAV, resolve = resolve, transport = transport)

    private fun request(folder: WebFolder, secret: String, path: List<String>, first: Long, last: Long, current: () -> Boolean): TorrentLinkHop {
        val plain = folder.address(path)
        // The access key is added only here, to a request for this folder's own server.
        val uri = if (folder.keyed) URI("$plain?$secret") else plain
        if (!current()) throw IOException(tr("common.the_sign_in_ended", "The sign-in ended"))
        val pinned = route.resolve(uri.host)
        if (!current() || pinned.isEmpty() || !HomeServices.admits(uri, pinned, HomeServices.Use.WEBDAV))
            throw MappedTree.Refused(tr("web_folder_read_routes.the_web_servers_address_could_not_be",
                "The web server's address could not be used from here."))
        val headers = buildMap {
            if (folder.user.isNotEmpty()) put("Authorization",
                "Basic " + Base64.encodeToString("${folder.user}:$secret".toByteArray(), Base64.NO_WRAP))
            put("Accept-Encoding", "identity")
            put("Range", "bytes=$first-$last")
        }
        val response = route.transport.getSignedLarge(uri, pinned, TIMEOUT, headers, current)
        try {
            when (response.status) {
                401 -> throw WebDavDelivery.SignInRefused()
                403 -> throw MappedTree.Refused(tr("web_folder_read_routes.the_web_server_does_not_let_this",
                    "The web server does not let this account read the file."))
                in 300..399 -> throw MappedTree.Refused(tr("web_folder_read_routes.the_web_server_sent_chunks_to_another",
                    "The web server sent Chunks to another address. Chunks does not follow it. Use the folder's final address."))
            }
        } catch (refused: IOException) {
            response.close()
            throw refused
        }
        return response
    }

    /** The exact file must deny anonymous reads before an optional provider link can be saved. */
    fun requiresSignIn(folder: WebFolder, file: MappedTree.Node, current: () -> Boolean): Boolean {
        if (folder.keyed || folder.user.isEmpty() || file.folder || file.id.isBlank()) return false
        val path = file.id.split('/')
        return try {
            request(folder.copy(user = ""), "", path, 0, 0, current).use { false }
        } catch (_: WebDavDelivery.SignInRefused) {
            current()
        }
    }

    /** The size of the file at [path], or null when nothing is there. Reads one byte, which also proves that parts can be read. */
    fun size(folder: WebFolder, secret: String, path: List<String>, current: () -> Boolean): Long? =
        request(folder, secret, path, 0, 0, current).use { response ->
            val range = response.header("Content-Range")
            when (response.status) {
                404, 410 -> null
                206 -> range?.let { Regex("bytes 0-0/([0-9]{1,18})").matchEntire(it) }?.groupValues?.get(1)?.toLong()
                    ?: throw MappedTree.Refused(tr("web_folder_read_routes.the_web_server_did_not_say_how",
                        "The web server did not say how large the file is."))
                416 -> if (range == "bytes */0") 0 else throw MappedTree.Refused(tr("web_folder_read_routes.the_web_server_did_not_return_the",
                    "The web server did not return the file (416)."))
                200 -> throw MappedTree.Refused(tr("web_folder_read_routes.this_web_server_sends_whole_files_only",
                    "This web server sends whole files only, so files cannot be opened or streamed from it. SFTP or WebDAV may work, " +
                    "or download the file with a browser."))
                else -> throw MappedTree.Refused(tr("web_folder_read_routes.the_web_server_did_not_return_the_2",
                    "The web server did not return the file ({status}).",
                    response.status))
            }
        }

    fun read(folder: WebFolder, secret: String, path: List<String>, offset: Long, length: Long, current: () -> Boolean): InputStream {
        require(offset >= 0 && length >= 0)
        if (length == 0L) return ByteArray(0).inputStream()
        val response = request(folder, secret, path, offset, Math.addExact(offset, length - 1), current)
        return try { rangedBody(response, offset, length, current) } catch (failure: Exception) {
            response.close()
            throw failure
        }
    }

    /** Whether another app would reach the same public server directly, as this reader does. */
    fun reachesDirectly(folder: WebFolder): Boolean = try {
        WebTraffic.DELIVERY.raw().isEmpty() && (WebTraffic.DELIVERY.parent?.raw().orEmpty().isEmpty()) &&
            route.resolve(URI(folder.base).host).let { it.isNotEmpty() && it.all(TorrentLinkAddressPolicy::allowed) }
    } catch (_: Exception) { false }

    private companion object { const val TIMEOUT = 20_000 }
}

/** A web folder has no dependable list of its files, so each file is asked for by its exact name. It only reads. */
internal class WebFolderTree(private val folder: WebFolder, private val secret: String, private val server: WebFolderReader,
                             private val current: () -> Boolean) : MappedTree {
    override val listed get() = false
    private fun path(node: MappedTree.Node) = if (node.id.isEmpty()) emptyList() else node.id.split('/')
    private fun node(path: List<String>, name: String, isFolder: Boolean, size: Long?) = path.joinToString("/").let {
        MappedTree.Node(it, name, isFolder, size, WebFolder.PREFIX + it, null) }

    override fun root() = if (current()) node(emptyList(), folder.base.trimEnd('/').substringAfterLast('/'), true, null) else null
    override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit): MappedTree.Listing =
        throw IOException(tr("web_folder_read_routes.a_web_folder_is_not_listed", "A web folder is not listed"))
    override fun exact(folder: MappedTree.Node, name: String, leaf: Boolean): MappedTree.Node? {
        val path = path(folder) + name
        if (!leaf) return node(path, name, true, null)
        return server.size(this.folder, secret, path, current)?.let { node(path, name, false, it) }
    }
    override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream =
        server.read(folder, secret, path(file), offset, length, current)
}

/**
 * A client's download folder on the web as another way to reach its files, saved as an ordinary path rule without any
 * password or access key. Those live in memory until the person signs out, or stay encrypted here when asked to.
 */
internal object WebFolderReadRoutes {
    private class SignIn { @Volatile var open = true; lateinit var tree: MappedTree }
    private val signIns = ReadRouteSignIns<SignIn> { it.open = false }

    @androidx.annotation.VisibleForTesting
    internal var server: () -> WebFolderReader = { WebFolderReader() }

    fun isWebFolder(route: String) = route.startsWith(WebFolder.PREFIX)

    fun signedIn(route: String): Boolean = WebFolder.of(route)?.needsSecret == false || signIns.contains(route)

    fun signIn(route: String, secret: String): Boolean {
        val folder = WebFolder.of(route) ?: return false
        if (folder.needsSecret && secret.length !in 1..512) return false
        val entry = SignIn()
        entry.tree = WebFolderTree(folder, secret, server()) { entry.open }
        signIns.replace(route, entry)
        return true
    }

    fun signOut(route: String) {
        signIns.replace(route, null)
    }

    fun tree(route: String): MappedTree {
        signIns[route]?.tree?.let { return it }
        val folder = WebFolder.of(route)
        return if (folder != null && !folder.needsSecret) WebFolderTree(folder, "", server()) { true } else SignedOut
    }

    /** The file's own web address. Null when it only works with an access key, which is never given away. */
    fun link(route: String, node: MappedTree.Node): String? = WebFolder.of(route)?.takeIf { !it.keyed && !node.folder }
        ?.address(node.id.split('/'))?.toString()

    /** Off main. [link], only when any app can read it without an account and reaches the same public server. */
    fun direct(route: String, node: MappedTree.Node): Uri? = WebFolder.of(route)?.takeIf { !it.needsSecret && server().reachesDirectly(it) }
        ?.let { link(route, node) }?.let(Uri::parse)

    private object SignedOut : MappedTree {
        override val listed get() = false
        override fun root(): MappedTree.Node? = null
        override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit): MappedTree.Listing = throw IOException(tr("common.sign_in_first",
            "Sign in first"))
        override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream = throw IOException(tr("common.sign_in_first",
            "Sign in first"))
    }
}

/**
 * Sign-ins to a client's files that the person chose to keep on this device, in the same encrypted store as the kept
 * passwords of automatic deliveries. One the server refuses is dropped and not tried again.
 */
internal object KeptServerSignIns {
    private fun id(route: String) = "access:$route"
    /** Off main, like everything here. */
    fun keep(context: Context, route: String, password: String) = LocalFolderDeliveries.keepStanding(context, id(route), password)
    fun kept(context: Context, route: String) = LocalFolderDeliveries.standingPassword(context, id(route)) != null
    fun forget(context: Context, route: String) = LocalFolderDeliveries.endStanding(context, id(route))
    /** Signs in with the kept password when nothing is signed in now. */
    fun resume(context: Context, route: String) {
        if (!isServerRoute(route) || serverSignedIn(route)) return
        LocalFolderDeliveries.standingPassword(context, id(route))?.let { signInServerRoute(route, it) }
    }
    fun refused(context: Context, route: String) {
        if (!isServerRoute(route)) return
        signOutServerRoute(route)
        forget(context, route)
    }

    /** Ends the sign-ins of a client that is forgotten here. Its folders stay, for when it is added again. */
    fun forgetClient(context: Context, clientId: String) {
        (RemotePathRuleStore(context).read(clientId) as? RemotePathRuleStore.Read.Rules)?.rules.orEmpty()
            .map { it.treeUri }.filter(::isServerRoute).forEach { route ->
                forget(context, route)
                // Ending an SFTP session can wait for its connection.
                Thread { signOutServerRoute(route) }.start()
            }
    }
}

@Composable
internal fun WebFolderReadSetup(enabled: Boolean, address: String, account: String, client: String,
                                /** The client's own sign-in, offered only for a folder on its own server. */
                                login: RemoteCredentials?, test: (String, String) -> Unit) {
    var folder by remember { mutableStateOf(address) }
    var user by remember { mutableStateOf(account) }
    var password by remember { mutableStateOf("") }
    var own by remember { mutableStateOf(false) }
    // A changed address or account never goes with a password typed for another one.
    val plain = if (folder.isBlank()) null else WebFolder.review(folder, "")
    val offered = login?.takeIf { it.username.isNotBlank() && it.password.isNotEmpty() &&
        plain is WebFolder.Review.Folder && plain.access == null && sameServer(it, plain.folder) }
    val clientLogin = offered.takeIf { own }
    val review = if (folder.isBlank()) null else WebFolder.review(folder, clientLogin?.username ?: user)
    val ready = review as? WebFolder.Review.Folder
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(folder, { if (it.length <= 2000) { password = ""; own = false; folder = it } }, enabled = enabled, singleLine = true,
            label = { Text(tr("web_folder_read_routes.web_address_of_that_folder", "Web address of that folder")) }, modifier = Modifier.fillMaxWidth().testTag("$REMOTE_PATHS_TAG.web.folder"))
        if (folder.isBlank()) Text(tr("web_folder_read_routes.open_the_folder_in_a_browser_and",
            "Open the folder in a browser and copy the address, such as https://seedbox.example/downloads/. It is not the client's " +
            "own address."), style = MaterialTheme.typography.bodySmall)
        HomeServiceAccess(folder, HomeServices.Use.WEBDAV, enabled)
        (review as? WebFolder.Review.Refused)?.let { Text(it.why, style = MaterialTheme.typography.bodySmall) }
        if (offered != null) FilterChip(own, { own = !own; password = "" }, { Text(tr("web_folder_read_routes.use_s_sign_in_for_this_folder",
            "Use {client}'s sign-in for this folder",
            client)) }, enabled = enabled,
            modifier = Modifier.testTag("$REMOTE_PATHS_TAG.web.own"))
        if (clientLogin != null) Text(tr("web_folder_read_routes.chunks_signs_in_as_at_this_folders",
            "Chunks signs in as {username} at this folder's address, to read files only.",
            clientLogin.username), style = MaterialTheme.typography.bodySmall)
        else if (ready?.access == null) {
            OutlinedTextField(user, { if (it.length <= 128) { password = ""; user = it } }, enabled = enabled, singleLine = true,
                label = { Text(tr("web_folder_read_routes.account_if_it_asks_for_one", "Account, if it asks for one")) }, modifier = Modifier.fillMaxWidth().testTag("$REMOTE_PATHS_TAG.web.user"))
            if (user.isNotBlank()) SecurePasswordInput(password, { if (it.length <= 512) password = it }, label = tr("common.password",
                "Password"), enabled = enabled,
                modifier = Modifier.testTag("$REMOTE_PATHS_TAG.web.password"))
        } else Text(tr("web_folder_read_routes.this_address_has_an_access_key_chunks",
            "This address has an access key. Chunks treats it as a password and never shows or shares it."), style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = {
            val secret = ready?.access ?: clientLogin?.password ?: password
            ready?.folder?.encode()?.let { if (WebFolderReadRoutes.signIn(it, secret)) test(it, secret) }
            password = ""
        }, enabled = enabled && ready != null && (!ready.folder.needsSecret || ready.access != null || clientLogin != null || password.isNotEmpty()),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$REMOTE_PATHS_TAG.web.test")) { Text(tr("common.test_save",
                "Test & save")) }
    }
}

/** Offered only while Chunks may remember sign-ins at all. */
@Composable
internal fun KeepPasswordChoice(keep: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    val context = LocalContext.current
    if (remember(context) { RememberedRemoteLogin(context).rememberingEnabled() })
        FilterChip(keep, { change(!keep) }, { Text(tr("web_folder_read_routes.keep_the_password_on_this_device",
            "Keep the password on this device")) }, enabled = enabled,
            modifier = Modifier.testTag("$REMOTE_PATHS_TAG.keep"))
    Text(if (keep) tr("web_folder_read_routes.it_is_encrypted_here_so_files_open",
        "It is encrypted here, so files open without signing in again. Sign out or remove the folder to erase it.")
        else tr("web_folder_read_routes.the_password_stays_in_memory_until_you",
            "The password stays in memory until you sign out or Chunks closes."), style = MaterialTheme.typography.bodySmall)
}

/** Sign in to, or out of, the server that one saved folder is read from. Nothing is asked for a server that needs no account. */
@Composable
internal fun ServerRouteSignIn(route: String, enabled: Boolean, action: String? = null,
                               /** This client's own saved password, where the provider documents it for this server. Never shown. */
                               offered: (() -> String?)? = null,
                               /** Signs in, asks the server, and keeps the password if chosen. Null only signs in. */
                               attempt: ((password: String, keep: Boolean) -> Unit)? = null, passwordLabel: String? = null) {
    val label = serverRouteLabel(route) ?: return
    val web = WebFolder.of(route)
    if (web?.needsSecret == false) return
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var password by remember(route) { mutableStateOf("") }
    var keep by remember(route) { mutableStateOf(false) }
    var kept by remember(route) { mutableStateOf(false) }
    var own by remember(route) { mutableStateOf(offered != null) }
    val open = serverSignedIn(route)
    LaunchedEffect(route, open) {
        withContext(Dispatchers.IO) { KeptServerSignIns.resume(context, route) }
        kept = withContext(Dispatchers.IO) { KeptServerSignIns.kept(context, route) }
    }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    if (open) {
        if (kept) Text(tr("web_folder_read_routes.the_password_for_is_kept_on_this",
            "The password for {label} is kept on this device, encrypted.",
            label), style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = {
            scope.launch(Dispatchers.IO) { signOutServerRoute(route); KeptServerSignIns.forget(context, route) }
        }, modifier = button) { Text(tr("web_folder_read_routes.sign_out_of", "Sign out of {label}", label)) }
        return
    }
    val reuse = own && offered != null
    if (reuse) {
        Text(tr("web_folder_read_routes.uses_client_sign_in", "Uses this client's saved sign-in. Chunks does not show it."), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { own = false }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(tr("file_access_editor.use_a_different_password", "Use a different password"))
        }
    } else SecurePasswordInput(password, { if (it.length <= 512) password = it }, label = passwordLabel ?: when {
        web?.keyed == true -> tr("web_folder_read_routes.access_key_the_part_after_in_the", "Access key (the part after ? in the address)")
        web != null -> tr("common.password", "Password")
        SftpReadRoutes.isSftp(route) -> tr("common.sftp_password", "SFTP password")
        else -> tr("common.webdav_password", "WebDAV password")
    }, enabled = enabled, modifier = Modifier.testTag("$REMOTE_PATHS_TAG.signin.password"))
    KeepPasswordChoice(keep, enabled) { keep = it }
    OutlinedButton(onClick = {
        val secret = if (reuse) offered?.invoke().orEmpty() else if (web?.keyed == true) password.trim().removePrefix("?") else password
        password = ""
        // A refused saved password is not offered twice.
        own = false
        if (attempt != null) attempt(secret, keep)
        else if (signInServerRoute(route, secret) && keep) scope.launch(Dispatchers.IO) { KeptServerSignIns.keep(context, route, secret) }
    }, enabled = enabled && (reuse || password.isNotEmpty()), modifier = button) { Text(action ?: tr("web_folder_read_routes.sign_in_to",
        "Sign in to {label}",
        label)) }
}
