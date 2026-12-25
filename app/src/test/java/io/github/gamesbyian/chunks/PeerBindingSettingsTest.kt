package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import io.github.gamesbyian.chunks.rpc.ClientPeerBinding
import io.github.gamesbyian.chunks.rpc.NativeNetwork.Encryption
import io.github.gamesbyian.chunks.rpc.PeerBindingClient
import io.github.gamesbyian.chunks.rpc.PeerBindingEditor
import io.github.gamesbyian.chunks.rpc.PeerBindingField
import io.github.gamesbyian.chunks.rpc.PeerBindingTarget
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O041: the review of a client's peer port and network. PeerBindingInteropTest covers the wire on real clients. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h2400dp")
class PeerBindingSettingsTest {
    @get:Rule val rule = createComposeRule()

    private class Fake(var now: ClientPeerBinding, var networks: List<ClientPeerBinding.Choice> = emptyList(), var open: Long? = null) : PeerBindingClient,
        TorrentClient by TransmissionClient(RemoteCredentials("https://example.invalid/transmission/rpc", "", "")) {
        val writes = mutableListOf<Pair<PeerBindingField, PeerBindingTarget>>()
        override suspend fun peerBinding() = now.copy().now(networks, listOf("10.8.0.2"), open)
        override suspend fun setPeerBinding(field: PeerBindingField, target: PeerBindingTarget) {
            writes += field to target
            now = when (target) {
                is PeerBindingTarget.Port -> now.copy(ports = target.port..target.port)
                is PeerBindingTarget.Switch -> now.copy(random = target.on)
                is PeerBindingTarget.Rule -> now.copy(encryption = target.encryption)
                is PeerBindingTarget.Place -> when (field) {
                    PeerBindingField.NETWORK -> now.copy(network = target.value)
                    PeerBindingField.ADDRESS -> now.copy(address = target.value)
                    PeerBindingField.EVERY_PEER -> now.copy(everyPeerOn = target.value)
                    PeerBindingField.LISTEN_ON -> now.copy(listenOn = target.value)
                    else -> now.copy(connectFrom = target.value)
                }
            }
        }
    }
    private val rules = listOf(Encryption.REQUIRED, Encryption.PREFERRED, Encryption.DISABLED)
    private fun show(client: Fake) = rule.setContent { Column(Modifier.verticalScroll(rememberScrollState())) {
        PeerBindingSettings("Home", "qBittorrent", PeerBindingEditor(client, 2, 1)) { true }
    } }
    private fun await(text: String) = rule.waitUntil(5_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    @Test fun peersAreBoundToTheVpnAndItsLossIsShown() {
        val client = Fake(ClientPeerBinding(51_413L..51_413L, null, false, Encryption.PREFERRED, rules, network = "", address = ""),
            listOf(ClientPeerBinding.Choice("eth0", "eth0"), ClientPeerBinding.Choice("VPN", "tun0")))
        show(client)
        await("Network for peers · Any")
        rule.onNodeWithText("Change address").assertDoesNotExist()
        rule.onNodeWithText("Change network").performScrollTo().performClick()
        rule.onNodeWithText("Apply peer network change").assertIsNotEnabled()
        rule.onNodeWithText("VPN").performClick()
        rule.onNodeWithText("If it goes away, such as a VPN that stops", substring = true).assertExists()
        client.networks = client.networks.take(2)
        rule.onNodeWithText("Apply peer network change").performClick()
        await("Network for peers · VPN")
        assertEquals(listOf(PeerBindingField.NETWORK to PeerBindingTarget.Place("tun0")), client.writes)
        client.networks = client.networks.take(1)
        rule.onNodeWithText("Refresh peer port and network").performScrollTo().performClick()
        await("The chosen network is not on the client's device now, so transfers cannot reach peers.")
        rule.onNodeWithText("Network for peers · tun0 (not on the client's device now)").assertExists()
    }

    @Test fun aPortOutsideTheRangeCannotBeApplied() {
        val client = Fake(ClientPeerBinding(6_881L..6_891L, false, true, Encryption.UNKNOWN, rules, listenOn = "", connectFrom = ""), open = 0)
        show(client)
        await("This client is not accepting peers on any port now. Check the network and port below.")
        rule.onNodeWithText("Peer port · 6881 to 6891").assertExists()
        rule.onNodeWithText("Change peer port").performScrollTo().performClick()
        rule.onNodeWithText("New port, 1024 to 65535").performTextInput("80")
        rule.onNodeWithText("Apply peer network change").assertIsNotEnabled()
        rule.onNodeWithText("New port, 1024 to 65535").performTextInput("80")
        rule.onNodeWithText("Apply peer network change").performClick()
        await("Peer port · 8080")
        assertEquals(1, client.writes.size)
    }

    @Test fun oneAddressForAllPeersIsReviewedAndItsLifetimeIsShown() {
        val client = Fake(ClientPeerBinding(6_881L..6_881L, null, false, Encryption.UNKNOWN, emptyList(), everyPeerOn = ""))
        show(client)
        await("Address for all peers · Every network")
        rule.onNodeWithText("Encryption · Not reported by this client").assertExists()
        rule.onNodeWithText("Changes here last until the client restarts.", substring = true).assertExists()
        rule.onNodeWithText("Change encryption").assertDoesNotExist()
        rule.onNodeWithText("Change address for peers").performScrollTo().performClick()
        rule.onNodeWithText("IPv4 address on the client's device").performTextInput("tun0")
        rule.onNodeWithText("Apply peer network change").assertIsNotEnabled()
        rule.onNodeWithText("IPv4 address on the client's device").performTextReplacement("10.8.0.2")
        rule.onNodeWithText("Apply peer network change").performScrollTo().performClick()
        await("Address for all peers · 10.8.0.2")
        assertEquals(listOf(PeerBindingField.EVERY_PEER to PeerBindingTarget.Place("10.8.0.2")), client.writes)
    }

    @Test fun choicesTheClientCannotKeepSendNothing() = runBlocking {
        val client = Fake(ClientPeerBinding(1L..1L, true, true, Encryption.PREFERRED, rules, listenOn = "", network = "eth0", address = "10.0.0.2"),
            listOf(ClientPeerBinding.Choice("VPN", "tun0")))
        val editor = PeerBindingEditor(client, 2, 1)
        val reviewed = requireNotNull(editor.read())
        for ((field, target) in listOf(
            PeerBindingField.PORT to PeerBindingTarget.Port(8080), // A random port is in use.
            PeerBindingField.ENCRYPTION to PeerBindingTarget.Rule(Encryption.ALLOWED),
            PeerBindingField.NETWORK to PeerBindingTarget.Place("tun0"), // The old network's address would stay.
            PeerBindingField.NETWORK to PeerBindingTarget.Place("tun9"),
            PeerBindingField.ADDRESS to PeerBindingTarget.Place("10.0.0.9"),
            PeerBindingField.CONNECT_FROM to PeerBindingTarget.Place("eth0"),
            PeerBindingField.LISTEN_ON to PeerBindingTarget.Place("fe80::1"),
            PeerBindingField.LISTEN_ON to PeerBindingTarget.Place("eth0,eth1")
        )) assertTrue("$field $target", editor.apply(reviewed, field, target) is SettingEditOutcome.Refused)
        client.now = client.now.copy(address = "")
        assertTrue(editor.apply(reviewed, PeerBindingField.LISTEN_ON, PeerBindingTarget.Place("tun0")) is SettingEditOutcome.ChangedSinceReview)
        assertTrue(client.writes.isEmpty())
    }
}
