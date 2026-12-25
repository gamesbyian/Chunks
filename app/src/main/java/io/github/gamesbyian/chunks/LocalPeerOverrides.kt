package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.engine.deviceCommand
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalPeerAddress
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray

/**
 * F13.09: exact addresses the person allows even though their chosen blocklist covers them (a list's false
 * positives). An override never lifts an exact block, which the person set on purpose and removes on its own.
 */
internal interface LocalPeerAllowJournal {
    fun read(): Set<String>
    /** Durable before returning true. */
    fun write(addresses: Set<String>): Boolean
}

internal class LocalPeerAllowStore(context: Context) : LocalPeerAllowJournal {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun read(): Set<String> = try {
        val array = JSONArray(prefs.getString(K_ALLOWED, "[]") ?: "[]")
        (0 until array.length()).mapNotNull { LocalPeerAddress.canonical(array.optString(it)) }.toSet()
    } catch (_: Exception) { emptySet() }

    override fun write(addresses: Set<String>): Boolean {
        val array = JSONArray(); addresses.sorted().forEach { array.put(it) }
        return prefs.edit().putString(K_ALLOWED, array.toString()).commit()
    }

    companion object {
        const val PREFS = "chunks_local_peer_allow_v1"
        const val MAX = 100
        private const val K_ALLOWED = "allowed"
    }
}

internal object LocalPeerOverrides {
    /** What the engine's live filter says about one address, and why. */
    data class Check(
        val address: String,
        /** Read from the running engine's filter; null when it could not be read. */
        val blockedNow: Boolean?,
        val exactBlock: Boolean,
        val allowed: Boolean,
        val listed: Boolean
    )

    sealed interface CheckResult {
        data class Read(val check: Check) : CheckResult
        data class Refused(val reason: String) : CheckResult
    }

    fun apply(engine: LocalTorrentEngine, store: LocalPeerAllowJournal): Boolean =
        engine.setAllowedPeerAddresses(store.read())

    /** Saved, then applied with readback. Refused for an address the person blocked exactly. */
    fun allow(engine: LocalTorrentEngine?, store: LocalPeerAllowJournal, blocks: LocalPeerBlockJournal,
              address: String, now: Long): LocalPeerBlocks.Result =
        deviceCommand(TransferActionKind.CLIENT_CONNECTION, LocalPeerBlocks::recorded) { allowNow(engine, store, blocks, address, now) }

    private fun allowNow(engine: LocalTorrentEngine?, store: LocalPeerAllowJournal, blocks: LocalPeerBlockJournal,
              address: String, now: Long): LocalPeerBlocks.Result {
        val exact = LocalPeerAddress.canonical(address)
            ?: return LocalPeerBlocks.Result.Refused("Enter one exact IPv4 or IPv6 address, not a range or a name.")
        if (exact in blocks.active(now)) return LocalPeerBlocks.Result.Refused(
            "$exact is blocked on this device on purpose. Unblock it in a transfer's Details first.")
        val current = store.read()
        if (exact in current) return LocalPeerBlocks.Result.Refused("$exact is already allowed.")
        val next = current + exact
        if (next.size > LocalPeerAllowStore.MAX) return LocalPeerBlocks.Result.Refused("The allowed list is full.")
        if (!store.write(next)) return LocalPeerBlocks.Result.Refused("The change could not be saved, so nothing changed.")
        return if (engine != null && engine.setAllowedPeerAddresses(next)) LocalPeerBlocks.Result.Applied
        else LocalPeerBlocks.Result.SavedNotConfirmed
    }

    /** Saved first, so a restart never keeps an override the person removed. */
    fun remove(engine: LocalTorrentEngine?, store: LocalPeerAllowJournal, address: String): LocalPeerBlocks.Result =
        deviceCommand(TransferActionKind.CLIENT_CONNECTION, LocalPeerBlocks::recorded) { removeNow(engine, store, address) }

    private fun removeNow(engine: LocalTorrentEngine?, store: LocalPeerAllowJournal, address: String): LocalPeerBlocks.Result {
        val next = store.read() - address
        if (!store.write(next)) return LocalPeerBlocks.Result.Refused("The change could not be saved, so it is still allowed.")
        return if (engine != null && engine.setAllowedPeerAddresses(next)) LocalPeerBlocks.Result.Applied
        else LocalPeerBlocks.Result.SavedNotConfirmed
    }

    fun check(engine: LocalTorrentEngine?, store: LocalPeerAllowJournal, blocks: LocalPeerBlockJournal,
              address: String, now: Long): CheckResult {
        val exact = LocalPeerAddress.canonical(address)
            ?: return CheckResult.Refused("Enter one exact IPv4 or IPv6 address, not a range or a name.")
        return CheckResult.Read(Check(exact, engine?.peerFilterBlocks(exact), exact in blocks.active(now),
            exact in store.read(), engine?.peerBlocklist()?.covers(exact) == true))
    }

    fun describe(check: Check): String {
        val now = when (check.blockedNow) {
            true -> "Transfers on this device refuse ${check.address} now."
            false -> "Transfers on this device accept ${check.address} now."
            null -> "The local engine is not running, so its filter could not be read."
        }
        val why = when {
            check.exactBlock -> " You blocked this exact address."
            check.allowed && check.listed -> " Your blocklist covers it, and you allowed it anyway."
            check.allowed -> " It is on your allowed list; your current blocklist does not cover it."
            check.listed -> " Your blocklist covers it."
            else -> " No block and no blocklist entry covers it."
        }
        return now + why
    }
}

internal interface LocalPeerOverridePort {
    fun allowed(): Set<String>
    fun allow(address: String, now: Long): LocalPeerBlocks.Result
    fun remove(address: String): LocalPeerBlocks.Result
    fun check(address: String, now: Long): LocalPeerOverrides.CheckResult
}

internal class EngineLocalPeerOverridePort(private val context: Context) : LocalPeerOverridePort {
    private val store get() = LocalPeerAllowStore(context)
    private val blocks get() = LocalPeerBlockStore(context)
    override fun allowed() = store.read()
    override fun allow(address: String, now: Long) =
        LocalPeerOverrides.allow(LocalEngineHolder.current(), store, blocks, address, now)
    override fun remove(address: String) = LocalPeerOverrides.remove(LocalEngineHolder.current(), store, address)
    override fun check(address: String, now: Long) =
        LocalPeerOverrides.check(LocalEngineHolder.current(), store, blocks, address, now)
}

/**
 * Options → Privacy & network, under the blocklist: check what the engine does with one address, and allow an
 * address a chosen list blocks by mistake. Everything runs off the main thread and reports the engine's readback.
 */
@Composable
internal fun LocalPeerFilterOverrides(
    portFactory: (Context) -> LocalPeerOverridePort = ::EngineLocalPeerOverridePort,
    clock: () -> Long = System::currentTimeMillis
) {
    val context = LocalContext.current.applicationContext
    val port = remember(context) { portFactory(context) }
    val scope = rememberCoroutineScope()
    var allowed by remember { mutableStateOf<Set<String>?>(null) }
    var input by remember { mutableStateOf("") }
    var check by remember { mutableStateOf<LocalPeerOverrides.Check?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    suspend fun reload() {
        allowed = withContext(Dispatchers.IO) {
            try { port.allowed() }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { emptySet() }
        }
    }
    LaunchedEffect(Unit) { reload() }
    fun run(work: suspend () -> Unit) {
        busy = true; message = null
        scope.launch { work(); reload(); busy = false }
    }
    fun describe(result: LocalPeerBlocks.Result, done: String, unconfirmed: String) = when (result) {
        LocalPeerBlocks.Result.Applied -> done
        LocalPeerBlocks.Result.SavedNotConfirmed -> unconfirmed
        is LocalPeerBlocks.Result.Refused -> result.reason
    }
    suspend fun <T> io(fallback: T, work: () -> T): T = withContext(Dispatchers.IO) {
        try { work() }
        catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (_: Exception) { fallback }
    }
    fun runCheck(address: String) = run {
        when (val read = io<LocalPeerOverrides.CheckResult>(LocalPeerOverrides.CheckResult.Refused("The address could not be checked.")) {
            port.check(address, clock()) }) {
            is LocalPeerOverrides.CheckResult.Read -> { check = read.check; message = LocalPeerOverrides.describe(read.check) }
            is LocalPeerOverrides.CheckResult.Refused -> { check = null; message = read.reason }
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Check or allow an address", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        Text("Lists can include addresses that should not be there. Check what transfers on this device do with one " +
            "address, and allow it if your blocklist covers it by mistake. Blocking refuses connections to and from " +
            "peers; it does not hide this device from trackers or DHT, and it does not change what other apps do.",
            style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(value = input, onValueChange = { input = it.take(64); check = null }, singleLine = true,
            label = { Text("IP address") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth().testTag("$OVERRIDE_TAG.input"))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedButton(onClick = { runCheck(input) }, enabled = !busy && input.isNotBlank(),
                modifier = Modifier.heightIn(min = 48.dp).testTag("$OVERRIDE_TAG.check")) { Text("Check") }
            val shown = check
            if (shown != null && shown.listed && !shown.allowed && !shown.exactBlock) OutlinedButton(onClick = {
                run {
                    val result = io<LocalPeerBlocks.Result>(LocalPeerBlocks.Result.Refused("The change could not be made.")) {
                        port.allow(shown.address, clock()) }
                    check = null
                    message = describe(result, "${shown.address} is allowed although your blocklist covers it.",
                        "${shown.address} was saved as allowed, but the engine did not confirm it. It applies the " +
                            "next time the engine starts.")
                }
            }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("$OVERRIDE_TAG.allow")) {
                Text("Allow ${shown.address}")
            }
        }
        val list = allowed
        if (!list.isNullOrEmpty()) {
            Text("Allowed despite the blocklist (${list.size})", style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { heading() })
            list.sorted().forEach { address ->
                OutlinedButton(onClick = {
                    run {
                        val result = io<LocalPeerBlocks.Result>(LocalPeerBlocks.Result.Refused("The change could not be made.")) {
                            port.remove(address) }
                        check = null
                        message = describe(result, "$address is no longer allowed; your blocklist applies to it again.",
                            "$address was removed from the allowed list, but the engine did not confirm it. It stays " +
                                "allowed until the engine restarts.")
                    }
                }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$OVERRIDE_TAG.remove")) {
                    Text("Stop allowing $address")
                }
            }
        }
        if (busy) Text("Working…", style = MaterialTheme.typography.bodySmall)
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$OVERRIDE_TAG.message")) }
    }
}

internal const val OVERRIDE_TAG = "chunks.options.peer_overrides"
