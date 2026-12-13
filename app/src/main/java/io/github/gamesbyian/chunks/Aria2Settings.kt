package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.Aria2GlobalLimits
import io.github.gamesbyian.chunks.rpc.Aria2Limit
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** A new authenticated receipt on every opening. No saved session ID or retained option dictionary. */
@Composable
internal fun Aria2Settings(profile: CombinedReadOnlyProtocolProfile) = key(profile.identityWitness) {
    val scope = rememberCoroutineScope()
    val ticket = remember { RemoteCredentialLock.capture() }
    fun current() = RemoteCredentialLock.current(ticket)
    var registration by remember { mutableStateOf<Aria2Rpc.RegistrationRead?>(null) }
    var limits by remember { mutableStateOf<Aria2GlobalLimits?>(null) }
    var busy by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }
    suspend fun load() {
        registration = null
        limits = null
        try {
            withTimeoutOrNull(60_000) {
                if (!current()) return@withTimeoutOrNull
                val read = profile.inspect()
                CombinedReadOnlyProtocolAdmission.accept(profile, read, System.currentTimeMillis())
                val owner = requireNotNull(read.ariaRegistration)
                val observed = owner.limits()
                if (current()) {
                    registration = owner
                    limits = observed
                }
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { /* Only display a fixed message below. */ }
        finally { busy = false }
    }
    LaunchedEffect(Unit) { load() }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        EnvironmentBadge(profile.label, server = true, environment = profile.environment)
        Text("aria2 client limits", Modifier.semantics { heading() })
        Text("Live settings affect all downloads on this daemon, including non-torrent jobs. " +
            "Restarting aria2 can restore its startup values. There are no separate seeding or checking limits here.")
        val bound = registration
        val before = limits
        if (busy) Text("Checking aria2 settings…")
        else if (bound == null || before == null || !current()) Text("Limits unavailable. Refresh or reconnect to this account.")
        else {
            val rows = Aria2Limit.entries.map { it.label + " · " + it.display(before[it]) } +
                "Active · ${before.queue.activeCount}   Waiting or paused · ${before.queue.rows.size}"
            CopyableClientSettingValues(before, rows, "Copy aria2 limits") { current() && before === limits && !busy }
            Aria2LimitForm(profile.label, before) { field, target ->
                if (!busy && before === limits && current()) {
                    busy = true
                    message = ""
                    scope.launch {
                        val outcome = withTimeoutOrNull(90_000) {
                            bound.limitEditor { current() && bound === registration }.apply(before, field, target)
                        }
                        val verified = (outcome as? SettingEditOutcome.Verified)?.observed
                        limits = if (current()) verified else null
                        busy = false
                        message = when {
                            !current() -> "Account changed. Reconnect to check the result."
                            verified != null -> "Verified on aria2 · ${field.label} · ${field.display(target)}"
                            outcome is SettingEditOutcome.Refused -> "Nothing sent. " + outcome.reason
                            outcome is SettingEditOutcome.ChangedSinceReview -> "Settings or jobs changed or could not be verified. Nothing sent."
                            outcome is SettingEditOutcome.Unchanged -> "Already set. Nothing sent."
                            else -> "Change unconfirmed. Refresh to check the result before trying again."
                        }
                    }
                }
            }
        }
        if (message.isNotEmpty()) Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        OutlinedButton(onClick = {
            busy = true
            message = ""
            scope.launch { load() }
        }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Refresh aria2 limits") }
    }
}

@Composable
internal fun Aria2LimitForm(label: String, before: Aria2GlobalLimits, submit: (Aria2Limit, Long) -> Unit) {
    var editing by remember(before) { mutableStateOf<Aria2Limit?>(null) }
    var input by remember(before) { mutableStateOf("") }
    var reviewing by remember(before) { mutableStateOf(false) }
    val field = editing
    if (field == null) {
        if (!before.idle) Text("Pause all active and waiting jobs to change concurrency.")
        Aria2Limit.entries.forEach { choice ->
            OutlinedButton(onClick = { input = ""; editing = choice }, modifier = Modifier.heightIn(min = 48.dp),
                enabled = choice != Aria2Limit.CONCURRENT || before.idle) { Text("Change ${choice.label}") }
        }
    } else {
        val target = input.toLongOrNull()?.takeIf { it in field.range && it != before[field] }
        if (reviewing && target != null) {
            Text("${field.label} on $label · ${field.display(before[field])} → ${field.display(target)}")
            if (field == Aria2Limit.CONCURRENT)
                Text("All ${before.queue.rows.size} queued jobs are paused. This affects future admissions. No Start request will be sent.")
            else Text("The new rate applies immediately across the whole daemon.")
            Button(onClick = { submit(field, target) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Apply aria2 limit") }
        } else {
            OutlinedTextField(input, { if (it.length <= 10 && it.all { c -> c in '0'..'9' }) input = it },
                label = { Text(field.label) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            Text(if (field == Aria2Limit.CONCURRENT) "Enter 1 to 10,000 downloads."
                else "Enter 1 to 2,147,483,647 bytes/s or 0 for unlimited.")
            Button(onClick = { reviewing = true }, enabled = target != null, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Review aria2 limit")
            }
        }
        TextButton(onClick = { editing = null; reviewing = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
    }
}
