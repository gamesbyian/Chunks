package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import io.github.gamesbyian.chunks.rpc.ClientTrust
import io.github.gamesbyian.chunks.rpc.ClientTrustLookup
import io.github.gamesbyian.chunks.rpc.ClientTrustSource
import io.github.gamesbyian.chunks.rpc.ClientTrusts
import io.github.gamesbyian.chunks.rpc.TransportFailure
import java.io.IOException
import java.text.DateFormat
import java.util.Base64
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.joinedWithOr
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O088: the certificate choices, one per exact server address and account. Fingerprints and certificates are public, so
 * they are stored readable in app-private storage; a damaged record stops its connection instead of being ignored.
 */
internal class PrivateCertificateStore internal constructor(context: Context) : ClientTrustSource {
    private val records = ClientConnectionRecords(context, "chunks_client_certificates_v1")
    private class Opened(val record: String, val choice: ClientTrustLookup.Saved)
    private val opened = HashMap<String, Opened>()
    /** The last change of each choice in this process, so a temporary one is told apart from a later choice that reads the same. */
    private val changes = HashMap<String, Any>()

    private fun key(account: ClientAccount) = account.origin + "\n" + account.name

    @Synchronized
    override fun lookup(account: ClientAccount): ClientTrustLookup =
        try {
            current(key(account))?.choice ?: ClientTrustLookup.None
        } catch (_: Exception) {
            ClientTrustLookup.Unreadable
        }

    private fun current(key: String): Opened? {
        val record = try {
            records.read(key)
        } catch (invalid: Exception) {
            opened.remove(key)
            throw invalid
        }
        opened[key]?.takeIf { it.record == record }?.let { return it }
        opened.remove(key)
        if (record == null) return null
        return Opened(record, ClientTrustLookup.Saved(read(record))).also { opened[key] = it }
    }

    private fun read(text: String): ClientTrust {
        val json = JSONObject(text)
        val authority = json.optString("authority")
        if (authority.isNotEmpty()) return ClientTrust.savedAuthority(Base64.getDecoder().decode(authority))
        val pins = json.getJSONArray("pins")
        return ClientTrust.pinned((0 until pins.length()).map(pins::getString))
    }

    /** Recovery export omits a sign-in when its associated certificate cannot be read. */
    @Synchronized
    fun record(account: ClientAccount): String? = current(key(account))?.record

    /** The choice a [record] holds, or null when it is not one. */
    fun parse(record: String): ClientTrust? = runCatching { read(record) }.getOrNull()

    /** True only after the choice reads back exactly. */
    @Synchronized
    fun save(account: ClientAccount, trust: ClientTrust): Boolean {
        val json = JSONObject()
        trust.authority?.let { json.put("authority", Base64.getEncoder().encodeToString(it.encoded)) } ?: json.put("pins", JSONArray(trust.pins))
        val key = key(account)
        opened.remove(key)
        changes[key] = Any()
        return records.write(key, json.toString()) && lookup(account) == ClientTrustLookup.Saved(trust)
    }

    /** Saves [trust] only where nothing is saved. The returned mark names exactly this change for [removeOwn]; null when it was not saved. */
    @Synchronized
    fun saveNew(account: ClientAccount, trust: ClientTrust): Any? {
        if (lookup(account) != ClientTrustLookup.None) return null
        if (save(account, trust)) return changes[key(account)]
        // A failed write can still be readable in this process.
        remove(account)
        return null
    }

    /** Undoes one [saveNew]. A choice saved or changed since then, even to the same one, stays. */
    @Synchronized
    fun removeOwn(account: ClientAccount, mark: Any): Boolean = changes[key(account)] === mark && remove(account)

    @Synchronized
    fun remove(account: ClientAccount): Boolean {
        val key = key(account)
        opened.remove(key)
        changes.remove(key)
        return records.write(key, null) && lookup(account) == ClientTrustLookup.None
    }

    @Synchronized
    fun accounts(): List<ClientAccount> = records.keys().filter { '\n' in it }.sorted()
        .map { ClientAccount(it.substringBefore('\n'), it.substringAfter('\n')) }

    companion object {
        @Volatile private var instance: PrivateCertificateStore? = null
        fun shared(context: Context): PrivateCertificateStore =
            instance ?: synchronized(this) { instance ?: PrivateCertificateStore(context).also { instance = it } }
    }
}

internal object PrivateCertificate {
    /** What a check found, and the exact choice it may save. */
    data class Reviewed(val account: ClientAccount, val trust: ClientTrust, val text: String, val action: String)

    /**
     * Connects once, without a login. The new choice must accept what the server shows now, except that a fingerprint for
     * a coming renewal may be added beside the saved one while the server still shows that one.
     */
    fun review(account: ClientAccount, wanted: ClientTrust, saved: ClientTrust?, check: (ClientAccount, ClientTrust) -> ClientTrusts.Seen,
               date: (Long) -> String = { DateFormat.getDateInstance().format(Date(it)) }): Reviewed {
        val renewal = if (wanted.authority == null && saved?.authority == null && saved != null && wanted.pins.single() !in saved.pins)
            wanted.pins.single() else null
        val seen = check(account, if (renewal == null) wanted else ClientTrust.pinned(listOf(renewal, saved!!.pins.first())))
        val shown = tr("private_certificate.the_servers_certificate_is_for_and_is",
            "The server's certificate is for {subject} and is valid until {date}.",
            seen.subject, date(seen.until))
        if (renewal != null && seen.matched != renewal) return Reviewed(account, ClientTrust.pinned(listOf(renewal, saved!!.pins.first())),
            tr("private_certificate.it_is_the_one_you_saved_before",
                "{shown} It is the one you saved before. The new fingerprint is not in use yet.",
                shown), tr("private_certificate.accept_both_until_i_replace_the_old",
                "Accept both until I replace the old one"))
        return Reviewed(account, wanted, tr("private_certificate.it_matches_your_fingerprint",
            "{shown} It matches {authority, select, yes {your fingerprint.} other {your certificate authority.}}",
            shown, wanted.authority == null),
            if (saved == null) tr("private_certificate.accept_for_this_client_only", "Accept for this client only") else tr("private_certificate.replace_the_saved_choice",
                "Replace the saved choice"))
    }

    fun problem(error: Exception): String = when (error) {
        is IllegalArgumentException -> error.message ?: tr("private_certificate.that_cannot_be_used", "That cannot be used.")
        is IOException -> when (TransportFailure.stageOf(error)) {
            TransportFailure.Stage.TLS_CHANGED -> tr("private_certificate.the_servers_certificate_does_not_match_that",
                "The server's certificate does not match that fingerprint, so it was refused. Nothing was saved.")
            TransportFailure.Stage.TLS_CERTIFICATE -> tr("private_certificate.the_servers_certificate_was_refused_it_may",
                "The server's certificate was refused. It may have expired, be for another address, or not come from that authority. " +
                "Nothing was saved.")
            else -> tr("private_certificate.nothing_was_saved",
                "{explanation} Nothing was saved.",
                TransportFailure.stageOf(error).explanation)
        }
        else -> tr("private_certificate.the_certificate_could_not_be_checked_nothing",
            "The certificate could not be checked. Nothing was saved.")
    }

    fun describe(found: ClientTrustLookup?): String = when (found) {
        null -> tr("private_certificate.reading_the_saved_choice", "Reading the saved choice…")
        ClientTrustLookup.None -> tr("private_certificate.nothing_saved_this_devices_usual_certificate_checks",
            "Nothing saved. This device's usual certificate checks apply.")
        ClientTrustLookup.Unreadable -> tr("private_certificate.the_saved_choice_cannot_be_read_so",
            "The saved choice cannot be read, so Chunks does not connect. Remove it or save a new one.")
        is ClientTrustLookup.Saved -> found.trust.authority?.let {
            tr("private_certificate.accepts_only_certificates_from_your_authority",
                "Accepts only certificates from your authority: {subjectX500PrincipalName}.",
                it.subjectX500Principal.name.take(200)) }
            ?: (tr("private_certificate.accepts_only_sha_256",
                "Accepts only {pins} (SHA-256).",
                joinedWithOr(found.trust.pins.map { it.chunked(2).take(8).joinToString(":") + "…" })))
    }

    suspend fun readFile(context: Context, uri: Uri): ClientTrust {
        val bytes = CertificateFile.readDocument(context.contentResolver, uri, ClientTrust.MAX_FILE)
            ?: throw IOException(tr("private_certificate.no_file", "No file"))
        return ClientTrust.authorityFile(bytes)
    }
}

internal const val PRIVATE_CERTIFICATE_TAG = "chunks.connection.certificate"

/** In the connection form: which certificate this address and account may show, when it is not a publicly trusted one. */
@Composable
internal fun PrivateCertificateSection(address: String, name: String, enabled: Boolean) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = !open }, modifier = Modifier.heightIn(min = 48.dp).testTag("$PRIVATE_CERTIFICATE_TAG.open")) {
        Text(if (open) tr("private_certificate.close_private_certificate", "Close private certificate") else tr("private_certificate.private_certificate", "Private certificate"))
    }
    if (open) PrivateCertificateForm(ClientAccount.of(address, name).takeIf { address.isNotBlank() }, enabled)
}

@Composable
internal fun PrivateCertificateForm(account: ClientAccount?, enabled: Boolean,
                                    check: (ClientAccount, ClientTrust) -> ClientTrusts.Seen = ClientTrusts::check) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var saved by remember(account) { mutableStateOf<ClientTrustLookup?>(null) }
    var others by remember { mutableStateOf<List<ClientAccount>>(emptyList()) }
    var typed by remember(account) { mutableStateOf("") }
    var reviewed by remember(account) { mutableStateOf<PrivateCertificate.Reviewed?>(null) }
    var message by remember(account) { mutableStateOf<String?>(null) }
    var busy by remember(account) { mutableStateOf(false) }
    suspend fun refresh() = withContext(Dispatchers.IO) {
        val store = PrivateCertificateStore.shared(context)
        account?.let(store::lookup) to store.accounts()
    }.let { saved = it.first; others = it.second }
    LaunchedEffect(account) { refresh() }
    fun run(work: suspend () -> String?) {
        if (busy) return
        busy = true; message = null
        scope.launch {
            message = try { withContext(Dispatchers.IO) { work() } }
                catch (cancel: CancellationException) { throw cancel }
                catch (error: Exception) { PrivateCertificate.problem(error) }
            refresh()
            busy = false
        }
    }
    fun review(wanted: suspend () -> ClientTrust) {
        val target = account ?: return
        reviewed = null
        run {
            val current = PrivateCertificateStore.shared(context).lookup(target)
            reviewed = PrivateCertificate.review(target, wanted(), (current as? ClientTrustLookup.Saved)?.trust, check)
            null
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) review { PrivateCertificate.readFile(context, uri) }
    }
    val ready = enabled && !busy && account != null
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("private_certificate.for_a_server_that_uses_its_own",
            "For a server that uses its own certificate. The choice applies only to this exact address, port and username. The " +
            "certificate must still name this address."), style = MaterialTheme.typography.bodySmall)
        Text(if (account == null) tr("common.enter_the_clients_https_address_first", "Enter the client's https:// address first.") else PrivateCertificate.describe(saved),
            modifier = Modifier.testTag("$PRIVATE_CERTIFICATE_TAG.saved"))
        OutlinedTextField(typed, { typed = it.take(200); reviewed = null; message = null }, label = { Text(tr("private_certificate.sha_256_fingerprint",
            "SHA-256 fingerprint")) },
            supportingText = { Text(tr("private_certificate.get_it_from_the_server_itself_or",
                "Get it from the server itself or its provider, not from this connection. On the server: openssl x509 -in cert.pem " +
                "-noout -fingerprint -sha256")) },
            enabled = ready, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("$PRIVATE_CERTIFICATE_TAG.pin"))
        ResponsiveActionGroup(maxColumns = 2) { place ->
            Button(onClick = {
                val pin = ClientTrust.fingerprint(typed)
                if (pin == null) message = tr("private_certificate.enter_a_whole_sha_256_fingerprint_64",
                    "Enter a whole SHA-256 fingerprint: 64 letters and digits.") else review { ClientTrust.pinned(listOf(pin)) }
            }, enabled = ready && typed.isNotBlank(), modifier = place.testTag("$PRIVATE_CERTIFICATE_TAG.check")) {
                Text(if (busy) tr("common.checking", "Checking…") else tr("private_certificate.check_with_this_server", "Check with this server"))
            }
            OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = ready, modifier = place) {
                Text(tr("private_certificate.choose_a_certificate_authority_file", "Choose a certificate authority file"))
            }
        }
        reviewed?.let { choice -> PrivateCertificateChoice(choice, ready) {
            reviewed = null
            run {
                if (PrivateCertificateStore.shared(context).save(choice.account, choice.trust)) tr("private_certificate.saved_every_new_connection_uses_it",
                    "Saved. Every new connection uses it.")
                else tr("private_certificate.the_choice_could_not_be_saved", "The choice could not be saved.")
            }
        } }
        message?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$PRIVATE_CERTIFICATE_TAG.message")) }
        SavedCertificates(others, enabled && !busy) { chosen ->
            reviewed = null
            run { if (PrivateCertificateStore.shared(context).remove(chosen)) tr("private_certificate.removed_this_devices_usual_checks_apply_again",
                "Removed. This device's usual checks apply again.")
                else tr("private_certificate.the_saved_choice_could_not_be_removed", "The saved choice could not be removed.") }
        }
    }
}

@Composable
private fun PrivateCertificateChoice(choice: PrivateCertificate.Reviewed, enabled: Boolean, onAccept: () -> Unit) {
    Text(choice.text, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    Button(onClick = onAccept, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$PRIVATE_CERTIFICATE_TAG.accept")) {
        Text(choice.action)
    }
}

@Composable
private fun SavedCertificates(accounts: List<ClientAccount>, enabled: Boolean, onRemove: (ClientAccount) -> Unit) {
    val confirmSensitive = rememberSensitiveActionGate()
    if (accounts.isNotEmpty()) Text(tr("private_certificate.saved_certificate_choices", "Saved certificate choices"), style = MaterialTheme.typography.titleSmall)
    accounts.forEach { account ->
        TextButton(onClick = { confirmSensitive(tr("private_certificate.remove_a_certificate_choice", "Remove a certificate choice")) { onRemove(account) } }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(tr("private_certificate.remove_for",
                "Remove for {removePrefix}{detail}",
                account.origin.removePrefix("https://"), if (account.name.isEmpty()) "" else " (${account.name})"))
        }
    }
}
