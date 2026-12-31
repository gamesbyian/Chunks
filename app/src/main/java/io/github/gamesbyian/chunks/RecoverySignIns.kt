package io.github.gamesbyian.chunks

import android.content.Context
import android.util.Base64
import io.github.gamesbyian.chunks.discovery.DiscoveryRuntime
import io.github.gamesbyian.chunks.discovery.FeedSubscription
import io.github.gamesbyian.chunks.discovery.FeedSubscriptionStore
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.ClientAccount
import io.github.gamesbyian.chunks.rpc.ClientTrustLookup
import io.github.gamesbyian.chunks.rpc.verifiedSavedProfileMainInventory
import io.github.gamesbyian.chunks.storage.FtpsClient
import io.github.gamesbyian.chunks.storage.FtpsPlace
import io.github.gamesbyian.chunks.storage.WebDavPlace
import io.github.gamesbyian.chunks.storage.SftpReadTree
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import io.github.gamesbyian.chunks.l10n.tr

/**
 * SFTP and WebDAV sign-ins that came from a recovery file, sealed with this device's own key. Chunks keeps such a
 * password only with the rule that uses it, so these wait here until the person fills one into a form. Nothing connects
 * with them by itself.
 */
internal class RestoredServerSignIns(context: Context, private val keys: SealingKeys = AndroidKeystoreSealingKeys("chunks_restored_server_sign_ins_v1")) {
    private val prefs = context.applicationContext.getSharedPreferences("chunks_restored_server_sign_ins", Context.MODE_PRIVATE)

    /** Null when something is saved that cannot be opened here. */
    fun list(): List<RecoveryFile.Server>? = synchronized(LOCK) {
        val saved = try { prefs.getString("list", null) } catch (_: ClassCastException) { return null } ?: return emptyList()
        try {
            val rows = JSONArray(String(SealedBlob.open(checkNotNull(keys.decryptionKey()), Base64.decode(saved, Base64.NO_WRAP)), Charsets.UTF_8))
            (0 until rows.length()).map { rows.getJSONArray(it).let { row -> RecoveryFile.Server(row.getString(0), row.getString(1)) } }
        } catch (_: Exception) { null }
    }

    /** Never replaces a saved one. True only after it reads back. */
    fun add(server: RecoveryFile.Server): Boolean = synchronized(LOCK) {
        val now = list() ?: return false
        if (now.any { it.route == server.route } || now.size >= RecoveryFile.MAX_SERVERS) return false
        save(now + server) && list() == now + server
    }

    /** Only exactly this sign-in: one saved for the same folder since then stays. */
    fun forget(server: RecoveryFile.Server): Boolean = synchronized(LOCK) {
        val now = list() ?: return false
        val left = now - server
        if (left.size == now.size) false else if (left.isEmpty()) clear() else save(left)
    }

    fun clear(): Boolean = synchronized(LOCK) { prefs.edit().clear().commit().also { if (it) runCatching { keys.erase() } } }

    private fun save(all: List<RecoveryFile.Server>): Boolean = try {
        val raw = JSONArray(all.map { JSONArray().put(it.route).put(it.password) }).toString().toByteArray(Charsets.UTF_8)
        prefs.edit().putString("list", Base64.encodeToString(SealedBlob.seal(keys.encryptionKey(), raw), Base64.NO_WRAP)).commit()
    } catch (_: Exception) { false }

    private companion object { val LOCK = Any() }
}

/** What this device can put into a recovery file, and how one sign-in from a file is checked and saved. */
internal class RecoverySignIns(
    context: Context,
    private val clients: RememberedRemoteProfileRoster = RememberedRemoteProfileRoster(context),
    private val otherClients: RememberedRemoteProtocolProfiles = RememberedRemoteProtocolProfiles(context),
    private val restored: RestoredServerSignIns = RestoredServerSignIns(context),
    private val sources: FeedSubscriptionStore = DiscoveryRuntime.sources(context),
    private val certificates: PrivateCertificateStore = PrivateCertificateStore.shared(context)
) {
    private val app = context.applicationContext

    /** [omitted] saved sign-ins cannot go in: not plain HTTPS, a web cookie, or not readable here. */
    data class Available(val contents: RecoveryFile.Contents, val omitted: Int)

    /** Off the main thread. */
    fun available(): Available {
        val savedClients = clients.list()
        val savedOthers = otherClients.list()
        var omitted = if (clients.unreadable || otherClients.unreadable) 1 else 0
        fun client(kind: RemoteBackendKind, label: String, credentials: io.github.gamesbyian.chunks.rpc.RemoteCredentials, daemon: String?): RecoveryFile.Client? {
            return runCatching {
                require(RecoveryFile.portable(credentials.endpoint) && RememberedRemoteProfileRoster.validFriendlyName(label))
                val account = ClientAccount.of(credentials.endpoint, credentials.username)
                RecoveryFile.Client(kind, label.trim(), credentials, daemon, account?.let(certificates::record))
            }.getOrNull().also { if (it == null) omitted++ }
        }
        val saved = savedClients.mapNotNull { client(RemoteBackendKind.RTORRENT, it.label, it.credentials, null) } +
            savedOthers.mapNotNull { client(it.backend, it.label, it.credentials, it.delugeDaemonHostId) }
        val servers = (StandingFolderDeliveries.signIns(app) + RemoteStandingCopies.signIns(app) +
            restored.list().orEmpty().map { it.route to it.password }).distinctBy { it.first }
            .also { omitted += maxOf(0, it.size - RecoveryFile.MAX_SERVERS) }.take(RecoveryFile.MAX_SERVERS)
            .map { RecoveryFile.Server(it.first, it.second) }
        val feeds = sources.list().mapNotNull { source ->
            val signIn = source.signIn
            val usable = source.label.isNotBlank() && (source.kind != FeedSubscription.Kind.TORZNAB || source.apiKey != null) &&
                (!source.requiresSignIn || signIn?.kind == DownloadSignIn.Kind.HEADER)
            if (!usable) { omitted++; null } else RecoveryFile.Source(source.label, source.url, source.kind, source.apiKey, source.prowlarrBase,
                signIn?.let { RecoveryFile.Header(it.name, it.value, it.expiresAt) })
        }
        return Available(RecoveryFile.Contents(saved, servers, feeds), omitted)
    }

    enum class Conflict { NONE, SAVED, SAME_ADDRESS }

    private fun clientAccounts(): List<Pair<String, String>> = synchronized(RemoteCredentialLock.monitor) {
        clients.list().map { it.id to it.credentials.endpoint } + otherClients.list().map { it.id to it.credentials.endpoint }
    }

    private fun conflict(client: RecoveryFile.Client, here: List<Pair<String, String>>): Conflict {
        return when {
            here.any { it.first == client.id } -> Conflict.SAVED
            here.any { it.second.trimEnd('/').equals(client.credentials.endpoint.trimEnd('/'), true) } -> Conflict.SAME_ADDRESS
            else -> Conflict.NONE
        }
    }

    fun conflict(client: RecoveryFile.Client): Conflict = conflict(client, clientAccounts())

    data class Comparison(val saved: Set<Any>, val otherClientAtAddress: Set<RecoveryFile.Client>)

    /** A review compares with one observation of each store. Restore still proves every chosen account again. */
    fun compare(contents: RecoveryFile.Contents): Comparison {
        val saved = mutableSetOf<Any>()
        val otherClientAtAddress = mutableSetOf<RecoveryFile.Client>()
        if (contents.clients.isNotEmpty()) {
            val here = clientAccounts()
            for (client in contents.clients) when (conflict(client, here)) {
                Conflict.SAVED -> saved += client
                Conflict.SAME_ADDRESS -> otherClientAtAddress += client
                Conflict.NONE -> Unit
            }
        }
        if (contents.servers.isNotEmpty()) {
            val routes = restored.list().orEmpty().mapTo(HashSet()) { it.route }
            contents.servers.filterTo(saved) { it.route in routes }
        }
        if (contents.sources.isNotEmpty()) {
            val urls = sources.list().mapTo(HashSet()) { it.url }
            contents.sources.filterTo(saved) { it.url in urls }
        }
        return Comparison(saved, otherClientAtAddress)
    }

    private fun saved(server: RecoveryFile.Server) = restored.list()?.any { it.route == server.route } == true

    data class Outcome(val saved: Boolean, val text: String)

    /**
     * Signs in and reads the client's list as the same kind of client, then saves it. A sign-in saved here is never replaced, also
     * not one saved while this one was checked. Nothing is sent or saved once [current] is false.
     */
    suspend fun restore(client: RecoveryFile.Client, current: () -> Boolean = { true }): Outcome = withContext(Dispatchers.IO) {
        if (!current()) return@withContext Outcome(false, CLOSED)
        if (!RememberedRemoteLogin(app).rememberingEnabled()) return@withContext Outcome(false, tr("recovery_sign_ins.remembering_sign_ins_is_off_here_turn",
            "Remembering sign-ins is off here. Turn it on first."))
        if (conflict(client) == Conflict.SAVED) return@withContext Outcome(false, ALREADY)
        if (clients.unreadable || otherClients.unreadable) return@withContext Outcome(false, tr("recovery_sign_ins.the_saved_connections_here_cannot_be_read",
            "The saved connections here cannot be read, so nothing was added."))
        val account = ClientAccount.of(client.credentials.endpoint, client.credentials.username)
            ?: return@withContext Outcome(false, tr("recovery_sign_ins.this_address_cannot_be_used", "This address cannot be used."))
        val wanted = client.certificate?.let {
            certificates.parse(it) ?: return@withContext Outcome(false, tr("recovery_sign_ins.its_saved_certificate_choice_cannot_be_used",
                "Its saved certificate choice cannot be used."))
        }
        var added: Any? = null
        var kept = false
        try {
            when (val here = certificates.lookup(account)) {
                ClientTrustLookup.None -> if (wanted != null) {
                    // This sign-in cannot connect without the choice. It goes again unless the sign-in is saved.
                    added = certificates.saveNew(account, wanted) ?: return@withContext Outcome(false, tr("recovery_sign_ins.its_certificate_choice_could_not_be_saved",
                        "Its certificate choice could not be saved."))
                }
                is ClientTrustLookup.Saved -> if (here.trust != wanted)
                    return@withContext Outcome(false, tr("recovery_sign_ins.this_device_has_another_certificate_choice_for",
                        "This device has another certificate choice for this address. It was kept."))
                ClientTrustLookup.Unreadable -> return@withContext Outcome(false, tr("recovery_sign_ins.this_devices_certificate_choice_for_this_address",
                    "This device's certificate choice for this address cannot be read."))
            }
            kept = signIn(client, current)
                ?: return@withContext Outcome(false, tr("recovery_sign_ins.the_client_did_not_answer_in_time",
                    "The client did not answer in time. Nothing was saved."))
            if (kept) Outcome(true, tr("recovery_sign_ins.signed_in_and_saved", "Signed in and saved."))
            else if (!current()) Outcome(false, CLOSED)
            else if (conflict(client) == Conflict.SAVED) Outcome(false, ALREADY)
            else Outcome(false, tr("recovery_sign_ins.signed_in_but_it_could_not_be",
                "Signed in, but it could not be saved. There may be too many saved connections, or another connection was started."))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            Outcome(false, RemoteProtocolConnect.explain(error))
        } finally {
            added?.takeIf { !kept }?.let { mark ->
                withContext(NonCancellable) {
                    // A sign-in for this account that was saved meanwhile may need the choice, and a later choice is not this one's to remove.
                    synchronized(RemoteCredentialLock.monitor) { if (conflict(client) != Conflict.SAVED) certificates.removeOwn(account, mark) }
                }
            }
        }
    }

    /** Only the read-only proof has a deadline. An admitted preference commit reports its own settlement. */
    private suspend fun signIn(client: RecoveryFile.Client, current: () -> Boolean): Boolean? {
        val ticket = RemoteCredentialLock.beginConnection()
        val credentials = client.credentials
        val save = try {
            withTimeout<() -> Boolean>(60_000) {
                when (client.kind) {
                    RemoteBackendKind.RTORRENT -> {
                        verifiedSavedProfileMainInventory(credentials)
                        val store: () -> Boolean = { clients.saveVerifiedIfCurrent(credentials, ticket, client.label) }
                        store
                    }
                    RemoteBackendKind.BIGLYBT -> {
                        val read = BiglyAccount.Read.authenticate(BiglyAccount(credentials, client.label, ticket))
                        val store: () -> Boolean = { otherClients.saveInventory(read, ticket, client.label) }
                        store
                    }
                    else -> {
                        val found = RemoteProtocolConnect.connect(client.kind, credentials.endpoint, credentials.username,
                            credentials.password, client.daemon.orEmpty())
                        val store: () -> Boolean = {
                            // A redirect to a different account or daemon cannot satisfy this recovery record.
                            found.configuration.credentials == credentials && found.configuration.delugeDaemonHostId == client.daemon &&
                                otherClients.saveVerified(client.kind, credentials, client.daemon, found.read.snapshot,
                                    found.read.capabilities, ticket, client.label)
                        }
                        store
                    }
                }
            }
        } catch (_: TimeoutCancellationException) {
            // BiglyBT has a shorter read deadline of its own. An enclosing caller cancellation still propagates.
            currentCoroutineContext().ensureActive()
            return null
        }
        val caller = currentCoroutineContext()
        return synchronized(RemoteCredentialLock.monitor) {
            caller.ensureActive()
            current() && conflict(client) != Conflict.SAVED && save()
        }
    }

    /** Signs in and finds the exact folder, then keeps the sign-in for the forms that can use it. */
    suspend fun restore(server: RecoveryFile.Server, current: () -> Boolean = { true }): Outcome = withContext(Dispatchers.IO) {
        if (!current()) return@withContext Outcome(false, CLOSED)
        if (!RememberedRemoteLogin(app).rememberingEnabled()) return@withContext Outcome(false, tr("recovery_sign_ins.remembering_sign_ins_is_off_here_turn",
            "Remembering sign-ins is off here. Turn it on first."))
        if (saved(server)) return@withContext Outcome(false, ALREADY)
        try {
            val found = reachable(server, current)
            if (!current()) Outcome(false, CLOSED)
            else if (!found) Outcome(false, tr("recovery_sign_ins.the_folder_was_not_found_on_that",
                "The folder was not found on that server. Nothing was saved."))
            else if (restored.add(server)) Outcome(true, tr("recovery_sign_ins.signed_in_and_saved_choose_it_where",
                "Signed in and saved. Choose it where you set up a delivery or a server folder."))
            else Outcome(false, tr("recovery_sign_ins.signed_in_but_it_could_not_be_2", "Signed in, but it could not be saved."))
        } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) {
            Outcome(false, tr("recovery_sign_ins.could_not_sign_in_to_that_folder", "Could not sign in to that folder. Nothing was saved."))
        }
    }

    private fun reachable(server: RecoveryFile.Server, current: () -> Boolean): Boolean {
        val dav = LocalFolderDeliveries.DavRoute.of(server.route)
        val place = dav?.place(server.password)
        if (place is FtpsPlace) return LocalFolderDeliveries.ftps(place, current).use { it.kind(place.root) == FtpsClient.Kind.FOLDER }
        if (dav != null) return WebDavReadTree(place as? WebDavPlace ?: return false, WebDavReadRoutes.server(), current).root() != null
        val sftp = SftpReadRoutes.place(server.route) ?: return false
        if (!current()) return false
        return LocalFolderDeliveries.open(sftp, server.password).use { session ->
            SftpReadTree(sftp, session.route, { current() && session.live() }, session.login).use { it.root() != null }
        }
    }

    /** The same as typing it into Discover, which reads it when it is next used. Off the main thread. */
    fun restore(source: RecoveryFile.Source, current: () -> Boolean = { true }): Outcome {
        if (!current()) return Outcome(false, CLOSED)
        val signIn = source.header?.let { DownloadSignIn(DownloadSignIn.origin(source.url) ?: return Outcome(false, tr("recovery_sign_ins.this_address_cannot_be_used",
            "This address cannot be used.")),
            DownloadSignIn.Kind.HEADER, it.name, it.value, it.expiresAt) }
        return when (val result = sources.add(source.label, source.url, kind = source.kind, apiKey = source.apiKey, signIn = signIn, prowlarrBase = source.prowlarrBase)) {
            is FeedSubscriptionStore.Saved.Persisted -> Outcome(true, tr("recovery_sign_ins.saved_discover_checks_it_when_it_next",
                "Saved. Discover checks it when it next uses it."))
            is FeedSubscriptionStore.Saved.MemoryOnly -> Outcome(true, tr("recovery_sign_ins.added_but_this_device_could_not_save",
                "Added, but this device could not save it. It is gone when Chunks closes."))
            is FeedSubscriptionStore.Saved.Refused -> Outcome(false, result.message)
        }
    }

    companion object {
        val CLOSED: String get() = tr("recovery_sign_ins.not_saved_because_chunks_left_the_screen", "Not saved, because Chunks left the screen.")
        val ALREADY: String get() = tr("recovery_sign_ins.already_saved_here_it_was_not_changed", "Already saved here. It was not changed.")
    }
}
