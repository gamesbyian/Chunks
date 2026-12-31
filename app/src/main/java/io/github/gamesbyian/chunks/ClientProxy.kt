package io.github.gamesbyian.chunks

import android.content.Context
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
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O072: the proxy each remote client's server is reached through, one per exact https address and shared by its
 * accounts. A record that cannot be read stops that server's connections; it never falls back to a direct one.
 */
internal class ClientProxyStore internal constructor(context: Context) : ClientRouteSource {
    private val records = ClientConnectionRecords(context, "chunks_client_proxies_v1")

    override fun lookup(origin: String): ClientRouteLookup = try {
        val text = records.read(origin)
        if (text == null) ClientRouteLookup.None
        else ClientRoute.parse(text)?.let(ClientRouteLookup::Saved) ?: ClientRouteLookup.Unreadable
    } catch (_: Exception) { ClientRouteLookup.Unreadable }

    /** True only once the exact route record has committed and read back. */
    fun save(origin: String, route: ClientRoute): Boolean = records.write(origin, route.text)
    fun remove(origin: String): Boolean = records.write(origin, null)

    fun origins(): List<String> = records.keys().sorted()

    override fun covers(host: String): Boolean {
        val wanted = ClientAccount.of(if (':' in host && !host.startsWith("[")) "[$host]" else host, "")
            ?.origin?.substringBeforeLast(':') ?: return false
        return try { records.anyKey { it.substringBeforeLast(':') == wanted } }
        catch (_: RuntimeException) { true }
    }

    companion object {
        @Volatile private var instance: ClientProxyStore? = null
        fun shared(context: Context): ClientProxyStore =
            instance ?: synchronized(this) { instance ?: ClientProxyStore(context).also { instance = it } }
    }
}

internal object ClientProxy {
    fun describe(found: ClientRouteLookup?): String = when (found) {
        null -> tr("client_proxy.reading_the_saved_proxy", "Reading the saved proxy…")
        ClientRouteLookup.None -> tr("client_proxy.no_proxy_is_set_for_this_client", "No proxy is set for this client.")
        ClientRouteLookup.Unreadable -> tr("client_proxy.the_saved_proxy_cannot_be_read_so",
            "The saved proxy cannot be read, so Chunks does not connect. Remove it or save a new one.")
        is ClientRouteLookup.Saved -> tr("client_proxy.connects_only_through", "Connects only through {routeText}.", found.route.text)
    }

    fun problem(error: Exception): String = tr("client_proxy.the_client_was_not_reached_through_this",
        "The client was not reached through this proxy. Nothing was saved. {error}",
        when (error) {
        is IOException -> when (TransportFailure.stageOf(error)) {
            TransportFailure.Stage.TLS_CERTIFICATE, TransportFailure.Stage.TLS_CHANGED ->
                tr("client_proxy.the_certificate_shown_was_refused_if_the",
                    "The certificate shown was refused. If the client uses its own, accept it under Private certificate first.")
            TransportFailure.Stage.REFUSED, TransportFailure.Stage.TIMEOUT, TransportFailure.Stage.NO_ROUTE ->
                tr("client_proxy.the_proxy_or_the_client_did_not", "The proxy or the client did not accept the connection.")
            else -> tr("client_proxy.check_the_proxys_address_type_and_sign",
                "Check the proxy's address, type and sign-in, and that it allows this client's address and port.")
        }
        else -> ""
    })
}

internal const val CLIENT_PROXY_TAG = "chunks.connection.proxy"

/** In the connection form: the proxy this address is reached through. */
@Composable
internal fun ClientProxySection(address: String, name: String, enabled: Boolean) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = !open }, modifier = Modifier.heightIn(min = 48.dp).testTag("$CLIENT_PROXY_TAG.open")) {
        Text(if (open) tr("client_proxy.close_proxy_for_this_client", "Close proxy for this client") else tr("client_proxy.proxy_for_this_client", "Proxy for this client"))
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
        Text(tr("client_proxy.sends_everything_chunks_asks_this_client_including",
            "Sends everything Chunks asks this client, including background checks, through one proxy. If the proxy fails, Chunks " +
            "does not connect directly. The proxy sees the client's address but not your login or data. Copies that use the server's " +
            "torrent port, and SFTP or WebDAV files, are not covered."), style = MaterialTheme.typography.bodySmall)
        Text(if (account == null) tr("common.enter_the_clients_https_address_first", "Enter the client's https:// address first.") else ClientProxy.describe(saved),
            modifier = Modifier.testTag("$CLIENT_PROXY_TAG.saved"))
        OutlinedTextField(typed, { typed = it.take(300); reviewed = null; message = null }, label = { Text(tr("common.proxy_address",
            "Proxy address")) },
            supportingText = { Text(tr("client_proxy.http_address_port_or_socks5_address_port",
                "http://address:port or socks5://address:port. Enter a sign-in separately below.")) },
            enabled = ready, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("$CLIENT_PROXY_TAG.address"))
        val signedIn = ClientRoute.parse(typed) ?: (saved as? ClientRouteLookup.Saved)?.route
        ProxySignInSection(listOfNotNull(signedIn?.text), ready)
        Button(onClick = {
            val target = account
            val route = ClientRoute.parse(typed)
            if (route == null) message = tr("client_proxy.enter_a_proxy_as_http_address_port",
                "Enter a proxy as http://address:port or socks5://address:port, without a sign-in in the address.")
            else if (target != null) run { val seen = check(target, route); reviewed = route to seen; null }
        }, enabled = ready && typed.isNotBlank(), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$CLIENT_PROXY_TAG.check")) {
            Text(if (busy) tr("common.checking", "Checking…") else tr("client_proxy.check_this_proxy", "Check this proxy"))
        }
        reviewed?.let { (route, seen) ->
            Text(tr("client_proxy.reached_the_client_through_its_certificate_is",
                "Reached the client through {routeText}. Its certificate is for {seen}. No login was sent.",
                route.text, seen),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            Button(onClick = {
                val origin = account?.origin
                if (origin != null) run {
                    if (ClientProxyStore.shared(context).save(origin, route)) tr("client_proxy.saved_every_new_connection_to_this_client",
                        "Saved. Every new connection to this client uses it.")
                    else tr("client_proxy.the_proxy_could_not_be_saved", "The proxy could not be saved.")
                }
            }, enabled = ready, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$CLIENT_PROXY_TAG.accept")) {
                Text(tr("client_proxy.always_use_this_proxy_for_this_client", "Always use this proxy for this client"))
            }
        }
        message?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$CLIENT_PROXY_TAG.message")) }
        others.forEach { origin ->
            TextButton(onClick = {
                run { if (ClientProxyStore.shared(context).remove(origin)) tr("client_proxy.removed_new_connections_go_directly",
                    "Removed. New connections go directly.") else tr("client_proxy.the_proxy_could_not_be_removed",
                    "The proxy could not be removed.") }
            }, enabled = enabled && !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("client_proxy.remove_the_proxy_and_connect_directly_to",
                    "Remove the proxy and connect directly to {removePrefix}",
                    origin.removePrefix("https://")))
            }
        }
    }
}
