package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.padding
import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import android.content.Context
import android.util.Base64
import java.net.URI
import java.util.Locale
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * F01.18: a sign-in the person saved for downloading .torrent files from one site. It is kept apart from remote
 * client logins, Discover keys and publisher profiles. Only documented mechanisms are offered: a request header
 * token (for example `Authorization` or an API-key header) or a cookie the site documents. Chunks never logs in, reads
 * browser cookies or answers a login page. It is sent only to its exact [origin] (scheme, host and port).
 */
internal data class DownloadSignIn(
    val origin: String,
    val kind: Kind,
    val name: String,
    val value: String,
    val expiresAt: Long? = null
) {
    enum class Kind { HEADER, COOKIE }

    /** The one request header this sign-in adds. */
    fun header(): Pair<String, String> = when (kind) {
        Kind.HEADER -> name to value
        Kind.COOKIE -> "Cookie" to "$name=$value"
    }

    override fun toString() = "DownloadSignIn($origin, $kind, $name)"

    companion object {
        private val TOKEN = Regex("^[A-Za-z0-9!#$%&'*+.^_`|~-]{1,64}$")
        private val FORBIDDEN = setOf("host", "cookie", "content-length", "transfer-encoding", "connection",
            "upgrade", "te", "trailer", "proxy-authorization", "proxy-connection", "keep-alive", "accept-encoding")
        private val COOKIE_VALUE = Regex("^[\\x21\\x23-\\x2B\\x2D-\\x3A\\x3C-\\x5B\\x5D-\\x7E]{1,4096}$")
        private val HEADER_VALUE = Regex("^[\\x20-\\x7E]{1,4096}$")

        /** `https://host[:port]` in lower case, or null for anything that is not a plain HTTPS site address. */
        fun origin(raw: String): String? {
            val uri = try { URI(raw.trim()) } catch (_: Exception) { return null }
            if (!uri.scheme.equals("https", ignoreCase = true) || uri.rawUserInfo != null) return null
            val host = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
            val port = uri.port.takeIf { it != 443 } ?: -1
            return "https://$host" + (if (port == -1) "" else ":$port")
        }

        fun origin(uri: URI): String? = origin(uri.toString())

        /** Why this sign-in cannot be saved, or null when it can. */
        fun problem(kind: Kind, name: String, value: String): String? = when {
            kind == Kind.HEADER && (!TOKEN.matches(name) || name.lowercase(Locale.ROOT) in FORBIDDEN) ->
                "Use the header name the site documents, such as Authorization or X-Api-Key. Host, Cookie and " +
                    "connection headers cannot be set here."
            kind == Kind.HEADER && (!HEADER_VALUE.matches(value) || value.isBlank()) ->
                "The header value must be plain text on one line."
            kind == Kind.COOKIE && !TOKEN.matches(name) -> "Use the cookie name the site documents."
            kind == Kind.COOKIE && !COOKIE_VALUE.matches(value) ->
                "The cookie value cannot contain spaces, quotes, commas, semicolons or backslashes."
            else -> null
        }
    }
}

/** What a fetch finds for one site. */
internal sealed interface DownloadSignInLookup {
    object None : DownloadSignInLookup
    data class Usable(val signIn: DownloadSignIn) : DownloadSignInLookup
    data class Expired(val origin: String, val at: Long) : DownloadSignInLookup
    /** Saved for this site, but it cannot be opened on this device (key lost or record damaged). */
    data class Unreadable(val origin: String) : DownloadSignInLookup
}

internal fun interface DownloadSignInSource {
    fun lookup(origin: String, now: Long): DownloadSignInLookup

    companion object {
        val NONE = DownloadSignInSource { _, _ -> DownloadSignInLookup.None }
        @Volatile private var installed: DownloadSignInSource = NONE

        /** The app's saved sign-ins, used by every link fetch; installed once when the app starts. */
        val current: DownloadSignInSource get() = installed
        fun install(context: Context) { installed = DownloadSignInStore(context) }
    }
}

/** One saved site as the Options list shows it: never the secret. */
internal data class DownloadSignInEntry(val origin: String, val kind: DownloadSignIn.Kind?, val name: String?,
                                        val expiresAt: Long?, val readable: Boolean)

/**
 * Each site's secret is sealed separately (device-bound AES-GCM); its address stays readable so a lost key fails
 * closed for exactly that site instead of silently fetching it without the sign-in.
 */
internal class DownloadSignInStore internal constructor(context: Context, private val keys: SealingKeys) : DownloadSignInSource {
    constructor(context: Context) : this(context, AndroidKeystoreSealingKeys(ALIAS))
    private val prefs = context.applicationContext.getSharedPreferences("chunks_download_signins_v1", Context.MODE_PRIVATE)

    private fun records(): List<JSONObject> {
        val raw = prefs.getString(K_RECORDS, null) ?: return emptyList()
        val array = try { JSONArray(raw) } catch (_: Exception) { return emptyList() }
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }

    private fun open(record: JSONObject): DownloadSignIn? = runCatching {
        val key = checkNotNull(keys.decryptionKey())
        val secret = JSONObject(String(SealedBlob.open(key, Base64.decode(record.getString("sealed"), Base64.NO_WRAP)), Charsets.UTF_8))
        val origin = record.getString("origin")
        // The sealed part repeats the address, so a record moved to another site's entry does not open there.
        check(secret.getString("origin") == origin)
        DownloadSignIn(origin, DownloadSignIn.Kind.valueOf(secret.getString("kind")), secret.getString("name"),
            secret.getString("value"), record.optLong("expiresAt", 0L).takeIf { it > 0 })
    }.getOrNull()

    @Synchronized
    override fun lookup(origin: String, now: Long): DownloadSignInLookup {
        val record = records().firstOrNull { it.optString("origin") == origin } ?: return DownloadSignInLookup.None
        val signIn = open(record) ?: return DownloadSignInLookup.Unreadable(origin)
        val expires = signIn.expiresAt
        if (expires != null && now >= expires) return DownloadSignInLookup.Expired(origin, expires)
        return DownloadSignInLookup.Usable(signIn)
    }

    @Synchronized
    fun entries(): List<DownloadSignInEntry> = records().map { r ->
        val opened = open(r)
        DownloadSignInEntry(r.optString("origin"), opened?.kind, opened?.name, r.optLong("expiresAt", 0L).takeIf { it > 0 }, opened != null)
    }

    @Synchronized
    fun hasUniqueOrigin(origin: String): Boolean = records().count { it.optString("origin") == origin } == 1

    /** Save or replace the sign-in for its site. False when it could not be sealed or saved; nothing changes then. */
    @Synchronized
    fun save(signIn: DownloadSignIn): Boolean {
        if (DownloadSignIn.problem(signIn.kind, signIn.name, signIn.value) != null) return false
        if (DownloadSignIn.origin(signIn.origin) != signIn.origin) return false
        val sealed = runCatching {
            val secret = JSONObject().put("origin", signIn.origin).put("kind", signIn.kind.name)
                .put("name", signIn.name).put("value", signIn.value)
            Base64.encodeToString(SealedBlob.seal(keys.encryptionKey(), secret.toString().toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        }.getOrNull() ?: return false
        val others = records().filter { it.optString("origin") != signIn.origin }
        if (others.size >= MAX) return false
        val record = JSONObject().put("origin", signIn.origin).put("sealed", sealed)
        signIn.expiresAt?.let { record.put("expiresAt", it) }
        return write(others + record) && (lookup(signIn.origin, 0L) as? DownloadSignInLookup.Usable)?.signIn == signIn
    }

    /** Remove one site's sign-in, read back. */
    @Synchronized
    fun remove(origin: String): Boolean =
        write(records().filter { it.optString("origin") != origin }) && records().none { it.optString("origin") == origin }

    private fun write(list: List<JSONObject>) = prefs.edit().putString(K_RECORDS, JSONArray(list).toString()).commit()

    companion object {
        const val MAX = 20
        private const val ALIAS = "chunks_download_signin_key_v1"
        private const val K_RECORDS = "records"
    }
}

internal interface DownloadSignInPort {
    fun entries(): List<DownloadSignInEntry>
    fun hasUniqueOrigin(origin: String): Boolean
    fun save(signIn: DownloadSignIn): Boolean
    fun remove(origin: String): Boolean
}

internal class StoreDownloadSignInPort(context: Context) : DownloadSignInPort {
    private val store = DownloadSignInStore(context)
    override fun entries() = store.entries()
    override fun hasUniqueOrigin(origin: String) = store.hasUniqueOrigin(origin)
    override fun save(signIn: DownloadSignIn) = store.save(signIn)
    override fun remove(origin: String) = store.remove(origin)
}

internal const val DOWNLOAD_SIGNIN_TAG = "chunks.options.download_signins"

/** The sign-in line under a torrent link in Add: read on the IO lane, never during composition. */
internal fun describeLinkSignIn(source: DownloadSignInSource, uri: java.net.URI, now: Long): String? {
    val origin = DownloadSignIn.origin(uri) ?: return null
    val host = uri.host.orEmpty()
    return when (val found = runCatching { source.lookup(origin, now) }.getOrElse { DownloadSignInLookup.Unreadable(origin) }) {
        DownloadSignInLookup.None -> null
        is DownloadSignInLookup.Usable -> "Uses your saved sign-in for $host. It is sent only to $host."
        is DownloadSignInLookup.Expired -> TorrentLinkResult.signInExpired(host)
        is DownloadSignInLookup.Unreadable -> TorrentLinkResult.signInUnreadable(host)
    }
}

@androidx.compose.runtime.Composable
internal fun DownloadSignInOptions(
    portFactory: (Context) -> DownloadSignInPort = ::StoreDownloadSignInPort,
    clock: () -> Long = System::currentTimeMillis,
    showSiteCopy: () -> Boolean = { true }
) {
    val confirmSensitive = rememberSensitiveActionGate()
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val port = androidx.compose.runtime.remember(context) { portFactory(context) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var entries by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<List<DownloadSignInEntry>?>(null) }
    var site by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf("") }
    var kind by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(DownloadSignIn.Kind.HEADER) }
    var name by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf("") }
    var value by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf("") }
    var days by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf("") }
    var busy by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    var message by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<String?>(null) }
    suspend fun <T> io(fallback: T, work: () -> T): T = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        try { work() }
        catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (_: Exception) { fallback }
    }
    androidx.compose.runtime.LaunchedEffect(Unit) { entries = io(emptyList()) { port.entries() } }
    fun change(work: () -> String) {
        busy = true; message = null
        scope.launch {
            message = io("The change could not be made.") { work() }
            entries = io(entries) { port.entries() }
            busy = false
        }
    }
    fun date(at: Long) = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(at))
    val small = androidx.compose.material3.MaterialTheme.typography.bodySmall
    androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.fillMaxWidth().testTag(DOWNLOAD_SIGNIN_TAG),
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp)) {
        androidx.compose.material3.Text("Download sign-ins", style = androidx.compose.material3.MaterialTheme.typography.titleMedium,
            modifier = androidx.compose.ui.Modifier.semantics { heading() })
        androidx.compose.material3.Text("Optional, for sites whose .torrent links need you signed in. Enter only what the " +
            "site documents for apps: a token header or a cookie. Each is sealed on this device, sent only to its own " +
            "site, and never used when a link moves to another site. Separate from remote client logins.", style = small)
        val list = entries
        if (list != null && list.isEmpty()) androidx.compose.material3.Text("No sign-ins saved.", style = small,
            modifier = androidx.compose.ui.Modifier.testTag("$DOWNLOAD_SIGNIN_TAG.empty"))
        list.orEmpty().forEach { entry ->
            val state = when {
                !entry.readable -> "cannot be read on this device; enter it again"
                entry.expiresAt != null && clock() >= entry.expiresAt -> "expired ${date(entry.expiresAt)}"
                entry.expiresAt != null -> "until ${date(entry.expiresAt)}"
                else -> "no end date"
            }
            val what = when (entry.kind) { DownloadSignIn.Kind.HEADER -> "header ${entry.name}"; DownloadSignIn.Kind.COOKIE -> "cookie ${entry.name}"; null -> "sign-in" }
            val origin = entry.origin.takeIf { DownloadSignIn.origin(it) == it }
            val canCopy = origin != null && !busy && showSiteCopy() && list?.count { it.origin == origin } == 1
            val clipboard = if (canCopy) rememberInformationClipboard(entry, sensitive = true) {
                !busy && showSiteCopy() && entries === list
            } else null
            androidx.compose.foundation.layout.Row(androidx.compose.ui.Modifier.fillMaxWidth().heightIn(min = 48.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.weight(1f)) {
                    if (origin != null) {
                        if (clipboard != null) {
                            SelectableInformation(clipboard) { androidx.compose.material3.Text(origin) }
                        } else androidx.compose.material3.Text(origin)
                    }
                    androidx.compose.material3.Text("$what · $state", style = small)
                }
                androidx.compose.material3.TextButton(onClick = { confirmSensitive("Remove a saved sign-in") { change {
                    if (port.remove(entry.origin)) "Removed the sign-in for ${entry.origin.removePrefix("https://")}."
                    else "The sign-in could not be removed." } } }, enabled = !busy,
                    modifier = androidx.compose.ui.Modifier.heightIn(min = 48.dp).testTag("$DOWNLOAD_SIGNIN_TAG.remove.${entry.origin.removePrefix("https://")}")) {
                    androidx.compose.material3.Text("Remove")
                }
            }
            if (origin != null && clipboard != null) {
                androidx.compose.material3.TextButton(onClick = {
                    scope.launch {
                        if (io(false) { port.hasUniqueOrigin(origin) }) clipboard.copy(origin)
                    }
                }, modifier = androidx.compose.ui.Modifier.heightIn(min = 48.dp)) {
                    androidx.compose.material3.Text("Copy site address for ${origin.removePrefix("https://")}")
                }
            }
        }
        androidx.compose.material3.OutlinedTextField(site, { site = it }, label = { androidx.compose.material3.Text("Site address (https://…)") },
            singleLine = true, enabled = !busy, modifier = androidx.compose.ui.Modifier.fillMaxWidth().testTag("$DOWNLOAD_SIGNIN_TAG.site"))
        androidx.compose.foundation.layout.Row(androidx.compose.ui.Modifier.fillMaxWidth().selectableGroup()) {
            DownloadSignIn.Kind.entries.forEach { k ->
                androidx.compose.foundation.layout.Row(androidx.compose.ui.Modifier.weight(1f).heightIn(min = 48.dp)
                    .selectable(selected = kind == k, enabled = !busy, role = androidx.compose.ui.semantics.Role.RadioButton,
                        onClick = { kind = k }).testTag("$DOWNLOAD_SIGNIN_TAG.kind.${k.name.lowercase()}"),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    androidx.compose.material3.RadioButton(selected = kind == k, onClick = null, modifier = androidx.compose.ui.Modifier.padding(end = 10.dp))
                    androidx.compose.material3.Text(if (k == DownloadSignIn.Kind.HEADER) "Token header" else "Cookie")
                }
            }
        }
        androidx.compose.material3.OutlinedTextField(name, { name = it.trim() },
            label = { androidx.compose.material3.Text(if (kind == DownloadSignIn.Kind.HEADER) "Header name, e.g. Authorization" else "Cookie name") },
            singleLine = true, enabled = !busy, modifier = androidx.compose.ui.Modifier.fillMaxWidth().testTag("$DOWNLOAD_SIGNIN_TAG.name"))
        SecurePasswordInput(value, { value = it }, label = "Value", enabled = !busy,
            modifier = androidx.compose.ui.Modifier.fillMaxWidth().testTag("$DOWNLOAD_SIGNIN_TAG.value"))
        androidx.compose.material3.OutlinedTextField(days, { days = it.filter(Char::isDigit).take(4) },
            label = { androidx.compose.material3.Text("Stop using it after this many days (optional)") }, singleLine = true, enabled = !busy,
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number),
            modifier = androidx.compose.ui.Modifier.fillMaxWidth().testTag("$DOWNLOAD_SIGNIN_TAG.days"))
        Button(onClick = {
            val origin = DownloadSignIn.origin(site)
            val problem = when {
                origin == null -> "Enter the site's https:// address."
                else -> DownloadSignIn.problem(kind, name, value)
            }
            if (problem != null) { message = problem; return@Button }
            val expires = days.toIntOrNull()?.takeIf { it > 0 }?.let { clock() + it * 86_400_000L }
            val signIn = DownloadSignIn(requireNotNull(origin), kind, name, value, expires)
            change {
                if (port.save(signIn)) { value = ""; "Saved for ${origin.removePrefix("https://")}. Links from that site use it from now on." }
                else "The sign-in could not be saved; nothing changed. At most ${DownloadSignInStore.MAX} sites can be saved."
            }
        }, enabled = !busy, modifier = androidx.compose.ui.Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$DOWNLOAD_SIGNIN_TAG.save")) {
            androidx.compose.material3.Text("Save sign-in")
        }
        message?.let { androidx.compose.material3.Text(it, style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
            modifier = androidx.compose.ui.Modifier.semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite }
                .testTag("$DOWNLOAD_SIGNIN_TAG.message")) }
    }
}
