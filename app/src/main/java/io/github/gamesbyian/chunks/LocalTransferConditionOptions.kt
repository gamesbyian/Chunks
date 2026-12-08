package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LocalTransferConditionOptions(modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var saved by remember(context) { mutableStateOf<LocalTransferConditions?>(null) }
    var observed by remember(context) { mutableStateOf<DeviceTransferConditions?>(null) }
    var attemptedRead by remember(context) { mutableStateOf(false) }
    var proposed by remember(context) { mutableStateOf<LocalTransferConditions?>(null) }
    var message by remember(context) { mutableStateOf<String?>(null) }
    var saving by remember(context) { mutableStateOf(false) }
    LaunchedEffect(context) {
        saved = withContext(Dispatchers.IO) {
            try {
                LocalTransferConditionStore(context).read()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
        }
        attemptedRead = true
        while (true) {
            observed = withContext(Dispatchers.IO) { DeviceTransferConditions.read(context) }
            delay(3_000)
        }
    }
    val savedConditions = saved
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Transfer conditions", style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() })
        SettingScopeNote(LOCAL_ENVIRONMENT_LABEL)
        Text("While Chunks monitors transfers, a network or power change can pause activity on this device. " +
            "Use Start to resume a paused transfer.", style = MaterialTheme.typography.bodySmall)

        if (savedConditions == null) {
            Text(if (attemptedRead) "Transfer conditions are unavailable." else "Reading transfer conditions…")
        } else {
            var wifi by remember(savedConditions) { mutableStateOf(savedConditions.requireWifi) }
            var unmetered by remember(savedConditions) { mutableStateOf(savedConditions.requireUnmetered) }
            var charging by remember(savedConditions) { mutableStateOf(savedConditions.requireCharging) }
            var battery by remember(savedConditions) { mutableStateOf(savedConditions.minimumBatteryPercent?.toString().orEmpty()) }
            val minimum = battery.toIntOrNull()?.takeIf { it in 1..100 }
            val draftValid = battery.isBlank() || minimum != null
            val draft = LocalTransferConditions(wifi, unmetered, charging, minimum)
            if (!savedConditions.enabled) Text("Automatic pause is off.")
            else observed?.let {
                val unmet = savedConditions.unmet(it)
                Text(if (unmet.isEmpty()) "Current conditions are met." else "Waiting for " + unmet.joinToString(", ") + ".",
                    style = MaterialTheme.typography.bodyMedium)
            }
            ConditionChoice("Require Wi-Fi", wifi, proposed == null && !saving) { wifi = it }
            ConditionChoice("Require an unmetered connection", unmetered, proposed == null && !saving) { unmetered = it }
            ConditionChoice("Require charging", charging, proposed == null && !saving) { charging = it }
            OutlinedTextField(value = battery, onValueChange = { battery = it.take(3) },
                label = { Text("Minimum battery percent") }, supportingText = { Text("Leave blank for any battery level.") },
                isError = !draftValid, enabled = proposed == null && !saving, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
            val review = proposed
            if (review == null) {
                OutlinedButton(onClick = { proposed = draft; message = null },
                    enabled = draftValid && draft != savedConditions && !saving,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Review transfer conditions") }
            } else {
                Text(if (review.enabled)
                    "Apply these requirements to current and future activity on this device? " +
                        "Chunks checks them while monitoring transfers and pauses eligible jobs when a requirement is unmet."
                    else "Turn off automatic pause for these conditions?",
                    style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = {
                    if (saving) return@OutlinedButton
                    saving = true
                    scope.launch {
                        try {
                            val updated = withContext(Dispatchers.IO) {
                                try {
                                    val store = LocalTransferConditionStore(context)
                                    store.save(savedConditions, review) to store.read()
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    null
                                }
                            }
                            updated?.let { saved = it.second }
                            message = if (updated?.first == true) "Transfer conditions saved."
                                else "The change could not be confirmed. Check the saved conditions."
                            proposed = null
                        } finally {
                            saving = false
                        }
                    }
                }, enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) { Text("Apply transfer conditions") }
                OutlinedButton(onClick = { proposed = null }, enabled = !saving,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
            }
        }
        message?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

@Composable
private fun ConditionChoice(label: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, enabled = enabled, onCheckedChange = null)
    }
}
