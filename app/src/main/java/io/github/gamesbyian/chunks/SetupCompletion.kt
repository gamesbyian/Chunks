package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.RemoteBackendIdentity
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteSmartConnect
import io.github.gamesbyian.chunks.rpc.connectVerifiedRTorrent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/**
 * The clients of a reviewed settings file that still need a sign-in. Kept on this device until each one is finished or
 * removed: type, name, HTTPS address and the file's advice, never anything that was typed and never a sign-in from the file.
 */
internal object SetupCompletion {
    data class Item(val entry: PortableSetup.Entry, val guidance: List<SetupGuidance> = emptyList(), val done: Boolean = false) {
        override fun toString() = "SetupCompletion.Item(private)"
    }

    var items by mutableStateOf<List<Item>>(emptyList())
        private set

    /** Sign-ins that came with the file, in memory only, and why a check of one failed. */
    private val supplied = mutableStateMapOf<PortableSetup.Entry, PortableSignIn>()
    private val refused = mutableStateMapOf<PortableSetup.Entry, SetupSignIn.Result.Failed>()
    fun signIn(entry: PortableSetup.Entry): PortableSignIn? = supplied[entry]
    fun problem(entry: PortableSetup.Entry): SetupSignIn.Result.Failed? = refused[entry]
    fun dropSignIns() { supplied.clear(); refused.clear() }

    val waiting: Int get() = items.count { !it.done }
    private var loadedFor: Context? = null
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("setup-completion", Context.MODE_PRIVATE)

    fun load(context: Context) {
        val app = context.applicationContext
        if (loadedFor === app) return
        loadedFor = app
        items = try { prefs(app).getString(KEY, null)?.let(::decode).orEmpty() } catch (_: Exception) { emptyList() }
    }

    /** Adds the chosen clients to the ones that already wait. A client that is listed again gets the newer advice. */
    fun add(context: Context, entries: List<PortableSetup.Entry>, guidance: List<SetupGuidance>,
            signIns: Map<PortableSetup.Entry, PortableSignIn> = emptyMap()): Boolean {
        load(context)
        val next = items.filter { old -> !old.done && old.entry !in entries } + entries.distinct().map { entry -> Item(entry, guidance.filter { it.about(entry) }) }
        if (next.size > MAX_ITEMS || !store(context, next)) return false
        entries.forEach { entry -> refused.remove(entry); signIns[entry]?.let { supplied[entry] = it } ?: supplied.remove(entry) }
        return true
    }

    /** Checks one sign-in with exactly the client that [entry] names, and keeps the reason when that fails. */
    suspend fun check(context: Context, signIn: SetupSignIn, entry: PortableSetup.Entry, given: PortableSignIn, daemon: String = "", reuse: String? = null): SetupSignIn.Result {
        refused.remove(entry)
        val result = if (reuse != null) signIn.reuse(entry, reuse) else signIn.verify(entry, given.username.orEmpty(), given.secret.orEmpty(), daemon)
        when (result) {
            is SetupSignIn.Result.Saved -> { supplied.remove(entry); withContext(Dispatchers.IO) { finish(context, entry) } }
            is SetupSignIn.Result.Failed -> refused[entry] = result
        }
        return result
    }

    fun finish(context: Context, entry: PortableSetup.Entry) = store(context, items.map { if (it.entry == entry) it.copy(done = true) else it })
    /** Only the reminder goes. Saved connections and their logins stay. */
    fun remove(context: Context, entry: PortableSetup.Entry): Boolean {
        supplied.remove(entry); refused.remove(entry)
        return store(context, items.filter { it.entry != entry })
    }
    fun clear(context: Context): Boolean { dropSignIns(); return store(context, emptyList()) }

    private fun store(context: Context, next: List<Item>): Boolean {
        val edit = prefs(context).edit()
        val saved = (if (next.isEmpty()) edit.remove(KEY) else edit.putString(KEY, encode(next))).commit()
        if (saved) items = next
        return saved
    }

    private fun encode(rows: List<Item>) = JSONArray().also { out -> rows.forEach { row ->
        out.put(JSONObject().put("client", PortableSetup.clientKey(row.entry.client)).put("label", row.entry.label).put("address", row.entry.address)
            .put("done", row.done).put("help", SetupGuidance.encode(row.guidance)))
    } }.toString()

    private fun decode(text: String): List<Item> {
        val rows = JSONArray(text)
        return List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            val entry = PortableSetup.Entry(RemoteBackendKind.entries.single { PortableSetup.clientKey(it) == row.getString("client") },
                row.getString("label"), row.getString("address").also { require(PortableSetup.address(it) == it) })
            Item(entry, row.getJSONArray("help").let { if (it.length() == 0) emptyList() else SetupGuidance.decode(it, listOf(entry)) }, row.getBoolean("done"))
        }
    }

    internal fun forget() { loadedFor = null; items = emptyList(); dropSignIns() }
    private const val KEY = "items"
    private const val MAX_ITEMS = 2 * PortableSetup.MAX_PROFILES
}

/** What was entered for one client. It lives only while the screen does. */
internal class SetupSignInDraft {
    var username by mutableStateOf("")
    var daemon by mutableStateOf("")
    val secret = SecretDraft()
    /** The user name that came with the file. Its secret is for that account only. */
    var named by mutableStateOf<String?>(null)
        private set

    fun supply(signIn: PortableSignIn) {
        named = signIn.username
        username = signIn.username.orEmpty()
        signIn.secret?.let(secret::useSupplied)
    }

    fun name(value: String) {
        if (named != null && value != named) { secret.moved(); named = null }
        username = value
    }

    /** What the full form can start with, only while it is still what the file has. */
    fun supplied() = if (secret.supplied || named != null) PortableSignIn(username.trim().ifEmpty { null }, secret.use().takeIf { secret.supplied && it.isNotEmpty() }) else null
    override fun toString() = "SetupSignInDraft(private)"
}

/** Checks one sign-in and saves the connection with the owners that the Connections form uses. */
internal fun interface SetupSignIn {
    sealed interface Result {
        /** [known] is the name of the saved connection when this account was saved before. */
        data class Saved(val known: String?) : Result
        data class Failed(val reason: String, val daemons: List<String> = emptyList()) : Result
    }

    suspend fun verify(entry: PortableSetup.Entry, username: String, secret: String, daemon: String): Result

    /** Checks the exact account the person chose with its own saved login. Nothing is shown, copied or sent elsewhere. */
    suspend fun reuse(entry: PortableSetup.Entry, savedId: String): Result = Result.Failed("")
}

internal class SavedSetupSignIn(private val saved: SavedRemoteProfiles, private val changes: RemoteCredentialActionQueue) : SetupSignIn {
    override suspend fun reuse(entry: PortableSetup.Entry, savedId: String): SetupSignIn.Result {
        val login = saved.rTorrent.value.firstOrNull { it.id == savedId }?.let { Triple(RemoteBackendKind.RTORRENT, it.credentials, "") }
            ?: saved.protocols.value.firstOrNull { it.id == savedId }?.let { Triple(it.backend, it.credentials, it.delugeDaemonHostId.orEmpty()) }
        val (client, credentials, daemon) = login?.takeIf { it.first == entry.client && PortableSetup.address(it.second.endpoint) == entry.address }
            ?: return SetupSignIn.Result.Failed(tr("setup_completion.saved_changed", "That saved connection changed. Enter the login instead."))
        // The saved address, not the file's: they can differ in what an export leaves out.
        return check(entry.client, entry.label, credentials.endpoint, credentials.username, credentials.password, daemon)
    }

    override suspend fun verify(entry: PortableSetup.Entry, username: String, secret: String, daemon: String) =
        check(entry.client, entry.label, entry.address, username, secret, daemon)

    private suspend fun check(client: RemoteBackendKind, label: String, address: String, username: String, secret: String, daemon: String): SetupSignIn.Result {
        changes.awaitSettled()
        if (!saved.remembering.value) return SetupSignIn.Result.Failed(tr("setup_completion.not_remembering",
            "Remembering logins is off, so nothing can be saved. Turn it on in a connection's form."))
        val ticket = RemoteCredentialLock.beginConnection()
        val revision = changes.snapshotRevision()
        fun known(id: String?) = (saved.rTorrent.value.firstOrNull { it.id == id }?.label ?: saved.protocols.value.firstOrNull { it.id == id }?.label)
        return try {
            // Only the read-only proof has a deadline. A save that has begun reports its own result.
            withContext(Dispatchers.IO) { withTimeout(90_000) { proof(client, label, address, username, secret, daemon, ticket) } }.let { (id, save) ->
                val before = known(id)
                before to save(before)
            }.let { (before, roster) ->
                if (roster == null || !changes.isLatest(revision)) SetupSignIn.Result.Failed(tr("setup_completion.not_saved",
                    "The login works, but it could not be saved. Try again."))
                else {
                    @Suppress("UNCHECKED_CAST")
                    if (client != RemoteBackendKind.RTORRENT)
                        saved.publishVerifiedProtocols(roster as List<RememberedRemoteProtocolProfiles.Profile>)
                    SetupSignIn.Result.Saved(before)
                }
            }
        } catch (_: TimeoutCancellationException) {
            SetupSignIn.Result.Failed(tr("setup_completion.timeout", "The client did not answer in time. Nothing was saved."))
        } catch (cancel: CancellationException) { throw cancel
        } catch (choice: RemoteProtocolConnect.DaemonChoice) { SetupSignIn.Result.Failed(RemoteProtocolConnect.explain(choice), choice.ids)
        } catch (failure: RemoteSmartConnect.ConnectionFailed) {
            SetupSignIn.Result.Failed((listOf(readableFailure(failure)) + RemoteSmartConnect.repairAdvice(failure, address)).joinToString("\n"))
        } catch (failure: Exception) { SetupSignIn.Result.Failed(RemoteProtocolConnect.explain(failure)) }
    }
    /** The account that answered and how to save it. Its own name wins over the file's when it was saved before. */
    private suspend fun proof(client: RemoteBackendKind, label: String, address: String, username: String, secret: String, daemon: String,
                              ticket: Long): Pair<String?, suspend (String?) -> List<Any>?> = when (client) {
        RemoteBackendKind.RTORRENT -> {
            val found = RemoteSmartConnect.connect(address, username, secret) { connectVerifiedRTorrent(it, "main") }.credentials
            EnvironmentSnapshots.serverIdOfAliasScope(RemoteVerifiedUiIdentity.aliasScopeOf(found))?.value to
                { before -> saved.rememberRTorrent(found, ticket, if (before == null) label else null) }
        }
        RemoteBackendKind.BIGLYBT -> {
            val credentials = RemoteCredentials(RemoteProtocolConnect.normalizeEndpoint(client, address), username, secret)
            val id = RemoteBackendIdentity.of(client, credentials.endpoint, credentials.username).value
            val read = BiglyAccount.Read.authenticate(BiglyAccount(credentials,
                saved.protocols.value.firstOrNull { it.id == id }?.label ?: label, ticket))
            id to { _ -> saved.rememberInventory(read, ticket) }
        }
        else -> {
            val verified = RemoteProtocolConnect.connect(client, address, username, secret, daemon)
            verified.read.environment.value to { before -> saved.rememberProtocol(verified, ticket, before ?: label) }
        }
    }
}

/** Puts the clients of a reviewed file on the "Complete your setup" list, which stays in Connections. */
@Composable
internal fun CompleteSetupAction(entries: List<PortableSetup.Entry>, guidance: List<SetupGuidance> = emptyList(),
                                 signIns: Map<PortableSetup.Entry, PortableSignIn> = emptyMap(), open: (() -> Unit)? = null) {
    val context = LocalContext.current
    val signIn = LocalSetupSignIn.current
    val scope = rememberCoroutineScope()
    var checking by remember(entries, signIns) { mutableStateOf<PortableSetup.Entry?>(null) }
    var job by remember(entries, signIns) { mutableStateOf<Job?>(null) }
    var said by remember(entries, guidance) { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { SetupCompletion.load(context) } }
    val done = said
    fun keep(): Boolean = SetupCompletion.add(context, entries, guidance, signIns).also { if (!it) said = tr("setup_completion.could_not_keep",
        "This list could not be kept. Finish or remove some clients in Connections first.") }
    val now = checking
    if (done != null) { Text(done, Modifier.semantics { liveRegion = LiveRegionMode.Polite }); return }
    if (now != null) {
        Text(tr("setup_completion.checking", "Checking {name}…", now.label), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        OutlinedButton({ job?.cancel() }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("setup_completion.stop", "Stop checking")) }
        return
    }
    // With nothing left to type there is no reason to go to another screen first.
    if (signIn != null && entries.isNotEmpty() && entries.all { signIns[it]?.completes(it.client) == true }) Button({
        if (job?.isActive != true && keep()) job = scope.launch {
            var failed = 0
            try {
                for (entry in entries) {
                    checking = entry
                    if (SetupCompletion.check(context, signIn, entry, signIns.getValue(entry)) is SetupSignIn.Result.Failed) failed++
                    else withContext(Dispatchers.IO) { SetupCompletion.remove(context, entry) }
                }
            } finally { checking = null }
            when {
                failed == 0 -> said = tr("setup_completion.all_ready", "{count, plural, one {The client is ready} other {# clients are ready}}. The sign-ins work and are saved, encrypted, on this device.", entries.size)
                open != null -> open()
                else -> said = tr("setup_completion.some_failed", "{failed} of {count} did not work. Correct them in Connections > Complete your setup.", failed, entries.size)
            }
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.check_now")) {
        Text(tr("setup_completion.check_now", "{count, plural, one {Check and save this client} other {Check and save # clients}}", entries.size)) }
    OutlinedButton({
        if (!keep()) Unit
        else if (open != null) open()
        else said = tr("setup_completion.ready_in_connections", "Ready in Connections > Complete your setup. Nothing connects until you sign in there.")
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.start"), enabled = entries.isNotEmpty()) {
        Text(tr("setup_completion.start", "Set these up in Connections")) }
}

/**
 * Every sign-in that a reviewed settings file still needs, on one screen. Nothing is sent before a person presses Check:
 * not on import, while typing or on leaving a field. Each client succeeds or fails alone.
 */
@Composable
internal fun SetupCompletionScreen(
    signIn: SetupSignIn, enabled: Boolean, saved: List<SavedClientName>,
    openForm: (PortableSetup.Entry, PortableSignIn?) -> Unit, close: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lock = TransferPrivacyRuntime.visibilityRevision
    // What was typed goes when the app locks or this screen closes.
    val drafts = remember(lock) { mutableMapOf<PortableSetup.Entry, SetupSignInDraft>() }
    val known = remember { mutableStateMapOf<PortableSetup.Entry, String>() }
    var checking by remember { mutableStateOf<PortableSetup.Entry?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    val items = SetupCompletion.items
    fun draft(entry: PortableSetup.Entry) = drafts.getOrPut(entry) { SetupSignInDraft().apply { SetupCompletion.signIn(entry)?.let(::supply) } }
    fun ready(entry: PortableSetup.Entry) = draft(entry).let { typed ->
        SignInField.of(entry.client).all { field -> SignInField.optional(entry.client, field) || when (field) {
            SignInField.USERNAME -> typed.username.isNotBlank()
            SignInField.PASSWORD, SignInField.RPC_SECRET -> !typed.secret.isEmpty
            SignInField.DAEMON -> true
        } }
    }
    fun check(entries: List<PortableSetup.Entry>, reuse: String? = null) {
        if (job?.isActive == true) return
        job = scope.launch {
            try {
                for (entry in entries) {
                    val typed = draft(entry)
                    checking = entry
                    val result = SetupCompletion.check(context, signIn, entry, PortableSignIn(typed.username.trim(), typed.secret.use()), typed.daemon, reuse)
                    if (result is SetupSignIn.Result.Saved) {
                        typed.secret.clear()
                        result.known?.let { known[entry] = it }
                    }
                }
            } finally { checking = null }
        }
    }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Column(Modifier.fillMaxWidth().testTag(TAG), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(tr("setup_completion.title", "Complete your setup"), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        Text(tr("setup_completion.intro", "Enter each login here and nowhere else. Never give it to an assistant. Chunks checks it with the client shown and then keeps it encrypted on this device."),
            style = MaterialTheme.typography.bodySmall)
        items.forEach { item ->
            val entry = item.entry
            SettingsCard(Modifier.testTag("$TAG.${entry.label}"), raised = true) {
                Text(entry.label, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                Text("${RemoteProtocolLabels.kind(entry.client)} · ${entry.address}", style = MaterialTheme.typography.bodySmall)
                if (item.done) {
                    Text(known[entry]?.let { tr("setup_completion.known", "Ready. This account was already saved as {name}.", it) }
                        ?: tr("setup_completion.ready", "Ready"), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    return@SettingsCard
                }
                val typed = draft(entry)
                val problem = SetupCompletion.problem(entry)
                val fields = SignInField.of(entry.client)
                // Nothing to look up while the file's own sign-in has not been refused.
                val complete = problem == null && typed.secret.supplied && !typed.secret.replacing && (typed.named != null || SignInField.USERNAME !in fields)
                if (!complete) Text(SignInField.help(entry.client), style = MaterialTheme.typography.bodySmall)
                if (!complete) item.guidance.forEach { advice ->
                    Text(tr("setup_completion.advice", "The file suggests, for {field}: {text}", advice.field.label, advice.text) +
                        listOfNotNull(advice.appliesTo?.let { tr("setup_completion.applies", "For {what}.", it) },
                            advice.source?.let { tr("setup_completion.source", "It names {address} as its source. Chunks did not check it.", it.removePrefix("https://")) })
                            .joinToString("") { " $it" }, style = MaterialTheme.typography.bodySmall)
                }
                val busy = checking != null || !enabled
                val same = saved.filter { it.client == entry.client && it.address == entry.address }
                if (same.isNotEmpty()) Text(tr("setup_completion.same_address",
                    "A saved connection uses this address. Check it with its saved login, or enter another account below."), style = MaterialTheme.typography.bodySmall)
                same.forEach { row -> OutlinedButton({ check(listOf(entry), row.id) }, target.testTag("$TAG.${entry.label}.reuse"), enabled = !busy) {
                    Text(tr("setup_completion.reuse", "Check saved {name}", listOfNotNull(row.label, protocolAccountReference(row.id)).joinToString(" · "))) } }
                val named = typed.named
                if (named != null && problem == null) {
                    Text(tr("portable_sign_ins.has_name", "Username in the file: {name}", named))
                    OutlinedButton({ typed.name("") }, target, enabled = !busy) { Text(tr("setup_completion.other_account", "Enter another account")) }
                } else if (SignInField.USERNAME in fields) OutlinedTextField(typed.username, { typed.name(it.take(1_000)) },
                    Modifier.fillMaxWidth().testTag("$TAG.${entry.label}.username"), enabled = !busy, singleLine = true,
                    label = { Text(fieldLabel(entry.client, SignInField.USERNAME)) },
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false))
                SecretInput(typed.secret, Modifier.fillMaxWidth().testTag("$TAG.${entry.label}.secret"), !busy,
                    fieldLabel(entry.client, if (SignInField.RPC_SECRET in fields) SignInField.RPC_SECRET else SignInField.PASSWORD))
                if (SignInField.DAEMON in fields && (problem?.daemons?.isNotEmpty() == true || typed.daemon.isNotEmpty())) {
                    problem?.daemons?.forEach { id -> OutlinedButton({ typed.daemon = id }, target, enabled = !busy) { Text(id) } }
                    OutlinedTextField(typed.daemon, { typed.daemon = it.take(200) }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
                        label = { Text(fieldLabel(entry.client, SignInField.DAEMON)) })
                }
                problem?.let { SelectableMessage(it.reason, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, MaterialTheme.colorScheme.error,
                    MaterialTheme.typography.bodySmall) }
                if (checking == entry) {
                    Text(tr("setup_completion.checking", "Checking {name}…", entry.label), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    OutlinedButton({ job?.cancel() }, target) { Text(tr("setup_completion.stop", "Stop checking")) }
                } else {
                    Button({ check(listOf(entry)) }, target.testTag("$TAG.${entry.label}.check"), enabled = !busy && ready(entry)) {
                        Text(tr("setup_completion.check", "Check and save")) }
                    ResponsiveActionGroup(maxColumns = 2) { place ->
                        // Certificates, proxies and an exact RPC path stay in the ordinary form.
                        OutlinedButton({ openForm(entry, typed.supplied()) }, place, enabled = !busy) { Text(tr("setup_completion.form", "Use the full form")) }
                        AskAboutConnection(entry.client, place)
                        OutlinedButton({ SetupCompletion.remove(context, entry); drafts.remove(entry) }, place, enabled = !busy) {
                            Text(tr("setup_completion.remove", "Remove from this list")) }
                    }
                }
            }
        }
        val filled = items.filter { !it.done && ready(it.entry) && !(draft(it.entry).username.isBlank() && draft(it.entry).secret.isEmpty) }.map { it.entry }
        if (filled.size > 1) Button({ check(filled) }, target.testTag("$TAG.all"), enabled = checking == null && enabled) {
            Text(tr("setup_completion.check_all", "Check and save {count} clients", filled.size)) }
        OutlinedButton({ if (SetupCompletion.waiting == 0) SetupCompletion.clear(context) else SetupCompletion.dropSignIns(); close() }, target.testTag("$TAG.later"), enabled = checking == null) {
            Text(if (SetupCompletion.waiting == 0) tr("setup_completion.done", "Done") else tr("setup_completion.later", "Finish later")) }
        if (SetupCompletion.waiting > 0) Text(tr("setup_completion.later_help",
            "This list stays in Connections. Anything typed or read from the file but not checked is forgotten when you leave."), style = MaterialTheme.typography.bodySmall)
    }
}

private fun fieldLabel(client: RemoteBackendKind, field: SignInField) =
    if (SignInField.optional(client, field)) tr("setup_completion.optional", "{field}, if required", field.label) else field.label

private const val TAG = "setup.completion"
