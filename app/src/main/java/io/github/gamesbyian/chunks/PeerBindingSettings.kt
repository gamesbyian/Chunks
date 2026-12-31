package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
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
import io.github.gamesbyian.chunks.l10n.tr

private val touch = Modifier.heightIn(min = 48.dp)

private fun encryptionName(encryption: Encryption) = when (encryption) {
    Encryption.REQUIRED -> tr("peer_binding_settings.encrypted_peers_only", "Encrypted peers only")
    Encryption.PREFERRED -> tr("peer_binding_settings.encrypted_peers_first", "Encrypted peers first")
    Encryption.ALLOWED -> tr("peer_binding_settings.unencrypted_peers_first", "Unencrypted peers first")
    Encryption.DISABLED -> tr("peer_binding_settings.no_encryption", "No encryption")
    Encryption.UNKNOWN -> tr("peer_binding_settings.another_rule", "Another rule")
}

internal fun peerBindingLines(binding: ClientPeerBinding): List<String> = listOfNotNull(
    tr("peer_binding_settings.peer_port",
        "Peer port · {detail}",
        if (binding.random == true && binding.randomIsNow) tr("peer_binding_settings.random", "Random") else
        "${binding.ports.first}" + if (binding.ports.first == binding.ports.last) "" else tr("peer_binding_settings.to",
            " to {portsLast}",
            binding.ports.last)),
    binding.random?.takeUnless { binding.randomIsNow }?.let { tr("peer_binding_settings.random_port_at_each_start_on",
        "Random port at each start · {value, select, yes {On} other {Off}}",
        it) },
    binding.openPort?.let { if (it == 0L) tr("peer_binding_settings.open_for_peers_now_no", "Open for peers now · No") else tr("peer_binding_settings.open_for_peers_now_port",
        "Open for peers now · Port {value}",
        it) },
    "Encryption · " + if (binding.encryptions.isEmpty()) tr("peer_binding_settings.not_reported_by_this_client",
        "Not reported by this client") else encryptionName(binding.encryption),
    binding.network?.let { value -> tr("peer_binding_settings.network_for_peers",
        "Network for peers · {detail}",
        if (value.isEmpty()) tr("common.any", "Any") else
        binding.networks.firstOrNull { it.value == value }?.name ?: tr("peer_binding_settings.not_on_the_clients_device_now",
            "{value} (not on the client's device now)",
            value)) },
    binding.address?.takeIf { !binding.network.isNullOrEmpty() || it.isNotEmpty() }?.let { tr("peer_binding_settings.address_on_that_network",
        "Address on that network · {value}",
        it.ifEmpty { tr("common.any",
        "Any") }) },
    binding.listenOn?.let { tr("peer_binding_settings.accept_peers_on",
        "Accept peers on · {value}",
        it.ifEmpty { tr("common.every_network", "Every network") }) },
    binding.connectFrom?.let { tr("peer_binding_settings.connect_to_peers_from",
        "Connect to peers from · {value}",
        it.ifEmpty { tr("common.any", "Any") }) },
    binding.everyPeerOn?.let { tr("peer_binding_settings.address_for_all_peers",
        "Address for all peers · {value}",
        it.ifEmpty { tr("common.every_network", "Every network") }) },
    tr("peer_binding_settings.changes_here_last_until_the_client_restarts",
        "Changes here last until the client restarts. Its own settings file then applies again.").takeIf { binding.everyPeerOn != null })

/** O041: the port, network and encryption a client uses with peers, changed one reviewed setting at a time. */
@Composable
internal fun PeerBindingSettings(label: String, kind: String, editor: PeerBindingEditor, ownerCurrent: () -> Boolean) {
    val setting = remember(editor, label, kind) {
        ReviewedClientSetting<ClientPeerBinding, PeerBindingField, PeerBindingTarget>(
            title = tr("peer_binding_settings.peer_port_and_network", "{kind} · Peer port and network", kind), noun = tr("peer_binding_settings.peer_port_and_network_2", "peer port and network"), read = editor::read, apply = editor::apply,
            status = { binding -> when {
                binding.openPort == 0L -> tr("peer_binding_settings.this_client_is_not_accepting_peers_on",
                    "This client is not accepting peers on any port now. Check the network and port below.")
                !binding.network.isNullOrEmpty() && binding.networks.isNotEmpty() && binding.networks.none { it.value == binding.network } ->
                    tr("peer_binding_settings.the_chosen_network_is_not_on_the",
                        "The chosen network is not on the client's device now, so transfers cannot reach peers.")
                else -> tr("peer_binding_settings.confirmed_by_this_client", "Confirmed by this client.")
            } },
            values = { binding, current ->
                Text(tr("peer_binding_settings.these_are_for_traffic_with_peers_they",
                    "These are for traffic with peers. They do not change how Chunks reaches {kind}.",
                    kind), style = MaterialTheme.typography.bodySmall)
                CopyableClientSettingValues(editor, peerBindingLines(binding), tr("peer_binding_settings.copy_peer_port_and_network",
                    "Copy peer port and network"), current = current)
            },
            actions = { binding, edit -> PeerBindingActions(binding, edit) },
            editor = { binding, field, cancel, apply -> PeerBindingEdit(label, binding, field, cancel, apply) })
    }
    ReviewedClientSection(editor, setting, ownerCurrent)
}

@Composable
private fun PeerBindingActions(binding: ClientPeerBinding, edit: (PeerBindingField) -> Unit) = FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    @Composable fun action(text: String, field: PeerBindingField) = OutlinedButton(onClick = { edit(field) }, modifier = touch) { Text(text) }
    if (binding.random != true || !binding.randomIsNow) action(tr("peer_binding_settings.change_peer_port", "Change peer port"), PeerBindingField.PORT)
    binding.random?.let { action(if (it) tr("peer_binding_settings.turn_random_port_off", "Turn random port off") else tr("peer_binding_settings.turn_random_port_on", "Turn random port on"), PeerBindingField.RANDOM) }
    if (binding.encryptions.isNotEmpty()) action(tr("peer_binding_settings.change_encryption", "Change encryption"), PeerBindingField.ENCRYPTION)
    if (binding.network != null && (binding.networks.isNotEmpty() || binding.network.isNotEmpty())) action(tr("peer_binding_settings.change_network",
        "Change network"), PeerBindingField.NETWORK)
    if (!binding.address.isNullOrEmpty() || (!binding.network.isNullOrEmpty() && binding.address != null && binding.addresses.isNotEmpty()))
        action(tr("peer_binding_settings.change_address", "Change address"), PeerBindingField.ADDRESS)
    if (binding.listenOn != null) action(tr("peer_binding_settings.change_where_it_accepts_peers", "Change where it accepts peers"), PeerBindingField.LISTEN_ON)
    if (binding.connectFrom != null) action(tr("peer_binding_settings.change_where_it_connects_from", "Change where it connects from"), PeerBindingField.CONNECT_FROM)
    if (binding.everyPeerOn != null) action(tr("peer_binding_settings.change_address_for_peers", "Change address for peers"), PeerBindingField.EVERY_PEER)
}

@Composable
private fun PeerBindingEdit(label: String, binding: ClientPeerBinding, field: PeerBindingField, cancel: () -> Unit, apply: (PeerBindingTarget) -> Unit) {
    var target by remember(binding, field) { mutableStateOf<PeerBindingTarget?>(
        if (field == PeerBindingField.RANDOM) PeerBindingTarget.Switch(binding.random != true) else null) }
    when (field) {
        PeerBindingField.PORT -> PlaceOrPort(tr("peer_binding_settings.new_port_1024_to_65535", "New port, 1024 to 65535"), 5, KeyboardType.Number) { text ->
            target = text.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.toLongOrNull()?.let(PeerBindingTarget::Port) }
        PeerBindingField.RANDOM -> Unit
        PeerBindingField.ENCRYPTION -> PeerBindingChoices(binding.encryptions.map { encryptionName(it) to PeerBindingTarget.Rule(it) }, target) { target = it }
        PeerBindingField.NETWORK -> PeerBindingChoices(listOf(tr("peer_binding_settings.any_network", "Any network") to PeerBindingTarget.Place("")) +
            binding.networks.map { it.name to PeerBindingTarget.Place(it.value) }, target) { target = it }
        PeerBindingField.ADDRESS -> PeerBindingChoices(listOf(tr("peer_binding_settings.any_address", "Any address") to PeerBindingTarget.Place("")) +
            binding.addresses.map { it to PeerBindingTarget.Place(it) }, target) { target = it }
        PeerBindingField.LISTEN_ON, PeerBindingField.CONNECT_FROM, PeerBindingField.EVERY_PEER -> {
            PlaceOrPort(if (field == PeerBindingField.EVERY_PEER) tr("peer_binding_settings.ipv4_address_on_the_clients_device",
                "IPv4 address on the client's device") else
                tr("peer_binding_settings.interface_name_or_address_on_the_clients", "Interface name or address on the client's device"), 64, KeyboardType.Ascii) { text ->
                target = text.trim().takeIf { it.isNotEmpty() }?.let(PeerBindingTarget::Place) }
            if (!PeerBindingEditor.place(binding, field).isNullOrEmpty()) OutlinedButton(onClick = { apply(PeerBindingTarget.Place("")) }, modifier = touch) {
                Text(tr("peer_binding_settings.remove_this_restriction", "Remove this restriction"))
            }
        }
    }
    val problem = target?.let { PeerBindingEditor.representable(binding, field, it) }
    if (problem != null) Text("$problem.")
    Text(peerBindingReview(label, field, target, binding))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { target?.let(apply) }, enabled = target != null && problem == null, modifier = touch) { Text(tr("peer_binding_settings.apply_peer_network_change",
            "Apply peer network change")) }
        OutlinedButton(onClick = cancel, modifier = touch) { Text(tr("common.cancel", "Cancel")) }
    }
}

private fun peerBindingReview(label: String, field: PeerBindingField, target: PeerBindingTarget?, binding: ClientPeerBinding): String = when (field) {
    PeerBindingField.PORT -> tr("peer_binding_settings.accepts_peers_on_this_port_from_now",
        "{label} accepts peers on this port from now on. A router or firewall rule for the old port no longer applies.",
        label)
    PeerBindingField.RANDOM -> if ((target as? PeerBindingTarget.Switch)?.on == true) tr("peer_binding_settings.a_fixed_router_or_firewall_rule_then",
        "{detail} A fixed router or firewall rule then no longer matches.",
        (if (binding.randomIsNow) tr("peer_binding_settings.use_a_random_port_on_from_now",
        "Use a random port on {label} from now on?",
        label)
        else tr("peer_binding_settings.choose_a_new_port_each_time_starts", "Choose a new port each time {label} starts?", label)))
        else tr("peer_binding_settings.use_the_fixed_port_on", "Use the fixed port {portsFirst} on {label}?", binding.ports.first, label)
    PeerBindingField.ENCRYPTION -> when ((target as? PeerBindingTarget.Rule)?.encryption) {
        Encryption.REQUIRED -> tr("peer_binding_settings.then_refuses_every_peer_that_does_not",
            "{label} then refuses every peer that does not use encryption, so some transfers can find fewer peers.",
            label)
        Encryption.DISABLED -> tr("peer_binding_settings.then_refuses_peers_that_accept_only_encryption",
            "{label} then refuses peers that accept only encryption.",
            label)
        else -> tr("peer_binding_settings.this_is_a_rule_for_connections_with",
            "This is a rule for connections with peers. It does not hide transfers from trackers or other peers.")
    }
    else -> if ((target as? PeerBindingTarget.Place)?.value == "") tr("peer_binding_settings.can_then_use_every_network_it_has",
        "{label} can then use every network it has, also when a VPN is down.",
        label)
        else tr("peer_binding_settings.then_uses_only_this_for_peers_if",
            "{label} then uses only this for peers. If it goes away, such as a VPN that stops, transfers stop until it returns.",
            label)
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
