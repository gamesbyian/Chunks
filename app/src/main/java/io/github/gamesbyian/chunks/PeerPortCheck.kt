package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.LocalReachability
import io.github.gamesbyian.chunks.rpc.RemotePeerAddress
import io.github.gamesbyian.chunks.rpc.RemotePeerSource
import io.github.gamesbyian.chunks.rpc.withDirectSocket
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.OpenFailException
import io.github.gamesbyian.chunks.l10n.tr

/** O078: one plain TCP connection to a peer port, closed at once. Nothing is sent to the port and nothing is announced. */
internal object PeerPortCheck {
    /** SILENT is kept apart from REFUSED: a dropped packet does not say who dropped it. UNKNOWN means no test was made. */
    enum class Result { OPEN, REFUSED, SILENT, UNKNOWN }

    private suspend fun fromHere(address: InetAddress, port: Int, timeoutMillis: Int = 10_000): Result = try {
        withDirectSocket(address, port, timeoutMillis) { Result.OPEN } ?: Result.SILENT
    } catch (_: java.net.SocketTimeoutException) { Result.SILENT
    } catch (failure: ConnectException) { if (refused(failure.message)) Result.REFUSED else Result.UNKNOWN
    } catch (_: IOException) { Result.UNKNOWN }

    /** The server opens the connection, so this shows what a peer at that server would see. */
    fun fromServer(ssh: SSHClient, address: String, port: Int): Result = try {
        ssh.newDirectConnection(address, port).use { it.open() }
        Result.OPEN
    } catch (failure: OpenFailException) {
        when {
            failure.reason != OpenFailException.Reason.CONNECT_FAILED -> Result.UNKNOWN
            refused(failure.message) -> Result.REFUSED
            failure.message.orEmpty().contains("timed out", ignoreCase = true) -> Result.SILENT
            // No route, no IPv6 at the server, or a reason it does not give.
            else -> Result.UNKNOWN
        }
    } catch (failure: IOException) {
        if (generateSequence<Throwable>(failure) { it.cause }.any { it is java.util.concurrent.TimeoutException }) Result.SILENT else throw failure
    }

    private fun refused(message: String?) = message.orEmpty().contains("refused", ignoreCase = true)

    /** One sentence with its time, origin and target. */
    fun describe(result: Result, origin: String, who: String, at: String, time: String) = when (result) {
        Result.OPEN -> tr("peer_port_check.open_at_connected_to_at",
            "Open at {time}. {origin} connected to {who} at {at}.",
            time, origin, who, at)
        Result.REFUSED -> tr("peer_port_check.closed_at_the_connection_from_to_was",
            "Closed at {time}. The connection from {origin} to {at} was refused. Nothing accepts peers there, or a router or firewall " +
            "turned it away.",
            time, origin, at)
        Result.SILENT -> tr("peer_port_check.no_answer_at_got_no_reply_from",
            "No answer at {time}. {origin} got no reply from {at}. A firewall or router probably drops the connection.",
            time, origin, at)
        Result.UNKNOWN -> tr("peer_port_check.unknown_at_could_not_make_the_test",
            "Unknown at {time}. {origin} could not make the test, so the port may be open or closed.",
            time, origin)
    }

    fun endpoint(address: String, port: Int) = if (':' in address) "[$address]:$port" else "$address:$port"

    /** The client's own reported port at the one address its peers reach it at. */
    suspend fun client(label: String, source: suspend () -> RemotePeerSource?, time: () -> String = ::clock,
                       resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
                       current: () -> Boolean = { true }): String {
        if (!current()) return tr("common.this_client_changed_open_it_in_transfers", "This client changed. Open it in Transfers instead.")
        val listener = source()?.takeIf { it.listenPort in 1L..65_535L }
            ?: return tr("peer_port_check.did_not_report_one_exact_incoming_port",
                "{label} did not report one exact incoming port, so there is nothing to test.",
                label)
        return when (val at = RemotePeerAddress.resolve(listener, resolve, null)) {
            is RemotePeerAddress.Refused ->
                if (at.addressProblem) tr("peer_port_check.chunks_could_not_find_an_address_for",
                    "Chunks could not find an address for {label}.",
                    label) else at.reason
            is RemotePeerAddress.At -> {
                if (!current()) return tr("common.this_client_changed_open_it_in_transfers",
                    "This client changed. Open it in Transfers instead.")
                val port = listener.listenPort.toInt()
                val near = LocalReachability.addressKind(at.literal) != LocalReachability.AddressKind.PUBLIC
                val outcome = fromHere(at.address, port)
                if (!current()) return tr("common.this_client_changed_open_it_in_transfers",
                    "This client changed. Open it in Transfers instead.")
                describe(outcome, tr("common.this_device_2", "This device"), label, endpoint(at.literal, port), time()) +
                    if (near) tr("peer_port_check.this_address_is_on_a_private_network",
                        " This address is on a private network, so it says nothing about peers on the internet.") else ""
            }
        }
    }

    /** This device's own port, tried from a server the person already signed in to. */
    fun local(facts: LocalReachability, server: String, time: () -> String = ::clock,
              current: () -> Boolean = { true }, connect: () -> SSHClient): List<String> {
        if (!current()) return emptyList()
        val port = facts.listenPort ?: return listOf(tr("peer_port_check.this_device_is_not_listening_for_peers",
            "This device is not listening for peers, so there is nothing to test."))
        if (facts.externalAddresses.isEmpty()) return listOf(tr("peer_port_check.no_peer_has_told_this_device_its",
            "No peer has told this device its public address yet. Leave a transfer running for a few minutes, then check again."))
        val (public, shared) = facts.externalAddresses.partition {
            LocalReachability.addressKind(it) == LocalReachability.AddressKind.PUBLIC }
        val lines = if (public.isEmpty()) emptyList() else connect().use { ssh ->
            public.map {
                if (!current()) return emptyList()
                describe(fromServer(ssh, it, port), server, tr("common.this_device", "this device"), endpoint(it, port), time())
            }
        }
        if (!current()) return emptyList()
        return lines + shared.map { tr("peer_port_check.peers_see_which_is_not_a_public",
            "Peers see {value}, which is not a public address. Peers on the internet cannot connect to it.",
            it) }
    }

    private fun clock(): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())
}

/** Runs once per press. A result for a different owner or time is dropped. */
@Composable
private fun PortCheckButton(action: String, tag: String, current: () -> Boolean, run: suspend (() -> Boolean) -> List<String>) {
    val scope = rememberCoroutineScope()
    val allowed by rememberUpdatedState(current)
    var busy by remember { mutableStateOf(false) }
    var said by remember { mutableStateOf(emptyList<String>()) }
    OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag), onClick = {
        if (!busy && allowed()) {
            busy = true
            said = emptyList()
            scope.launch {
                try {
                    val lines = try { withContext(Dispatchers.IO) { run { isActive && allowed() } } }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { listOf(tr("peer_port_check.the_test_could_not_be_run_refresh",
                            "The test could not be run. Refresh or sign in again.")) }
                    if (allowed()) said = lines
                } finally { busy = false }
            }
        }
    }) { Text(if (busy) tr("peer_port_check.testing", "Testing…") else action) }
    said.forEach { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}

/** O078: whether a connected client's own peer port accepts a connection from this device. */
@Composable
internal fun ClientPortFromHere(label: String, owner: Any, current: () -> Boolean, source: suspend () -> RemotePeerSource?) = key(owner) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("peer_port_check.this_device_can_connect_to_s_incoming",
            "This device can connect to {label}'s incoming port once and close the connection. No other service is used. Some clients " +
            "listen only while a torrent is running.",
            label), style = MaterialTheme.typography.bodySmall)
        PortCheckButton(tr("peer_port_check.test_s_port_from_this_device", "Test {label}'s port from this device", label), CLIENT_PORT_TAG, current) { active ->
            listOf(PeerPortCheck.client(label, source, current = active))
        }
    }
}

/** O078: this device's port, tested from the person's own servers. Only accounts signed in now are offered. */
@Composable
internal fun LocalPortFromServers(facts: LocalReachability, current: () -> Boolean) {
    val sessions = SftpReadRoutes.reviewedSessions().distinctBy { it.label }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (sessions.isEmpty()) {
            Text(tr("peer_port_check.to_test_this_port_from_outside_sign",
                "To test this port from outside, sign in to an SFTP folder in a connected client's transfer Details, then check " +
                "again. That server makes the connection."), style = MaterialTheme.typography.bodySmall)
        } else {
            Text(tr("peer_port_check.your_own_server_can_try_to_connect",
                "Your own server can try to connect to this device. It sees this device's public address, and no other service is " +
                "used. The server must allow port forwarding for this account."), style = MaterialTheme.typography.bodySmall)
            sessions.forEach { session ->
                key(session, facts) {
                    PortCheckButton(tr("peer_port_check.test_this_port_from", "Test this port from {sessionLabel}", session.label), LOCAL_PORT_TAG, { current() && session.live() }) { active ->
                        PeerPortCheck.local(facts, session.label, current = active) { session.connect(active) }
                    }
                }
            }
        }
    }
}

internal const val CLIENT_PORT_TAG = "chunks.port_check.client"
internal const val LOCAL_PORT_TAG = "chunks.port_check.local"
