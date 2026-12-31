package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import android.content.Context
import android.util.Base64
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
import io.github.gamesbyian.chunks.rpc.ProxySignIn
import io.github.gamesbyian.chunks.rpc.ProxySignInLookup
import io.github.gamesbyian.chunks.rpc.ProxySignInSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Sign-ins for proxies, each sealed on this device and readable only for the exact proxy it was saved for. */
internal class ProxySignInStore internal constructor(context: Context, private val keys: SealingKeys) : ProxySignInSource {
    private val app = context.applicationContext
    private val prefs by lazy { app.getSharedPreferences("chunks_proxy_sign_ins_v1", Context.MODE_PRIVATE) }

    @Synchronized
    override fun lookup(endpoint: String): ProxySignInLookup = runCatching<ProxySignInLookup> {
        if (!prefs.contains(endpoint)) return@runCatching ProxySignInLookup.None
        val parts = String(SealedBlob.open(requireNotNull(keys.decryptionKey()),
            Base64.decode(requireNotNull(prefs.getString(endpoint, null)), Base64.NO_WRAP)), Charsets.UTF_8).split('\n')
        require(parts.size == 3 && parts[0] == endpoint)
        ProxySignInLookup.Saved(requireNotNull(ProxySignIn.of(parts[1], parts[2])))
    }.getOrDefault(ProxySignInLookup.Unreadable)

    /** True only after the sign-in reads back exactly. */
    @Synchronized
    fun save(endpoint: String, signIn: ProxySignIn): Boolean = runCatching {
        val sealed = SealedBlob.seal(keys.encryptionKey(), "$endpoint\n${signIn.user}\n${signIn.password}".toByteArray(Charsets.UTF_8))
        prefs.edit().putString(endpoint, Base64.encodeToString(sealed, Base64.NO_WRAP)).commit() &&
            (lookup(endpoint) as? ProxySignInLookup.Saved)?.signIn == signIn
    }.getOrDefault(false)

    @Synchronized
    fun remove(endpoint: String): Boolean = prefs.edit().remove(endpoint).commit() && !prefs.contains(endpoint).also {
        if (prefs.all.isEmpty()) runCatching { keys.erase() }
    }

    @Synchronized
    fun endpoints(): List<String> = prefs.all.keys.sorted()

    companion object {
        @Volatile private var instance: ProxySignInStore? = null
        fun shared(context: Context): ProxySignInStore = instance ?: synchronized(this) {
            instance ?: ProxySignInStore(context, AndroidKeystoreSealingKeys("chunks_proxy_sign_ins_v1")).also { instance = it }
        }
    }
}

internal const val PROXY_SIGN_IN_TAG = "chunks.proxy.signin"

/** Sign-in for each proxy in [endpoints], and a way to remove any other that is still saved. */
@Composable
internal fun ProxySignInSection(endpoints: List<String>, enabled: Boolean,
                                store: ProxySignInStore = ProxySignInStore.shared(LocalContext.current)) {
    var saved by remember(store) { mutableStateOf<Map<String, String>?>(null) }
    var revision by remember { mutableStateOf(0) }
    LaunchedEffect(store, endpoints, revision) {
        saved = withContext(Dispatchers.IO) {
            store.endpoints().associateWith { endpoint -> when (val found = store.lookup(endpoint)) {
                is ProxySignInLookup.Saved -> tr("proxy_sign_in_store.signs_in_to_as",
                    "Signs in to {endpoint} as {user}.",
                    endpoint, found.signIn.user)
                else -> tr("proxy_sign_in_store.the_sign_in_for_cannot_be_read",
                    "The sign-in for {endpoint} cannot be read, so that proxy is not used. Remove it or save a new one.",
                    endpoint)
            } }
        }
    }
    val known = saved ?: return
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        endpoints.forEach { endpoint -> androidx.compose.runtime.key(endpoint) {
            ProxySignInRow(endpoint, known[endpoint], enabled, store) { revision++ }
        } }
        known.keys.filter { it !in endpoints }.forEach { endpoint -> androidx.compose.runtime.key(endpoint) {
            RemoveProxySignIn(endpoint, enabled, store) { revision++ }
        } }
    }
}

@Composable
private fun RemoveProxySignIn(endpoint: String, enabled: Boolean, store: ProxySignInStore, changed: () -> Unit) {
    val scope = rememberCoroutineScope()
    val confirmSensitive = rememberSensitiveActionGate()
    TextButton(onClick = { confirmSensitive(tr("common.remove_a_saved_sign_in", "Remove a saved sign-in")) { scope.launch { withContext(Dispatchers.IO) { store.remove(endpoint) }; changed() } } },
        enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("proxy_sign_in_store.remove_the_saved_sign_in_for",
            "Remove the saved sign-in for {endpoint}",
            endpoint)) }
}

@Composable
private fun ProxySignInRow(endpoint: String, saved: String?, enabled: Boolean, store: ProxySignInStore, changed: () -> Unit) {
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    saved?.let { Text(it, modifier = Modifier.testTag("$PROXY_SIGN_IN_TAG.saved")) }
    if (saved != null) RemoveProxySignIn(endpoint, enabled && !busy, store) { message = null; changed() }
    val confirmSensitive = rememberSensitiveActionGate()
    val toggle = { open = !open; password = ""; message = null }
    TextButton(onClick = { if (!open && saved != null) confirmSensitive(tr("common.change_a_saved_sign_in", "Change a saved sign-in"), toggle) else toggle() }, enabled = enabled && !busy,
        modifier = Modifier.heightIn(min = 48.dp).testTag("$PROXY_SIGN_IN_TAG.open")) {
        Text(when { open -> tr("proxy_sign_in_store.close_sign_in", "Close sign-in"); saved != null -> tr("proxy_sign_in_store.change_the_sign_in_for",
            "Change the sign-in for {endpoint}",
            endpoint); else -> tr("proxy_sign_in_store.needs_a_sign_in",
            "{endpoint} needs a sign-in",
            endpoint) })
    }
    if (open) {
        Text(tr("proxy_sign_in_store.saved_encrypted_on_this_device_and_sent",
            "Saved encrypted on this device and sent only to this proxy. It reaches the proxy without encryption, so use a network " +
            "you trust between this device and the proxy."), style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(user, { user = it.take(255); message = null }, label = { Text(tr("proxy_sign_in_store.proxy_user_name",
            "Proxy user name")) }, singleLine = true,
            enabled = enabled && !busy, modifier = Modifier.fillMaxWidth().testTag("$PROXY_SIGN_IN_TAG.user"))
        SecurePasswordInput(password, { password = it.take(255); message = null }, label = tr("proxy_sign_in_store.proxy_password",
            "Proxy password"), enabled = enabled && !busy,
            modifier = Modifier.testTag("$PROXY_SIGN_IN_TAG.password"))
        OutlinedButton(onClick = {
            val signIn = ProxySignIn.of(user, password)
            if (signIn == null) message = tr("proxy_sign_in_store.enter_a_user_name_without_a_colon",
                "Enter a user name without a colon, and a password. Each can be up to 255 bytes.")
            else {
                busy = true
                scope.launch {
                    val done = withContext(Dispatchers.IO) { store.save(endpoint, signIn) }
                    message = if (done) tr("proxy_sign_in_store.sign_in_saved_check_the_proxy_to",
                        "Sign-in saved. Check the proxy to confirm it is accepted.") else tr("proxy_sign_in_store.the_sign_in_could_not_be_saved",
                        "The sign-in could not be saved.")
                    if (done) { open = false; user = ""; password = "" }
                    busy = false
                    changed()
                }
            }
        }, enabled = enabled && !busy && user.isNotEmpty() && password.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$PROXY_SIGN_IN_TAG.save")) { Text(tr("proxy_sign_in_store.save_sign_in_for_this_proxy",
                "Save sign-in for this proxy")) }
    }
    message?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}
