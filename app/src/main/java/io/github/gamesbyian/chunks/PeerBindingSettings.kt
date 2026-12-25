package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.ClientPeerBinding
import io.github.gamesbyian.chunks.rpc.NativeNetwork.Encryption
import io.github.gamesbyian.chunks.rpc.PeerBindingEditor
import io.github.gamesbyian.chunks.rpc.PeerBindingField
import io.github.gamesbyian.chunks.rpc.PeerBindingTarget

private val touch = Modifier.heightIn(min = 48.dp)

private fun encryptionName(encryption: Encryption) = when (encryption) {
    Encryption.REQUIRED -> "Encrypted peers only"
    Encryption.PREFERRED -> "Encrypted peers first"
    Encryption.ALLOWED -> "Unencrypted peers first"
    Encryption.DISABLED -> "No encryption"
    Encryption.UNKNOWN -> "Another rule"
}

internal fun peerBindingLines(binding: ClientPeerBinding): List<String> = listOfNotNull(
    "Peer port · " + if (binding.random == true && binding.randomIsNow) "Random" else
        "${binding.ports.first}" + if (binding.ports.first == binding.ports.last) "" else " to ${binding.ports.last}",
    binding.random?.takeUnless { binding.randomIsNow }?.let { "Random port at each start · " + if (it) "On" else "Off" },
    binding.openPort?.let { if (it == 0L) "Open for peers now · No" else "Open for peers now · Port $it" },
    "Encryption · " + if (binding.encryptions.isEmpty()) "Not reported by this client" else encryptionName(binding.encryption),
    binding.network?.let { value -> "Network for peers · " + if (value.isEmpty()) "Any" else
        binding.networks.firstOrNull { it.value == value }?.name ?: "$value (not on the client's device now)" },
    binding.address?.takeIf { !binding.network.isNullOrEmpty() || it.isNotEmpty() }?.let { "Address on that network · " + it.ifEmpty { "Any" } },
    binding.listenOn?.let { "Accept peers on · " + it.ifEmpty { "Every network" } },
    binding.connectFrom?.let { "Connect to peers from · " + it.ifEmpty { "Any" } },
    binding.everyPeerOn?.let { "Address for all peers · " + it.ifEmpty { "Every network" } },
    "Changes here last until the client restarts. Its own settings file then applies again.".takeIf { binding.everyPeerOn != null })

/** O041: the port, network and encryption a client uses with peers, changed one reviewed setting at a time. */
@Composable
internal fun PeerBindingSettings(label: String, kind: String, editor: PeerBindingEditor, ownerCurrent: () -> Boolean) {
    val setting = remember(editor, label, kind) {
        ReviewedClientSetting<ClientPeerBinding, PeerBindingField, PeerBindingTarget>(
            title = "$kind · Peer port and network", noun = "peer port and network", read = editor::read, apply = editor::apply,
            status = { binding -> when {
                binding.openPort == 0L -> "This client is not accepting peers on any port now. Check the network and port below."
                !binding.network.isNullOrEmpty() && binding.networks.isNotEmpty() && binding.networks.none { it.value == binding.network } ->
                    "The chosen network is not on the client's device now, so transfers cannot reach peers."
                else -> "Confirmed by this client."
            } },
            values = { binding, current ->
                Text("These are for traffic with peers. They do not change how Chunks reaches $kind.", style = MaterialTheme.typography.bodySmall)
                CopyableClientSettingValues(editor, peerBindingLines(binding), "Copy peer port and network", current = current)
            },
            actions = { binding, edit -> PeerBindingActions(binding, edit) },
            editor = { binding, field, cancel, apply -> PeerBindingEdit(label, binding, field, cancel, apply) })
    }
    ReviewedClientSection(editor, setting, ownerCurrent)
}

@Composable
private fun PeerBindingActions(binding: ClientPeerBinding, edit: (PeerBindingField) -> Unit) = FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    @Composable fun action(text: String, field: PeerBindingField) = OutlinedButton(onClick = { edit(field) }, modifier = touch) { Text(text) }
    if (binding.random != true || !binding.randomIsNow) action("Change peer port", PeerBindingField.PORT)
    binding.random?.let { action(if (it) "Turn random port off" else "Turn random port on", PeerBindingField.RANDOM) }
    if (binding.encryptions.isNotEmpty()) action("Change encryption", PeerBindingField.ENCRYPTION)
    if (binding.network != null && (binding.networks.isNotEmpty() || binding.network.isNotEmpty())) action("Change network", PeerBindingField.NETWORK)
    if (!binding.address.isNullOrEmpty() || (!binding.network.isNullOrEmpty() && binding.address != null && binding.addresses.isNotEmpty()))
        action("Change address", PeerBindingField.ADDRESS)
    if (binding.listenOn != null) action("Change where it accepts peers", PeerBindingField.LISTEN_ON)
    if (binding.connectFrom != null) action("Change where it connects from", PeerBindingField.CONNECT_FROM)
    if (binding.everyPeerOn != null) action("Change address for peers", PeerBindingField.EVERY_PEER)
}

@Composable
private fun PeerBindingEdit(label: String, binding: ClientPeerBinding, field: PeerBindingField, cancel: () -> Unit, apply: (PeerBindingTarget) -> Unit) {
    var target by remember(binding, field) { mutableStateOf<PeerBindingTarget?>(
        if (field == PeerBindingField.RANDOM) PeerBindingTarget.Switch(binding.random != true) else null) }
    when (field) {
        PeerBindingField.PORT -> PlaceOrPort("New port, 1024 to 65535", 5, KeyboardType.Number) { text ->
            target = text.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.toLongOrNull()?.let(PeerBindingTarget::Port) }
        PeerBindingField.RANDOM -> Unit
        PeerBindingField.ENCRYPTION -> PeerBindingChoices(binding.encryptions.map { encryptionName(it) to PeerBindingTarget.Rule(it) }, target) { target = it }
        PeerBindingField.NETWORK -> PeerBindingChoices(listOf("Any network" to PeerBindingTarget.Place("")) +
            binding.networks.map { it.name to PeerBindingTarget.Place(it.value) }, target) { target = it }
        PeerBindingField.ADDRESS -> PeerBindingChoices(listOf("Any address" to PeerBindingTarget.Place("")) +
            binding.addresses.map { it to PeerBindingTarget.Place(it) }, target) { target = it }
        PeerBindingField.LISTEN_ON, PeerBindingField.CONNECT_FROM, PeerBindingField.EVERY_PEER -> {
            PlaceOrPort(if (field == PeerBindingField.EVERY_PEER) "IPv4 address on the client's device" else
                "Interface name or address on the client's device", 64, KeyboardType.Ascii) { text ->
                target = text.trim().takeIf { it.isNotEmpty() }?.let(PeerBindingTarget::Place) }
            if (!PeerBindingEditor.place(binding, field).isNullOrEmpty()) OutlinedButton(onClick = { apply(PeerBindingTarget.Place("")) }, modifier = touch) {
                Text("Remove this restriction")
            }
        }
    }
    val problem = target?.let { PeerBindingEditor.representable(binding, field, it) }
    if (problem != null) Text("$problem.")
    Text(peerBindingReview(label, field, target, binding))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { target?.let(apply) }, enabled = target != null && problem == null, modifier = touch) { Text("Apply peer network change") }
        OutlinedButton(onClick = cancel, modifier = touch) { Text("Cancel") }
    }
}

private fun peerBindingReview(label: String, field: PeerBindingField, target: PeerBindingTarget?, binding: ClientPeerBinding): String = when (field) {
    PeerBindingField.PORT -> "$label accepts peers on this port from now on. A router or firewall rule for the old port no longer applies."
    PeerBindingField.RANDOM -> if ((target as? PeerBindingTarget.Switch)?.on == true) (if (binding.randomIsNow) "Use a random port on $label from now on?"
        else "Choose a new port each time $label starts?") + " A fixed router or firewall rule then no longer matches."
        else "Use the fixed port ${binding.ports.first} on $label?"
    PeerBindingField.ENCRYPTION -> when ((target as? PeerBindingTarget.Rule)?.encryption) {
        Encryption.REQUIRED -> "$label then refuses every peer that does not use encryption, so some transfers can find fewer peers."
        Encryption.DISABLED -> "$label then refuses peers that accept only encryption."
        else -> "This is a rule for connections with peers. It does not hide transfers from trackers or other peers."
    }
    else -> if ((target as? PeerBindingTarget.Place)?.value == "") "$label can then use every network it has, also when a VPN is down."
        else "$label then uses only this for peers. If it goes away, such as a VPN that stops, transfers stop until it returns."
}

@Composable
private fun PlaceOrPort(title: String, limit: Int, keyboard: KeyboardType, change: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    OutlinedTextField(text, { text = it.take(limit); change(text) }, singleLine = true, label = { Text(title) },
        keyboardOptions = KeyboardOptions(keyboardType = keyboard), modifier = Modifier.fillMaxWidth())
}

@Composable
private fun PeerBindingChoices(choices: List<Pair<String, PeerBindingTarget>>, selected: PeerBindingTarget?, choose: (PeerBindingTarget) -> Unit) = Column {
    choices.forEach { (name, choice) -> FilterChip(selected == choice, { choose(choice) }, { Text(name) }, modifier = touch) }
}
