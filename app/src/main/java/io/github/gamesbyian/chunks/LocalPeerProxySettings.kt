package io.github.gamesbyian.chunks

import android.content.Context
import android.util.Base64
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalPeerProxy
import io.github.gamesbyian.chunks.engine.LocalPeerProxyChange
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * F13.01: one optional proxy for This device's peer and tracker connections. O073: SOCKS5 or HTTP (`CONNECT`), the
 * two protocols the engine qualifies; an HTTP proxy cannot carry UDP trackers, so they are skipped while it is set. While it is set nothing goes
 * direct: no listen socket, DHT, uTP, local discovery or port mapping. A saved proxy whose sign-in cannot be
 * unsealed fails closed (an endpoint nothing answers), never direct. Other traffic is named as not covered.
 */
internal sealed interface SavedPeerProxy {
    data class Usable(val proxy: LocalPeerProxy) : SavedPeerProxy
    /** Saved, but its sign-in cannot be read on this device (key lost or record damaged). */
    data class Unreadable(val host: String, val port: Int) : SavedPeerProxy
}

internal interface LocalPeerProxyJournal {
    fun read(): SavedPeerProxy?
    fun write(proxy: LocalPeerProxy?): Boolean
}

internal class LocalPeerProxyStore internal constructor(context: Context, private val keys: SealingKeys) : LocalPeerProxyJournal {
    constructor(context: Context) : this(context, AndroidKeystoreSealingKeys(ALIAS))
    private val prefs = context.applicationContext.getSharedPreferences("chunks_local_peer_proxy_v1", Context.MODE_PRIVATE)

    override fun read(): SavedPeerProxy? {
        val host = prefs.getString(K_HOST, null) ?: return null
        val port = prefs.getInt(K_PORT, 0)
        val user = prefs.getString(K_USER, null)
        val sealed = prefs.getString(K_PASSWORD, null)
        // Saved before O073 without a kind: SOCKS5, the only kind then. An unknown kind fails closed.
        val kind = when (prefs.getString(K_KIND, null)) {
            null, KIND_SOCKS5 -> LocalPeerProxy.Kind.SOCKS5
            KIND_HTTP -> LocalPeerProxy.Kind.HTTP
            else -> return SavedPeerProxy.Unreadable(host, port)
        }
        // O072: saved without a choice, the proxy carries everything. An unknown choice fails closed too.
        val carries = when (val name = prefs.getString(K_CARRIES, null)) {
            null -> LocalPeerProxy.Carries.ALL
            else -> LocalPeerProxy.Carries.entries.firstOrNull { it.name == name } ?: return SavedPeerProxy.Unreadable(host, port)
        }
        if (!LocalPeerProxy.valid(host, port) || (user == null) != (sealed == null)) return SavedPeerProxy.Unreadable(host, port)
        if (user == null) return SavedPeerProxy.Usable(LocalPeerProxy(host, port, kind = kind, carries = carries))
        val password = runCatching {
            val key = checkNotNull(keys.decryptionKey())
            String(SealedBlob.open(key, Base64.decode(sealed, Base64.NO_WRAP)), Charsets.UTF_8)
        }.getOrNull() ?: return SavedPeerProxy.Unreadable(host, port)
        return runCatching { SavedPeerProxy.Usable(LocalPeerProxy(host, port, user, password, kind, carries)) }
            .getOrElse { SavedPeerProxy.Unreadable(host, port) }
    }

    override fun write(proxy: LocalPeerProxy?): Boolean {
        val edit = prefs.edit().clear()
        if (proxy != null) {
            edit.putString(K_HOST, proxy.host).putInt(K_PORT, proxy.port)
                .putString(K_KIND, if (proxy.kind == LocalPeerProxy.Kind.HTTP) KIND_HTTP else KIND_SOCKS5)
            if (proxy.carries != LocalPeerProxy.Carries.ALL) edit.putString(K_CARRIES, proxy.carries.name)
            if (proxy.username != null) {
                val sealed = runCatching { SealedBlob.seal(keys.encryptionKey(), proxy.password!!.toByteArray(Charsets.UTF_8)) }
                    .getOrNull() ?: return false
                edit.putString(K_USER, proxy.username).putString(K_PASSWORD, Base64.encodeToString(sealed, Base64.NO_WRAP))
            }
        }
        return edit.commit()
    }

    private companion object {
        const val ALIAS = "chunks_local_peer_proxy_key_v1"
        const val K_HOST = "host"; const val K_PORT = "port"; const val K_USER = "user"; const val K_PASSWORD = "password"
        const val K_CARRIES = "carries"; const val K_KIND = "kind"; const val KIND_SOCKS5 = "socks5"; const val KIND_HTTP = "http"
    }
}

/** The engine calls the proxy setting needs, so a refused readback can be tested. */
internal interface LocalPeerProxyAccess {
    fun current(): LocalPeerProxy?
    fun set(proxy: LocalPeerProxy?): LocalPeerProxyChange
}

internal fun LocalTorrentEngine.peerProxyAccess() = object : LocalPeerProxyAccess {
    override fun current() = peerProxy()
    override fun set(proxy: LocalPeerProxy?) = setPeerProxy(proxy)
}

internal object LocalPeerProxySettings {
    sealed interface Result {
        data class Applied(val message: String) : Result
        data class Refused(val reason: String) : Result
    }

    /** What the engine starts with: the saved proxy, an unreachable one if it cannot be read, or direct. */
    fun startProxy(journal: LocalPeerProxyJournal): LocalPeerProxy? = when (val saved = runCatching { journal.read() }
        .getOrElse { SavedPeerProxy.Unreadable("", 0) }) {
        null -> null
        is SavedPeerProxy.Usable -> saved.proxy
        is SavedPeerProxy.Unreadable -> LocalPeerProxy.UNREACHABLE
    }

    fun use(engine: LocalPeerProxyAccess?, journal: LocalPeerProxyJournal, proxy: LocalPeerProxy, dhtOn: Boolean): Result {
        if (dhtOn) return Result.Refused(tr("local_peer_proxy_settings.turn_off_dht_first_dht_cannot_go",
            "Turn off DHT first: DHT cannot go through a proxy, so it stays off while one is set."))
        if (engine == null) {
            return if (journal.write(proxy)) Result.Applied(tr("local_peer_proxy_settings.saved_from_the_start",
                "Saved. From the start: {route}",
                route(proxy)))
            else Result.Refused(tr("local_peer_proxy_settings.the_proxy_could_not_be_saved_so",
                "The proxy could not be saved, so nothing was changed."))
        }
        when (engine.set(proxy)) {
            LocalPeerProxyChange.ACTIVE_TRANSFERS ->
                return Result.Refused(tr("local_peer_proxy_settings.pause_every_transfer_on_this_device_first",
                    "Pause every transfer on this device first: connections already open would keep going direct."))
            LocalPeerProxyChange.REFUSED ->
                return Result.Refused(tr("local_peer_proxy_settings.the_engine_did_not_confirm_the_proxy",
                    "The engine did not confirm the proxy, so nothing was saved."))
            LocalPeerProxyChange.UNCONFIRMED -> {
                restore(engine, journal)
                return Result.Refused(tr("local_peer_proxy_settings.the_engine_did_not_confirm_the_proxy",
                    "The engine did not confirm the proxy, so nothing was saved."))
            }
            LocalPeerProxyChange.VERIFIED -> Unit
        }
        if (!journal.write(proxy)) {
            restore(engine, journal)
            return Result.Refused(tr("local_peer_proxy_settings.the_proxy_could_not_be_saved_so_2",
                "The proxy could not be saved, so the engine was set back."))
        }
        return Result.Applied(tr("local_peer_proxy_settings.the_engine_confirms_this_route",
            "The engine confirms this route. {route}",
            route(proxy)))
    }

    /** Save the preference first. The running engine must independently verify the direct route. */
    fun stop(engine: LocalPeerProxyAccess?, journal: LocalPeerProxyJournal): Result {
        if (!journal.write(null)) return Result.Refused(tr("local_peer_proxy_settings.the_change_could_not_be_saved_the",
            "The change could not be saved; the proxy is still in use."))
        if (engine == null || engine.current() == null) return Result.Applied(tr("local_peer_proxy_settings.connections_will_go_direct",
            "Connections will go direct."))
        return if (engine.set(null) == LocalPeerProxyChange.VERIFIED) Result.Applied(tr("local_peer_proxy_settings.connections_now_go_direct_as_the_engine",
            "Connections now go direct, as the engine reports."))
        else Result.Refused(tr("local_peer_proxy_settings.saved_but_the_engine_did_not_confirm",
            "Saved, but the engine did not confirm direct connections. Check the route or restart Chunks."))
    }

    private fun restore(engine: LocalPeerProxyAccess, journal: LocalPeerProxyJournal) {
        val saved = runCatching { startProxy(journal) }.getOrDefault(LocalPeerProxy.UNREACHABLE)
        runCatching { engine.set(saved) }
    }

    /** Which connections use the proxy, and which the person left direct. */
    fun route(proxy: LocalPeerProxy): String = when (proxy.carries) {
        LocalPeerProxy.Carries.ALL -> tr("local_peer_proxy_settings.peers_web_seeds_and_trackers_go_only",
            "Peers, web seeds and trackers go only through {address}.{udpSkipped}",
            address(proxy), udpSkipped(proxy))
        LocalPeerProxy.Carries.PEERS -> tr("local_peer_proxy_settings.peers_and_web_seeds_go_only_through",
            "Peers and web seeds go only through {address}. Trackers are reached directly and see this device's own address.",
            address(proxy))
        LocalPeerProxy.Carries.TRACKERS -> tr("local_peer_proxy_settings.trackers_are_reached_only_through_peers_and",
            "Trackers are reached only through {address}. Peers and web seeds connect directly and see this device's own " +
            "address.{udpSkipped}",
            address(proxy), udpSkipped(proxy))
    }

    private fun udpSkipped(proxy: LocalPeerProxy) =
        if (proxy.kind == LocalPeerProxy.Kind.HTTP) tr("local_peer_proxy_settings.udp_trackers_are_skipped", " UDP trackers are skipped.") else ""

    fun carriesName(carries: LocalPeerProxy.Carries) = when (carries) {
        LocalPeerProxy.Carries.ALL -> tr("local_peer_proxy_settings.peers_and_trackers", "Peers and trackers")
        LocalPeerProxy.Carries.PEERS -> tr("local_peer_proxy_settings.peers_only_trackers_directly", "Peers only; trackers directly")
        LocalPeerProxy.Carries.TRACKERS -> tr("local_peer_proxy_settings.trackers_only_peers_directly", "Trackers only; peers directly")
    }

    fun address(proxy: LocalPeerProxy): String =
        (if (':' in proxy.host) "[${proxy.host}]" else proxy.host) + ":${proxy.port}"

    fun kindName(kind: LocalPeerProxy.Kind) = when (kind) {
        LocalPeerProxy.Kind.SOCKS5 -> "SOCKS5"
        LocalPeerProxy.Kind.HTTP -> "HTTP"
    }

    fun describe(saved: SavedPeerProxy?) = when (saved) {
        null -> tr("local_peer_proxy_settings.not_set_peers_and_trackers_are_reached", "Not set: peers and trackers are reached directly.")
        is SavedPeerProxy.Usable -> tr("local_peer_proxy_settings.set_proxy_with_sign_in",
            "Set: {kindName} proxy {address}{username, select, yes { with sign-in. } other {. }}{route}",
            kindName(saved.proxy.kind), address(saved.proxy), saved.proxy.username != null, route(saved.proxy))
        is SavedPeerProxy.Unreadable -> tr("local_peer_proxy_settings.set_to_but_its_sign_in_cannot",
            "Set to {host}:{port}, but its sign-in cannot be read on this device. Nothing connects until you enter it again or stop " +
            "using the proxy.",
            saved.host, saved.port)
    }
}

/**
 * Asks the proxy only for its greeting and, with a sign-in, checks it. Never asks the proxy to connect anywhere, so
 * no third party is contacted.
 */
internal object LocalPeerProxyProbe {
    fun test(proxy: LocalPeerProxy, timeoutMs: Int = 5_000): String =
        if (proxy.kind == LocalPeerProxy.Kind.HTTP) testHttp(proxy, timeoutMs) else testSocks5(proxy, timeoutMs)

    /**
     * Asks the HTTP proxy about itself (`OPTIONS *`), never to connect anywhere. Many proxies only check a sign-in
     * when asked to connect, so an accepted answer here does not prove the sign-in is right.
     */
    private fun testHttp(proxy: LocalPeerProxy, timeoutMs: Int): String = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(proxy.host, proxy.port), timeoutMs)
            socket.soTimeout = timeoutMs
            val auth = proxy.username?.let {
                "Proxy-Authorization: Basic " + java.util.Base64.getEncoder().encodeToString("$it:${proxy.password}".toByteArray(Charsets.UTF_8)) + "\r\n"
            }.orEmpty()
            val host = LocalPeerProxySettings.address(proxy)
            socket.getOutputStream().write("OPTIONS * HTTP/1.1\r\nHost: $host\r\n${auth}Connection: close\r\n\r\n"
                .toByteArray(Charsets.ISO_8859_1))
            socket.getOutputStream().flush()
            val status = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1).readLine().orEmpty()
            val code = Regex("^HTTP/1\\.[01] (\\d{3})").find(status)?.groupValues?.get(1)?.toInt()
            when {
                code == null -> tr("local_peer_proxy_settings.that_address_answered_but_not_as_an",
                    "That address answered, but not as an HTTP proxy.")
                code == 407 && proxy.username != null -> tr("local_peer_proxy_settings.the_proxy_did_not_accept_this_username",
                    "The proxy did not accept this username and password.")
                code == 407 -> tr("local_peer_proxy_settings.the_proxy_requires_a_sign_in", "The proxy requires a sign-in.")
                proxy.username != null -> tr("local_peer_proxy_settings.the_proxy_answered_it_may_check_the",
                    "The proxy answered. It may check the sign-in only when a transfer connects through it. No connection was made " +
                    "through it.")
                else -> tr("local_peer_proxy_settings.the_proxy_answered_without_asking_for_a",
                    "The proxy answered without asking for a sign-in. No connection was made through it.")
            }
        }
    } catch (_: java.net.SocketTimeoutException) { tr("local_peer_proxy_settings.the_proxy_did_not_answer_in_time",
        "The proxy did not answer in time.") }
    catch (_: Exception) { tr("local_peer_proxy_settings.could_not_reach_the_proxy_at",
        "Could not reach the proxy at {host}:{port}.",
        proxy.host, proxy.port) }

    private fun testSocks5(proxy: LocalPeerProxy, timeoutMs: Int): String = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(proxy.host, proxy.port), timeoutMs)
            socket.soTimeout = timeoutMs
            val out = socket.getOutputStream(); val input = DataInputStream(socket.getInputStream())
            val method = if (proxy.username != null) 2 else 0
            out.write(byteArrayOf(5, 1, method.toByte())); out.flush()
            if (input.readUnsignedByte() != 5) return tr("local_peer_proxy_settings.that_address_answered_but_not_as_a",
                "That address answered, but not as a SOCKS5 proxy.")
            when (input.readUnsignedByte()) {
                method -> {}
                0xff -> return if (method == 2) tr("local_peer_proxy_settings.the_proxy_does_not_accept_a_username",
                    "The proxy does not accept a username and password.")
                    else tr("local_peer_proxy_settings.the_proxy_requires_a_sign_in", "The proxy requires a sign-in.")
                else -> return tr("local_peer_proxy_settings.the_proxy_asked_for_a_sign_in",
                    "The proxy asked for a sign-in method Chunks does not support.")
            }
            if (method == 2) {
                val u = proxy.username!!.toByteArray(Charsets.UTF_8); val p = proxy.password!!.toByteArray(Charsets.UTF_8)
                out.write(byteArrayOf(1, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p); out.flush()
                input.readUnsignedByte()
                if (input.readUnsignedByte() != 0) return tr("local_peer_proxy_settings.the_proxy_refused_this_username_and_password",
                    "The proxy refused this username and password.")
                tr("local_peer_proxy_settings.the_proxy_answered_and_accepted_the_sign",
                    "The proxy answered and accepted the sign-in. No connection was made through it.")
            } else tr("local_peer_proxy_settings.the_proxy_answered_without_a_sign_in",
                "The proxy answered without a sign-in. No connection was made through it.")
        }
    } catch (_: java.net.SocketTimeoutException) { tr("local_peer_proxy_settings.the_proxy_did_not_answer_in_time",
        "The proxy did not answer in time.") }
    catch (_: Exception) { tr("local_peer_proxy_settings.could_not_reach_the_proxy_at",
        "Could not reach the proxy at {host}:{port}.",
        proxy.host, proxy.port) }
}

internal interface LocalPeerProxyPort {
    fun saved(): SavedPeerProxy?
    fun use(proxy: LocalPeerProxy): LocalPeerProxySettings.Result
    fun stop(): LocalPeerProxySettings.Result
    fun test(proxy: LocalPeerProxy): String
}

internal class EngineLocalPeerProxyPort(private val context: Context) : LocalPeerProxyPort {
    private val store get() = LocalPeerProxyStore(context)
    override fun saved() = store.read()
    override fun use(proxy: LocalPeerProxy) = LocalEngineHolder.usePeerProxy(context, proxy)
    override fun stop() = LocalEngineHolder.stopPeerProxy(context)
    override fun test(proxy: LocalPeerProxy) = LocalPeerProxyProbe.test(proxy)
}

internal const val PEER_PROXY_TAG = "chunks.options.peer_proxy"

@Composable
internal fun LocalPeerProxyOptions(portFactory: (Context) -> LocalPeerProxyPort = ::EngineLocalPeerProxyPort) {
    val context = LocalContext.current.applicationContext
    val port = remember(context) { portFactory(context) }
    val scope = rememberCoroutineScope()
    var saved by remember { mutableStateOf<SavedPeerProxy?>(null) }
    var savedReadable by remember { mutableStateOf(false) }
    var copyOwner by remember { mutableStateOf<Any?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var kind by remember { mutableStateOf(LocalPeerProxy.Kind.SOCKS5) }
    var carries by remember { mutableStateOf(LocalPeerProxy.Carries.ALL) }
    var host by remember { mutableStateOf("") }
    var portText by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    suspend fun <T> io(fallback: T, work: () -> T): T = withContext(Dispatchers.IO) {
        try { work() }
        catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (_: Exception) { fallback }
    }
    suspend fun readSaved(allowCopy: Boolean) {
        val read = io<Result<SavedPeerProxy?>?>(null) { Result.success(port.saved()) }
        savedReadable = read != null
        if (read != null) saved = read.getOrThrow()
        copyOwner = if (savedReadable && allowCopy && saved is SavedPeerProxy.Usable) Any() else null
    }
    LaunchedEffect(Unit) {
        readSaved(allowCopy = true)
        when (val s = saved) {
            is SavedPeerProxy.Usable -> {
                kind = s.proxy.kind; carries = s.proxy.carries; host = s.proxy.host; portText = s.proxy.port.toString(); user = s.proxy.username.orEmpty()
            }
            is SavedPeerProxy.Unreadable -> { host = s.host; portText = s.port.toString() }
            null -> {}
        }
        loaded = true
    }
    fun draft(): LocalPeerProxy? {
        val h = host.trim(); val p = portText.trim().toIntOrNull() ?: -1
        val u = user.trim().takeIf { it.isNotEmpty() }
        if (!LocalPeerProxy.valid(h, p)) { message = tr("local_peer_proxy_settings.enter_the_proxys_address_and_a_port",
            "Enter the proxy's address and a port from 1 to 65535."); return null }
        if ((u == null) != password.isEmpty()) { message = tr("local_peer_proxy_settings.enter_both_a_username_and_a_password",
            "Enter both a username and a password, or neither."); return null }
        return runCatching { LocalPeerProxy(h, p, u, password.takeIf { u != null }, kind, carries) }
            .getOrElse { message = tr("local_peer_proxy_settings.that_username_or_password_is_too_long",
                "That username or password is too long."); null }
    }
    fun run(changesSaved: Boolean = true, work: () -> LocalPeerProxySettings.Result) {
        val hadCopy = copyOwner != null
        copyOwner = null
        busy = true; message = null
        scope.launch {
            val result = io<LocalPeerProxySettings.Result>(
                LocalPeerProxySettings.Result.Refused(tr("local_peer_proxy_settings.the_proxy_setting_could_not_be_confirmed",
                    "The proxy setting could not be confirmed.")), work)
            message = result.text()
            readSaved(allowCopy = if (changesSaved) result is LocalPeerProxySettings.Result.Applied else hadCopy)
            busy = false
        }
    }
    Column(Modifier.fillMaxWidth().testTag(PEER_PROXY_TAG), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("common.peer_proxy", "Peer proxy"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Text(tr("local_peer_proxy_settings.optional_covers_this_devices_peer_connections_and",
            "Optional. Covers this device's peer connections and tracker announces only. What it carries never goes direct: if the " +
            "proxy stops, those connections wait. While it is set, incoming peers, DHT, local discovery and port mapping stay off. " +
            "Not covered: downloading .torrent files or links you add, Discover feeds and indexers, artwork lookups, remote clients " +
            "and media managers. A proxy is not anonymity on its own. Chunks disables the local network tracker while a peer proxy is " +
            "on. The separate HTTPS connection carries completion webhooks."),
            style = MaterialTheme.typography.bodySmall)
        Text(tr("local_peer_proxy_settings.socks5_carries_peers_and_every_tracker_http",
            "SOCKS5 carries peers and every tracker. HTTP carries peers and web trackers through CONNECT; it cannot carry UDP " +
            "trackers, so they are skipped. A sign-in is sent to the proxy unencrypted. Not offered: SOCKS4, proxies reached over " +
            "HTTPS, and Tor or I2P."), style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("$PEER_PROXY_TAG.kinds"))
        Column(Modifier.selectableGroup()) {
            LocalPeerProxy.Kind.entries.forEach { option ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .selectable(selected = kind == option, enabled = !busy, role = Role.RadioButton) { kind = option }
                    .testTag("$PEER_PROXY_TAG.kind.${option.name.lowercase()}"),
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton("LocalPeerProxySettings.1", selected = kind == option, onClick = null, enabled = !busy)
                    Text(if (option == LocalPeerProxy.Kind.HTTP) tr("local_peer_proxy_settings.http_connect", "HTTP (CONNECT)") else "SOCKS5",
                        style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 12.dp))
                }
            }
        }
        LocalPeerProxyCarriesChoice(carries, !busy) { carries = it }
        if (loaded) {
            val state = if (savedReadable) LocalPeerProxySettings.describe(saved) else tr("local_peer_proxy_settings.saved_proxy_settings_are_unavailable",
                "Saved proxy settings are unavailable.")
            val owner = copyOwner
            val proxy = (saved as? SavedPeerProxy.Usable)?.proxy
            Column(Modifier.testTag("$PEER_PROXY_TAG.state")) {
                if (owner != null && proxy != null && !busy) {
                    CopyableClientSettingValues(owner, displayed = listOf(state),
                        complete = listOf(LocalPeerProxySettings.address(proxy)), copyLabel = tr("local_peer_proxy_settings.copy_saved_proxy_address",
                            "Copy saved proxy address"),
                        current = { !busy && copyOwner === owner })
                } else {
                    Text(state, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        OutlinedTextField(host, { host = it }, label = { Text(tr("common.proxy_address", "Proxy address")) }, singleLine = true, enabled = !busy,
            modifier = Modifier.fillMaxWidth().testTag("$PEER_PROXY_TAG.host"))
        OutlinedTextField(portText, { portText = it.filter(Char::isDigit).take(5) }, label = { Text(tr("common.port", "Port")) }, singleLine = true,
            enabled = !busy, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth().testTag("$PEER_PROXY_TAG.port"))
        OutlinedTextField(user, { user = it }, label = { Text(tr("local_peer_proxy_settings.username_optional", "Username (optional)")) }, singleLine = true, enabled = !busy,
            modifier = Modifier.fillMaxWidth().testTag("$PEER_PROXY_TAG.user"))
        SecurePasswordInput(password, { password = it }, label = tr("local_peer_proxy_settings.password_optional", "Password (optional)"),
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().testTag("$PEER_PROXY_TAG.password"))
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(onClick = {
                draft()?.let { proxy -> run(changesSaved = false) { LocalPeerProxySettings.Result.Applied(port.test(proxy)) } }
            }, enabled = loaded && !busy,
                modifier = place.testTag("$PEER_PROXY_TAG.test")) { Text(tr("local_peer_proxy_settings.test_proxy", "Test proxy")) }
            Button(onClick = { draft()?.let { p -> run { port.use(p) } } }, enabled = loaded && !busy,
                modifier = place.testTag("$PEER_PROXY_TAG.use")) { Text(tr("local_peer_proxy_settings.use_this_proxy", "Use this proxy")) }
            if (saved != null) OutlinedButton(onClick = { run { port.stop() } }, enabled = !busy,
                modifier = place.testTag("$PEER_PROXY_TAG.stop")) { Text(tr("local_peer_proxy_settings.stop_using_the_proxy",
                    "Stop using the proxy")) }
        }
        if (busy) Text(tr("common.working", "Working…"), style = MaterialTheme.typography.bodySmall)
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$PEER_PROXY_TAG.message")) }
    }
}

@Composable
private fun LocalPeerProxyCarriesChoice(chosen: LocalPeerProxy.Carries, enabled: Boolean, choose: (LocalPeerProxy.Carries) -> Unit) {
    Text(tr("local_peer_proxy_settings.what_the_proxy_carries", "What the proxy carries"), style = MaterialTheme.typography.titleSmall)
    Column(Modifier.selectableGroup()) {
        LocalPeerProxy.Carries.entries.forEach { option ->
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .selectable(selected = chosen == option, enabled = enabled, role = Role.RadioButton) { choose(option) }
                .testTag("$PEER_PROXY_TAG.carries.${option.name.lowercase()}"),
                verticalAlignment = Alignment.CenterVertically) {
                RadioButton("LocalPeerProxySettings.2", selected = chosen == option, onClick = null, enabled = enabled)
                Text(LocalPeerProxySettings.carriesName(option), style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(start = 12.dp))
            }
        }
    }
    if (chosen != LocalPeerProxy.Carries.ALL) Text(tr("local_peer_proxy_settings.the_other_kind_connects_directly_so_whoever",
        "The other kind connects directly, so whoever it reaches sees this device's own address."),
        style = MaterialTheme.typography.bodySmall)
}

private fun LocalPeerProxySettings.Result.text() = when (this) {
    is LocalPeerProxySettings.Result.Applied -> message
    is LocalPeerProxySettings.Result.Refused -> reason
}
