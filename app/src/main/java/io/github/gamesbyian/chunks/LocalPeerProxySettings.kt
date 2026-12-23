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
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    fun set(proxy: LocalPeerProxy?): Boolean
    fun observed(): List<LocalTransferStatus>
}

internal fun LocalTorrentEngine.peerProxyAccess() = object : LocalPeerProxyAccess {
    override fun current() = peerProxy()
    override fun set(proxy: LocalPeerProxy?) = setPeerProxy(proxy)
    override fun observed() = list()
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
        if (dhtOn) return Result.Refused("Turn off DHT first: DHT cannot go through a proxy, so it stays off while one is set.")
        if (engine == null) {
            return if (journal.write(proxy)) Result.Applied("Saved. From the start: ${route(proxy)}")
            else Result.Refused("The proxy could not be saved, so nothing was changed.")
        }
        if (engine.observed().any { !it.stopped })
            return Result.Refused("Pause every transfer on this device first: connections already open would keep going direct.")
        if (!engine.set(proxy)) {
            // Not confirmed: keep it applied (never direct) only if it was already the saved proxy; otherwise restore.
            restore(engine, journal)
            return Result.Refused("The engine did not confirm the proxy, so nothing was saved.")
        }
        if (!journal.write(proxy)) {
            restore(engine, journal)
            return Result.Refused("The proxy could not be saved, so the engine was set back.")
        }
        return Result.Applied("The engine confirms this route. ${route(proxy)}")
    }

    /** Stopping is saved first, so a failed engine change leaves this device proxied (the safer side) until restart. */
    fun stop(engine: LocalPeerProxyAccess?, journal: LocalPeerProxyJournal): Result {
        if (!journal.write(null)) return Result.Refused("The change could not be saved; the proxy is still in use.")
        if (engine == null || engine.current() == null) return Result.Applied("Connections will go direct.")
        return if (engine.set(null)) Result.Applied("Connections now go direct, as the engine reports.")
        else Result.Refused("Saved, but the engine did not confirm. The proxy stays in use until Chunks restarts.")
    }

    private fun restore(engine: LocalPeerProxyAccess, journal: LocalPeerProxyJournal) {
        val saved = runCatching { startProxy(journal) }.getOrDefault(LocalPeerProxy.UNREACHABLE)
        runCatching { engine.set(saved) }
    }

    /** Which connections use the proxy, and which the person left direct. */
    fun route(proxy: LocalPeerProxy): String = when (proxy.carries) {
        LocalPeerProxy.Carries.ALL -> "Peers, web seeds and trackers go only through ${address(proxy)}." + udpSkipped(proxy)
        LocalPeerProxy.Carries.PEERS -> "Peers and web seeds go only through ${address(proxy)}. Trackers are reached " +
            "directly and see this device's own address."
        LocalPeerProxy.Carries.TRACKERS -> "Trackers are reached only through ${address(proxy)}. Peers and web seeds connect " +
            "directly and see this device's own address." + udpSkipped(proxy)
    }

    private fun udpSkipped(proxy: LocalPeerProxy) =
        if (proxy.kind == LocalPeerProxy.Kind.HTTP) " UDP trackers are skipped." else ""

    fun carriesName(carries: LocalPeerProxy.Carries) = when (carries) {
        LocalPeerProxy.Carries.ALL -> "Peers and trackers"
        LocalPeerProxy.Carries.PEERS -> "Peers only; trackers directly"
        LocalPeerProxy.Carries.TRACKERS -> "Trackers only; peers directly"
    }

    fun address(proxy: LocalPeerProxy): String =
        (if (':' in proxy.host) "[${proxy.host}]" else proxy.host) + ":${proxy.port}"

    fun kindName(kind: LocalPeerProxy.Kind) = when (kind) {
        LocalPeerProxy.Kind.SOCKS5 -> "SOCKS5"
        LocalPeerProxy.Kind.HTTP -> "HTTP"
    }

    fun describe(saved: SavedPeerProxy?) = when (saved) {
        null -> "Not set: peers and trackers are reached directly."
        is SavedPeerProxy.Usable -> "Set: ${kindName(saved.proxy.kind)} proxy ${address(saved.proxy)}" +
            (if (saved.proxy.username != null) " with sign-in. " else ". ") + route(saved.proxy)
        is SavedPeerProxy.Unreadable -> "Set to ${saved.host}:${saved.port}, but its sign-in cannot be read on this device. " +
            "Nothing connects until you enter it again or stop using the proxy."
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
                "Proxy-Authorization: Basic " + java.util.Base64.getEncoder()
                    .encodeToString("$it:${proxy.password}".toByteArray(Charsets.UTF_8)) + "\r\n"
            }.orEmpty()
            val host = LocalPeerProxySettings.address(proxy)
            socket.getOutputStream().write("OPTIONS * HTTP/1.1\r\nHost: $host\r\n${auth}Connection: close\r\n\r\n"
                .toByteArray(Charsets.ISO_8859_1))
            socket.getOutputStream().flush()
            val status = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1).readLine().orEmpty()
            val code = Regex("^HTTP/1\\.[01] (\\d{3})").find(status)?.groupValues?.get(1)?.toInt()
            when {
                code == null -> "That address answered, but not as an HTTP proxy."
                code == 407 && proxy.username != null -> "The proxy did not accept this username and password."
                code == 407 -> "The proxy requires a sign-in."
                proxy.username != null -> "The proxy answered. It may check the sign-in only when a transfer connects " +
                    "through it. No connection was made through it."
                else -> "The proxy answered without asking for a sign-in. No connection was made through it."
            }
        }
    } catch (_: java.net.SocketTimeoutException) { "The proxy did not answer in time." }
    catch (_: Exception) { "Could not reach the proxy at ${proxy.host}:${proxy.port}." }

    private fun testSocks5(proxy: LocalPeerProxy, timeoutMs: Int): String = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(proxy.host, proxy.port), timeoutMs)
            socket.soTimeout = timeoutMs
            val out = socket.getOutputStream(); val input = DataInputStream(socket.getInputStream())
            val method = if (proxy.username != null) 2 else 0
            out.write(byteArrayOf(5, 1, method.toByte())); out.flush()
            if (input.readUnsignedByte() != 5) return "That address answered, but not as a SOCKS5 proxy."
            when (input.readUnsignedByte()) {
                method -> {}
                0xff -> return if (method == 2) "The proxy does not accept a username and password."
                    else "The proxy requires a sign-in."
                else -> return "The proxy asked for a sign-in method Chunks does not support."
            }
            if (method == 2) {
                val u = proxy.username!!.toByteArray(Charsets.UTF_8); val p = proxy.password!!.toByteArray(Charsets.UTF_8)
                out.write(byteArrayOf(1, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p); out.flush()
                input.readUnsignedByte()
                if (input.readUnsignedByte() != 0) return "The proxy refused this username and password."
                "The proxy answered and accepted the sign-in. No connection was made through it."
            } else "The proxy answered without a sign-in. No connection was made through it."
        }
    } catch (_: java.net.SocketTimeoutException) { "The proxy did not answer in time." }
    catch (_: Exception) { "Could not reach the proxy at ${proxy.host}:${proxy.port}." }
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
        if (!LocalPeerProxy.valid(h, p)) { message = "Enter the proxy's address and a port from 1 to 65535."; return null }
        if ((u == null) != password.isEmpty()) { message = "Enter both a username and a password, or neither."; return null }
        return runCatching { LocalPeerProxy(h, p, u, password.takeIf { u != null }, kind, carries) }
            .getOrElse { message = "That username or password is too long."; null }
    }
    fun run(changesSaved: Boolean = true, work: () -> LocalPeerProxySettings.Result) {
        val hadCopy = copyOwner != null
        copyOwner = null
        busy = true; message = null
        scope.launch {
            val result = io<LocalPeerProxySettings.Result>(
                LocalPeerProxySettings.Result.Refused("The proxy setting could not be confirmed."), work)
            message = result.text()
            readSaved(allowCopy = if (changesSaved) result is LocalPeerProxySettings.Result.Applied else hadCopy)
            busy = false
        }
    }
    Column(Modifier.fillMaxWidth().testTag(PEER_PROXY_TAG), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Peer proxy", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Text("Optional. Covers this device's peer connections and tracker announces only. What it carries never goes " +
            "direct: if the proxy stops, those connections wait. While it is set, incoming peers, DHT, local discovery and port mapping stay off. " +
            "Not covered: downloading .torrent files or links you add, Discover feeds and indexers, artwork lookups, " +
            "remote clients and media managers. A proxy is not anonymity on its own." +
            " Chunks disables the local network tracker while a peer proxy is on. The separate HTTPS connection carries completion webhooks.",
            style = MaterialTheme.typography.bodySmall)
        Text("SOCKS5 carries peers and every tracker. HTTP carries peers and web trackers through CONNECT; it cannot " +
            "carry UDP trackers, so they are skipped. A sign-in is sent to the proxy unencrypted. Not offered: SOCKS4, " +
            "proxies reached over HTTPS, and Tor or I2P.", style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("$PEER_PROXY_TAG.kinds"))
        Column(Modifier.selectableGroup()) {
            LocalPeerProxy.Kind.entries.forEach { option ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .selectable(selected = kind == option, enabled = !busy, role = Role.RadioButton) { kind = option }
                    .testTag("$PEER_PROXY_TAG.kind.${option.name.lowercase()}"),
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = kind == option, onClick = null, enabled = !busy)
                    Text(if (option == LocalPeerProxy.Kind.HTTP) "HTTP (CONNECT)" else "SOCKS5",
                        style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 12.dp))
                }
            }
        }
        LocalPeerProxyCarriesChoice(carries, !busy) { carries = it }
        if (loaded) {
            val state = if (savedReadable) LocalPeerProxySettings.describe(saved) else "Saved proxy settings are unavailable."
            val owner = copyOwner
            val proxy = (saved as? SavedPeerProxy.Usable)?.proxy
            Column(Modifier.testTag("$PEER_PROXY_TAG.state")) {
                if (owner != null && proxy != null && !busy) {
                    CopyableClientSettingValues(owner, displayed = listOf(state),
                        complete = listOf(LocalPeerProxySettings.address(proxy)), copyLabel = "Copy saved proxy address",
                        current = { !busy && copyOwner === owner })
                } else {
                    Text(state, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        OutlinedTextField(host, { host = it }, label = { Text("Proxy address") }, singleLine = true, enabled = !busy,
            modifier = Modifier.fillMaxWidth().testTag("$PEER_PROXY_TAG.host"))
        OutlinedTextField(portText, { portText = it.filter(Char::isDigit).take(5) }, label = { Text("Port") }, singleLine = true,
            enabled = !busy, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth().testTag("$PEER_PROXY_TAG.port"))
        OutlinedTextField(user, { user = it }, label = { Text("Username (optional)") }, singleLine = true, enabled = !busy,
            modifier = Modifier.fillMaxWidth().testTag("$PEER_PROXY_TAG.user"))
        SecurePasswordInput(password, { password = it }, label = "Password (optional)",
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().testTag("$PEER_PROXY_TAG.password"))
        OutlinedButton(onClick = {
            draft()?.let { proxy -> run(changesSaved = false) { LocalPeerProxySettings.Result.Applied(port.test(proxy)) } }
        }, enabled = loaded && !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$PEER_PROXY_TAG.test")) { Text("Test proxy") }
        Button(onClick = { draft()?.let { p -> run { port.use(p) } } }, enabled = loaded && !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$PEER_PROXY_TAG.use")) { Text("Use this proxy") }
        if (saved != null) OutlinedButton(onClick = { run { port.stop() } }, enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$PEER_PROXY_TAG.stop")) { Text("Stop using the proxy") }
        if (busy) Text("Working…", style = MaterialTheme.typography.bodySmall)
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$PEER_PROXY_TAG.message")) }
    }
}

@Composable
private fun LocalPeerProxyCarriesChoice(chosen: LocalPeerProxy.Carries, enabled: Boolean, choose: (LocalPeerProxy.Carries) -> Unit) {
    Text("What the proxy carries", style = MaterialTheme.typography.titleSmall)
    Column(Modifier.selectableGroup()) {
        LocalPeerProxy.Carries.entries.forEach { option ->
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .selectable(selected = chosen == option, enabled = enabled, role = Role.RadioButton) { choose(option) }
                .testTag("$PEER_PROXY_TAG.carries.${option.name.lowercase()}"),
                verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = chosen == option, onClick = null, enabled = enabled)
                Text(LocalPeerProxySettings.carriesName(option), style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(start = 12.dp))
            }
        }
    }
    if (chosen != LocalPeerProxy.Carries.ALL) Text("The other kind connects directly, so whoever it reaches sees this " +
        "device's own address.",
        style = MaterialTheme.typography.bodySmall)
}

private fun LocalPeerProxySettings.Result.text() = when (this) {
    is LocalPeerProxySettings.Result.Applied -> message
    is LocalPeerProxySettings.Result.Refused -> reason
}
