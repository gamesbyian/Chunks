package io.github.gamesbyian.chunks

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.ClientAccount
import io.github.gamesbyian.chunks.rpc.ClientRoute
import io.github.gamesbyian.chunks.rpc.ClientRouteLookup
import io.github.gamesbyian.chunks.rpc.ClientRouteSource
import io.github.gamesbyian.chunks.rpc.ClientTrusts
import io.github.gamesbyian.chunks.rpc.TransportFailure
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * O072: the proxy each remote client's server is reached through, one per exact https address and shared by its
 * accounts. A record that cannot be read stops that server's connections; it never falls back to a direct one.
 */
internal class ClientProxyStore internal constructor(context: Context) : ClientRouteSource {
    private val prefs = context.applicationContext.getSharedPreferences("chunks_client_proxies_v1", Context.MODE_PRIVATE)

    override fun lookup(origin: String): ClientRouteLookup = synchronized(routeLock) {
        if (failedOrigins[prefs]?.contains(origin) == true) ClientRouteLookup.Unreadable else readRoute(origin)
    }

    private fun readRoute(origin: String): ClientRouteLookup = try {
        val text = prefs.getString(origin, null)
        when {
            text != null -> ClientRoute.parse(text)?.let(ClientRouteLookup::Saved) ?: ClientRouteLookup.Unreadable
            prefs.contains(origin) -> ClientRouteLookup.Unreadable
            else -> ClientRouteLookup.None
        }
    } catch (_: RuntimeException) { ClientRouteLookup.Unreadable }

    /** Keep the exact origin blocked until its route change has both committed and read back. */
    fun save(origin: String, route: ClientRoute): Boolean = update(origin, route)
    fun remove(origin: String): Boolean = update(origin, null)

    private fun update(origin: String, route: ClientRoute?): Boolean = synchronized(routeLock) {
        val expected = route?.let(ClientRouteLookup::Saved) ?: ClientRouteLookup.None
        val confirmed = try {
            val edit = prefs.edit()
            if (route == null) edit.remove(origin) else edit.putString(origin, route.text)
            edit.commit() && readRoute(origin) == expected
        } catch (_: RuntimeException) { false }
        // Android may expose the new in-process value even when it cannot confirm the disk write.
        if (confirmed) {
            failedOrigins[prefs]?.let { pending ->
                pending.remove(origin)
                if (pending.isEmpty()) failedOrigins.remove(prefs)
            }
        } else failedOrigins.getOrPut(prefs) { mutableSetOf() }.add(origin)
        confirmed
    }

    fun origins(): List<String> = synchronized(routeLock) {
        (prefs.all.keys + failedOrigins[prefs].orEmpty()).sorted()
    }

    override fun covers(host: String): Boolean {
        val wanted = ClientAccount.of(if (':' in host && !host.startsWith("[")) "[$host]" else host, "")
            ?.origin?.substringBeforeLast(':') ?: return false
        fun matches(origin: String) = origin.substringBeforeLast(':') == wanted
        return synchronized(routeLock) {
            try {
                failedOrigins[prefs].orEmpty().any(::matches) || prefs.all.keys.any(::matches)
            } catch (_: RuntimeException) { true }
        }
    }

    companion object {
        private val routeLock = Any()
        private val failedOrigins = java.util.WeakHashMap<SharedPreferences, MutableSet<String>>()
        @Volatile private var instance: ClientProxyStore? = null
        fun shared(context: Context): ClientProxyStore =
            instance ?: synchronized(this) { instance ?: ClientProxyStore(context).also { instance = it } }
    }
}

internal object ClientProxy {
    fun describe(found: ClientRouteLookup?): String = when (found) {
        null -> "Reading the saved proxy…"
        ClientRouteLookup.None -> "No proxy is set for this client."
        ClientRouteLookup.Unreadable -> "The saved proxy cannot be read, so Chunks does not connect. Remove it or save a new one."
        is ClientRouteLookup.Saved -> "Connects only through ${found.route.text}."
    }

    fun problem(error: Exception): String = "The client was not reached through this proxy. Nothing was saved. " + when (error) {
        is IOException -> when (TransportFailure.stageOf(error)) {
            TransportFailure.Stage.TLS_CERTIFICATE, TransportFailure.Stage.TLS_CHANGED ->
                "The certificate shown was refused. If the client uses its own, accept it under Private certificate first."
            TransportFailure.Stage.REFUSED, TransportFailure.Stage.TIMEOUT, TransportFailure.Stage.NO_ROUTE ->
                "The proxy or the client did not accept the connection."
            else -> "Check the proxy's address, type and sign-in, and that it allows this client's address and port."
        }
        else -> ""
    }
}

internal const val CLIENT_PROXY_TAG = "chunks.connection.proxy"

/** In the connection form: the proxy this address is reached through. */
@Composable
internal fun ClientProxySection(address: String, name: String, enabled: Boolean) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = !open }, modifier = Modifier.heightIn(min = 48.dp).testTag("$CLIENT_PROXY_TAG.open")) {
        Text(if (open) "Close proxy for this client" else "Proxy for this client")
    }
    if (open) ClientProxyForm(ClientAccount.of(address, name).takeIf { address.isNotBlank() }, enabled)
}

@Composable
internal fun ClientProxyForm(account: ClientAccount?, enabled: Boolean,
                             check: (ClientAccount, ClientRoute) -> String = ClientTrusts::check) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var saved by remember(account) { mutableStateOf<ClientRouteLookup?>(null) }
    var others by remember { mutableStateOf<List<String>>(emptyList()) }
    var typed by remember(account) { mutableStateOf("") }
    var reviewed by remember(account) { mutableStateOf<Pair<ClientRoute, String>?>(null) }
    var message by remember(account) { mutableStateOf<String?>(null) }
    var busy by remember(account) { mutableStateOf(false) }
    suspend fun refresh() = withContext(Dispatchers.IO) {
        val store = ClientProxyStore.shared(context)
        account?.let { store.lookup(it.origin) } to store.origins()
    }.let { saved = it.first; others = it.second }
    LaunchedEffect(account) { refresh() }
    fun run(work: suspend () -> String?) {
        if (busy) return
        busy = true; message = null; reviewed = null
        scope.launch {
            message = try { withContext(Dispatchers.IO) { work() } }
                catch (cancel: CancellationException) { throw cancel }
                catch (error: Exception) { ClientProxy.problem(error) }
            refresh()
            busy = false
        }
    }
    val ready = enabled && !busy && account != null
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Sends everything Chunks asks this client, including background checks, through one proxy. If the proxy fails, " +
            "Chunks does not connect directly. The proxy sees the client's address but not your login or data. Copies that use " +
            "the server's torrent port, and SFTP or WebDAV files, are not covered.", style = MaterialTheme.typography.bodySmall)
        Text(if (account == null) "Enter the client's https:// address first." else ClientProxy.describe(saved),
            modifier = Modifier.testTag("$CLIENT_PROXY_TAG.saved"))
        OutlinedTextField(typed, { typed = it.take(300); reviewed = null; message = null }, label = { Text("Proxy address") },
            supportingText = { Text("http://address:port or socks5://address:port. Enter a sign-in separately below.") },
            enabled = ready, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("$CLIENT_PROXY_TAG.address"))
        val signedIn = ClientRoute.parse(typed) ?: (saved as? ClientRouteLookup.Saved)?.route
        ProxySignInSection(listOfNotNull(signedIn?.text), ready)
        Button(onClick = {
            val target = account
            val route = ClientRoute.parse(typed)
            if (route == null) message = "Enter a proxy as http://address:port or socks5://address:port, without a sign-in in the address."
            else if (target != null) run { val seen = check(target, route); reviewed = route to seen; null }
        }, enabled = ready && typed.isNotBlank(), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$CLIENT_PROXY_TAG.check")) {
            Text(if (busy) "Checking…" else "Check this proxy")
        }
        reviewed?.let { (route, seen) ->
            Text("Reached the client through ${route.text}. Its certificate is for $seen. No login was sent.",
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            Button(onClick = {
                val origin = account?.origin
                if (origin != null) run {
                    if (ClientProxyStore.shared(context).save(origin, route)) "Saved. Every new connection to this client uses it."
                    else "The proxy could not be saved."
                }
            }, enabled = ready, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$CLIENT_PROXY_TAG.accept")) {
                Text("Always use this proxy for this client")
            }
        }
        message?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$CLIENT_PROXY_TAG.message")) }
        others.forEach { origin ->
            TextButton(onClick = {
                run { if (ClientProxyStore.shared(context).remove(origin)) "Removed. New connections go directly." else "The proxy could not be removed." }
            }, enabled = enabled && !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Remove the proxy and connect directly to " + origin.removePrefix("https://"))
            }
        }
    }
}
