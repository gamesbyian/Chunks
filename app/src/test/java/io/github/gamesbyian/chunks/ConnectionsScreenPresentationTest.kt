package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.input.ImeAction
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.model.RemoteBackendIdentity
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Connections manages verified profiles and setup, never an alternative queue list. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class ConnectionsScreenPresentationTest {
    @get:Rule val rule = createComposeRule()

    private fun render(
        profiles: List<RememberedRemoteProfileRoster.Profile> = emptyList(),
        connected: String? = null,
        onProfile: (RememberedRemoteProfileRoster.Profile) -> Unit = {},
        onViewCurrent: () -> Unit = {},
        onDisconnect: () -> Unit = {},
        onAdd: () -> Unit = {},
        name: String = "",
        loading: Boolean = false,
        remote: RTorrentRemote? = null,
        openClientSettings: NativeClientSettingsTarget? = null,
        connectedProtocolId: String? = null,
        savedProtocols: List<RememberedRemoteProtocolProfiles.Profile> = emptyList(),
        onView: (RememberedRemoteProtocolProfiles.Profile, BiglyAccount.Panel) -> Unit = { _, _ -> },
        connectedTransient: CombinedReadOnlyProtocolProfile? = null,
        onClientSettingsOpened: () -> Unit = {},
        newlyConnected: () -> RememberedRemoteProfileRoster.Profile? = { null }
    ) {
        rule.setContent {
            ChunksTheme {
                ConnectionScreen(
                    endpoint = "", username = "", secret = io.github.gamesbyian.chunks.SecretDraft(),
                    error = null, loading = loading,
                    rememberLogin = true, savedLoginPresent = profiles.isNotEmpty(),
                    savedProfiles = profiles, credentialNotice = null,
                    connectedSessionName = newlyConnected()?.label ?: connected,
                    connectedProfileId = newlyConnected()?.id,
                    remoteForDefaultFolder = remote,
                    onViewConnectedTransfers = onViewCurrent,
                    onDisconnectCurrent = onDisconnect,
                    onAddConnection = onAdd,
                    connectionName = name,
                    onOpenProfileTransfers = onProfile,
                    onRememberLogin = {},
                    onForgetLogin = {},
                    onSelectProfile = {},
                    onRenameProfile = { _, _ -> false },
                    onForgetProfile = {},
                    onLocalZipReview = {},
                    onInspectSnapshot = {},
                    onLocalEngine = {},
                    onEndpoint = {}, onUsername = {},
                    onConnect = {},
                    openClientSettings = openClientSettings,
                    readOnlySavedProfiles = savedProtocols,
                    onViewReadOnlyProfile = onView,
                    readOnlyConnectedProfileId = connectedProtocolId,
                    connectedTransientProtocolProfile = connectedTransient,
                    onClientSettingsOpened = onClientSettingsOpened
                )
            }
        }
    }

    @Test fun findOneOfTwoSameNameAccountsWithoutConnectingOrMatchingSecrets() {
        val profiles = listOf("a", "b").map { id ->
            RememberedRemoteProfileRoster.Profile(id.repeat(64), "Studio",
                RemoteCredentials("https://private.invalid/RPC2", "principal", "fixture-password"))
        }
        var opens = 0
        render(profiles = profiles, onProfile = { opens++ })
        val field = rule.onNodeWithTag("connections.find")
        field.performTextInput("private.invalid")
        rule.onNodeWithText("No matching connections.").assertExists()
        field.performTextReplacement("rtorrent Studio BBBBB bbbbb")
        rule.onNodeWithText("Showing 1 of 2 connections").assertExists()
        rule.onNodeWithTag("connection-profile-" + profiles.last().id).assertExists()
        rule.onNodeWithTag("connection-profile-" + profiles.first().id).assertDoesNotExist()
        assertEquals(0, opens)
    }

    @Test fun purpleIntroductionIsRemoteOnlyAndLoginFormFollows() {
        render()
        rule.onNodeWithText("Connect to a remote client").assertExists()
        rule.onNodeWithText("Your downloads").assertDoesNotExist()
        rule.onNodeWithText("This device").assertDoesNotExist()
        rule.onNodeWithText("Open local downloads").assertDoesNotExist()
        rule.onNodeWithText("Seedbox hostname, ruTorrent URL or RPC address").assertDoesNotExist()
        rule.onNodeWithTag(ChunksSemantics.CONNECTION_ADD).performClick()
        rule.onNodeWithTag(ChunksSemantics.CONNECTION_NAME).assertExists()
    }

    @Test fun savedProfileOpensThatExactProfileWithoutAConnectAttempt() {
        val profile = RememberedRemoteProfileRoster.Profile(
            id = RememberedRemoteProfileRoster.identityOf("https://example.test/RPC2", "one"),
            label = "Studio",
            credentials = RemoteCredentials("https://example.test/RPC2", "one", "example-only")
        )
        var selectedId: String? = null
        render(profiles = listOf(profile), onProfile = { selectedId = it.id })
        // The button's accessible name carries the exact saved profile (label and address).
        rule.onNodeWithText("Settings").performClick()
        rule.onNodeWithText("View available inventory (read only)").performClick()
        assertEquals(profile.id, selectedId)
    }

    @Test fun verifiedCurrentSessionIsShownWithTransfersAction() {
        var views = 0
        var disconnects = 0
        render(connected = "Studio", onViewCurrent = { views++ },
            onDisconnect = { disconnects++ })
        rule.onNodeWithText("Connected · login not remembered").assertExists()
        rule.onNodeWithText("Transfers").performClick()
        assertEquals(1, views)
        assertEquals(0, disconnects)
    }

    @Test fun connectedClientSettingsReadBandwidthOnlyAfterOpening() {
        withBandwidthFixture { remote, reads ->
            render(connected = "Studio", remote = remote)
            rule.onNodeWithText("Settings").performClick()
            assertEquals(0, reads.get())
            rule.onNodeWithText("Speed, queue and network").performScrollTo().performClick()
            rule.waitUntil(15_000) {
                rule.onAllNodes(androidx.compose.ui.test.hasText("Download limit · 71.0 KiB/s"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithText("Upload limit off").assertExists()
            assertEquals(1, reads.get())
        }
    }

    @Test fun newConnectionRemainsReachableDuringAnActiveSession() {
        var adds = 0
        var disconnects = 0
        render(connected = "Studio", onAdd = { adds++ }, onDisconnect = { disconnects++ })
        rule.onNodeWithTag(ChunksSemantics.CONNECTION_ADD).assertIsEnabled().performClick()
        assertEquals(1, adds)
        assertEquals(0, disconnects)
    }

    @Test fun aNewSavedSeedhostConnectionOffersOptionalFileAccessAlongsideTransfers() {
        val profile = RememberedRemoteProfileRoster.Profile(
            RememberedRemoteProfileRoster.identityOf("https://ds12345.seedhost.eu/alice/RPC1", "alice"),
            "Seedhost fixture", RemoteCredentials("https://ds12345.seedhost.eu/alice/RPC1", "alice", "fixture"))
        val connected = mutableStateOf<RememberedRemoteProfileRoster.Profile?>(null)
        render(profiles = listOf(profile), newlyConnected = { connected.value })
        rule.onNodeWithText("File access").assertDoesNotExist()
        rule.onNodeWithTag(ChunksSemantics.CONNECTION_ADD).performClick()
        rule.runOnIdle { connected.value = profile }
        rule.onNodeWithText("File access").assertIsDisplayed()
        rule.onNodeWithText("Transfers").assertIsEnabled()
    }

    @Test fun blankOptionalNameKeepsTheNextKeyboardActionAndNewProfileEntry() {
        render()
        rule.onNodeWithTag(ChunksSemantics.CONNECTION_ADD).performClick()
        rule.onNodeWithTag(ChunksSemantics.CONNECTION_NAME)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ImeAction, ImeAction.Next))
    }

    @Test fun runningVerificationCannotStartAnotherProfileOrEditItsName() {
        render(name = "Studio", loading = true)
        rule.onNodeWithTag(ChunksSemantics.CONNECTION_ADD).assertIsNotEnabled()
        rule.onNodeWithTag(ChunksSemantics.CONNECTION_NAME).assertDoesNotExist()
    }

    @Test fun newProfileFormIsBroughtIntoViewPastThreeSavedProfiles() {
        val profiles = (1..3).map { index ->
            val endpoint = "https://example.test/rutorrent$index/RPC2"
            RememberedRemoteProfileRoster.Profile(
                id = RememberedRemoteProfileRoster.identityOf(endpoint, "one"),
                label = "Studio", credentials = RemoteCredentials(endpoint, "one", "example-only"))
        }
        render(profiles = profiles)
        rule.onNodeWithTag(ChunksSemantics.CONNECTION_ADD).performClick()
        rule.onNodeWithTag(ChunksSemantics.CONNECTION_NAME).assertIsDisplayed()
    }

    /** A disposable rTorrent RPC fixture that counts client-wide bandwidth reads. */
    private fun withBandwidthFixture(block: (RTorrentRemote, AtomicInteger) -> Unit) {
        val reads = AtomicInteger()
        val fixture = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        fixture.createContext("/RPC2") { exchange ->
            exchange.use {
                val request = exchange.requestBody.bufferedReader().use { it.readText() }
                if (exchange.requestHeaders.getFirst("Authorization").isNullOrEmpty()) {
                    exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"fixture\"")
                    exchange.sendResponseHeaders(401, -1)
                    return@createContext
                }
                val reply = when {
                    "<methodName>system.client_version</methodName>" in request -> "<string>0.9.8</string>"
                    // The separate network report also checks both rate getters before slot edits.
                    // Only the dedicated two-field read is a bandwidth panel request.
                    "<methodName>system.multicall</methodName>" in request &&
                        Regex("<name>methodName</name><value><string>([^<]+)</string></value>")
                            .findAll(request).map { it.groupValues[1] }.toList() ==
                            listOf("throttle.global_down.max_rate", "throttle.global_up.max_rate") -> {
                        reads.incrementAndGet()
                        "<array><data>" + listOf(72_704, 0).joinToString("") { limit ->
                            "<value><array><data><value><i8>$limit</i8></value></data></array></value>"
                        } + "</data></array>"
                    }
                    else -> {
                        exchange.sendResponseHeaders(405, -1)
                        return@createContext
                    }
                }
                val xml = "<methodResponse><params><param><value>$reply</value></param></params></methodResponse>"
                    .toByteArray(Charsets.UTF_8)
                exchange.sendResponseHeaders(200, xml.size.toLong())
                exchange.responseBody.use { it.write(xml) }
            }
        }
        fixture.start()
        try {
            val remote = RTorrentRemote(RemoteCredentials("http://127.0.0.1:${fixture.address.port}/RPC2",
                "fixture", "fixture-only"))
            assertEquals("0.9.8", runBlocking { remote.version() })
            block(remote, reads)
        } finally {
            fixture.stop(0)
        }
    }

    @Test fun settingsAfterSignInRequireTheVerySameVerifiedSessionAndAnExplicitTap() {
        withBandwidthFixture { remote, reads ->
            val id = requireNotNull(io.github.gamesbyian.chunks.model.EnvironmentSnapshots
                .serverIdOfAliasScope(remote.addAccountScope())).value
            assertTrue(currentRTorrentSettingsTarget(remote, id, true, null)?.remote === remote)
            assertEquals(null, currentRTorrentSettingsTarget(remote, id, false, null))
            assertEquals(null, currentRTorrentSettingsTarget(remote, "other", true, null))
            assertEquals(null, currentRTorrentSettingsTarget(remote, id, true, "other"))
            val public = RTorrentRemote(RemoteCredentials("http://127.0.0.1:9090/RPC2", "", ""))
            assertEquals(null, currentRTorrentSettingsTarget(public, null, true, null))
            render(connected = "Studio", remote = remote)
            rule.onNodeWithText("Settings").performClick()
            assertEquals(0, reads.get())
            rule.onNodeWithText("Speed, queue and network").performScrollTo().performClick()
            rule.waitUntil(15_000) {
                rule.onAllNodes(androidx.compose.ui.test.hasText("Download limit · 71.0 KiB/s"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(1, reads.get())
        }
    }

    @Test fun optionsSearchOpensTheConnectedClientsSettingsDirectlyAndOnlyOnce() {
        withBandwidthFixture { remote, reads ->
            var consumed = 0
            render(connected = "Studio", remote = remote, openClientSettings = NativeClientSettingsTarget.RTorrent(remote),
                onClientSettingsOpened = { consumed++ })
            // No Manage or Client settings tap: the exact connected client's settings are already open.
            rule.waitUntil(15_000) {
                rule.onAllNodes(androidx.compose.ui.test.hasText("Download limit · 71.0 KiB/s"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithText("Close speed, queue and network").assertExists()
            assertEquals(1, reads.get())
            assertEquals("the one-shot request is consumed", 1, consumed)
        }
    }

    @Test fun optionsSearchWithoutAConnectedClientShowsTheRosterAndReadsNothing() {
        var consumed = 0
        val profile = RememberedRemoteProfileRoster.Profile(
            id = RememberedRemoteProfileRoster.identityOf("https://example.test/RPC2", "one"),
            label = "Studio",
            credentials = RemoteCredentials("https://example.test/RPC2", "one", "example-only")
        )
        render(profiles = listOf(profile), openClientSettings = NativeClientSettingsTarget.Protocol("disconnected"),
            onClientSettingsOpened = { consumed++ })
        rule.waitForIdle()
        assertEquals(1, consumed)
        rule.onNodeWithText("Settings").assertExists()
        rule.onNodeWithText("Speed, queue and network").assertDoesNotExist()
        rule.onNodeWithText("Close speed, queue and network").assertDoesNotExist()
    }

    @Test fun optionsSearchForASavedDisconnectedProfileOpensOnlyThatProfileAndReadsNothing() {
        val studio = RememberedRemoteProfileRoster.Profile(
            id = RememberedRemoteProfileRoster.identityOf("https://example.test/RPC2", "one"),
            label = "Studio",
            credentials = RemoteCredentials("https://example.test/RPC2", "one", "example-only")
        )
        val other = RememberedRemoteProfileRoster.Profile(
            id = RememberedRemoteProfileRoster.identityOf("https://other.test/RPC2", "two"),
            label = "Archive",
            credentials = RemoteCredentials("https://other.test/RPC2", "two", "example-only")
        )
        var consumed = 0
        var opened = 0
        render(profiles = listOf(studio, other), onProfile = { opened++ },
            openClientSettings = NativeClientSettingsTarget.Saved(other.id),
            onClientSettingsOpened = { consumed++ })
        rule.waitForIdle()
        assertEquals(1, consumed)
        // That exact profile's Manage panel is open without a tap, and nothing connected or read.
        rule.onNodeWithText("View available inventory (read only)").assertExists()
        rule.onNodeWithText("Close speed, queue and network").assertDoesNotExist()
        assertEquals(0, opened)
    }

    @Test fun savedTypedSettingsRequireAnExplicitReconnectInsideSettings() {
        val kind = RemoteBackendKind.QBITTORRENT
        val profiles = listOf("one", "two").map { user ->
            val credentials = RemoteCredentials("https://example.test/tenant/", user, "example-only")
            RememberedRemoteProtocolProfiles.Profile(RemoteBackendIdentity.of(kind, credentials.endpoint, user).value,
                kind, "Studio", credentials, null, 123L)
        }
        val selected = profiles.last()
        render(savedProtocols = profiles, openClientSettings = NativeClientSettingsTarget.Saved(selected.id))
        rule.waitForIdle()
        rule.onNodeWithText("Reconnect for settings").performScrollTo().assertIsEnabled()
        rule.onNodeWithText("Account · ${protocolAccountReference(selected.id)}").assertExists()
        rule.onNodeWithText("Checking saved account…").assertDoesNotExist()
        rule.onNodeWithText("Close speed, queue and network").performScrollTo().performClick()
        rule.onNodeWithText("Reconnect for settings").assertDoesNotExist()
    }

    @Test fun biglySettingsAndOrderRequireExplicitReviewOfTheRequestedAccount() {
        val profiles = listOf("one", "two").map { user ->
            val credentials = RemoteCredentials("https://example.test/transmission/rpc", user, "example-only")
            val account = BiglyAccount(credentials, "Studio")
            RememberedRemoteProtocolProfiles.Profile(account.id, RemoteBackendKind.BIGLYBT, "Studio", credentials, null, 123L)
        }
        val requested = profiles.last()
        val opened = mutableListOf<Pair<String, BiglyAccount.Panel>>()
        render(savedProtocols = profiles, openClientSettings = NativeClientSettingsTarget.Saved(requested.id),
            onView = { profile, panel -> opened += profile.id to panel })
        rule.waitForIdle()
        assertEquals(0, opened.size)
        rule.onNodeWithText("Review BiglyBT settings").performScrollTo().performClick()
        rule.onNodeWithText("Review BiglyBT queue order").performScrollTo().performClick()
        assertEquals(listOf(requested.id to BiglyAccount.Panel.LIMITS, requested.id to BiglyAccount.Panel.ORDER), opened)
    }

    @Test fun anUnknownSavedProfileRequestLeavesTheRosterUnchanged() {
        val studio = RememberedRemoteProfileRoster.Profile(
            id = RememberedRemoteProfileRoster.identityOf("https://example.test/RPC2", "one"),
            label = "Studio",
            credentials = RemoteCredentials("https://example.test/RPC2", "one", "example-only")
        )
        var consumed = 0
        render(profiles = listOf(studio), openClientSettings = NativeClientSettingsTarget.Saved("forgotten"),
            onClientSettingsOpened = { consumed++ })
        rule.waitForIdle()
        assertEquals(1, consumed)
        rule.onNodeWithText("Settings").assertExists()
        rule.onNodeWithText("View available inventory (read only)").assertDoesNotExist()
    }

    @Test fun expandedSettingsSearchOpensNinthExactConnection() {
        val saved = (1..9).map { SavedClientSettingsShortcut("profile-$it", "Box $it", "BiglyBT") }
        val chosen = mutableListOf<String>()
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SavedClientSettingsResults(saved) { chosen.add(it) }
                }
            }
        }
        rule.onNodeWithText("Client settings · Box 9").assertDoesNotExist()
        rule.onNodeWithText("Show all 9 matching connections").performScrollTo().performClick()
        rule.onNodeWithText("Client settings · Box 9").performScrollTo().performClick()
        assertEquals(listOf("profile-9"), chosen)
    }

    @Test fun savedSettingsShortcutsMatchTheGeneralEntryOrTheirOwnName() {
        val saved = SavedClientSettingsShortcut("id-1", "Studio box", "Deluge")
        assertEquals(true, saved.matches("seeding ratio", settingsMatched = true))
        assertEquals(true, saved.matches("studio", settingsMatched = false))
        assertEquals(true, saved.matches("DELUGE", settingsMatched = false))
        assertEquals(false, saved.matches("s", settingsMatched = false))
        assertEquals(false, saved.matches("transmission", settingsMatched = false))
    }

    @Test fun aReplacementConnectionWithTheSameLabelCannotInheritAnOptionsRequest() {
        withBandwidthFixture { first, firstReads ->
            withBandwidthFixture { replacement, replacementReads ->
                var consumed = 0
                render(connected = "Studio", remote = replacement,
                    openClientSettings = NativeClientSettingsTarget.RTorrent(first),
                    onClientSettingsOpened = { consumed++ })
                rule.waitForIdle()
                assertEquals(1, consumed)
                rule.onNodeWithText("Close speed, queue and network").assertDoesNotExist()
                assertEquals(0, firstReads.get())
                assertEquals(0, replacementReads.get())
            }
        }
    }

    @Test fun aTypedTransientClientCanOpenItsSettingsWithoutSavedLoginActions() {
        val credentials = RemoteCredentials("http://127.0.0.1:8/transmission/rpc", "", "")
        val kind = RemoteBackendKind.TRANSMISSION
        val transient = CombinedReadOnlyProtocolProfile(
            id = RemoteBackendIdentity.of(kind, credentials.endpoint, credentials.username).value,
            backend = kind, label = "Studio", verifiedAtMillis = System.currentTimeMillis(),
            operations = { io.github.gamesbyian.chunks.rpc.ClientOperations(
                io.github.gamesbyian.chunks.rpc.TransmissionClient(credentials)) },
            inspect = { error("Navigation must not refresh the transfer inventory") })
        var consumed = 0
        render(connectedProtocolId = transient.id, connectedTransient = transient,
            openClientSettings = NativeClientSettingsTarget.Protocol(transient.id),
            onClientSettingsOpened = { consumed++ })
        rule.waitForIdle()
        assertEquals(1, consumed)
        rule.onNodeWithText("Connected without saving this login.").assertExists()
        rule.onNodeWithText("Close speed, queue and network").assertExists()
        rule.onNodeWithText("Rename").assertDoesNotExist()
        rule.onNodeWithText("Forget").assertDoesNotExist()
    }
}
