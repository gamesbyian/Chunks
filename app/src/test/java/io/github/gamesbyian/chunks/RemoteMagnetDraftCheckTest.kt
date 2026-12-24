package io.github.gamesbyian.chunks

import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import androidx.compose.ui.test.assertIsNotEnabled
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Remote Add shows the magnet check before review, and a base32 magnet is
 * reviewed as its standard hex identity. Review only: nothing is sent; the
 * address is unroutable and any mutation start fails the test.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w320dp-h700dp-mdpi", fontScale = 2.0f)
class RemoteMagnetDraftCheckTest {
    @get:Rule val rule = createComposeRule()

    @Test fun failedExclusionSaveSendsNoAddRequestAndKeepsTheDraftCorrectable() {
        val root = java.nio.file.Files.createTempDirectory("add-media-refusal").toFile()
        java.io.File(root, "automation.json").writeText("unreadable preferences")
        val methods = java.util.concurrent.CopyOnWriteArrayList<String>()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/RPC2") { exchange ->
            val request = exchange.requestBody.bufferedReader().use { it.readText() }
            val method = Regex("<methodName>([^<]+)</methodName>").find(request)!!.groupValues[1]
            methods += method
            val parameters = when (method) {
                "directory.default" -> "<params><param><value><string>/srv</string></value></param></params>"
                "dht.statistics" -> "<params><param><value><i8>0</i8></value></param></params>"
                "d.multicall2" -> "<params><param><value><array><data/></array></value></param></params>"
                "d.name" -> """
                    <fault><value><struct>
                    <member><name>faultCode</name><value><int>-501</int></value></member>
                    <member><name>faultString</name><value><string>Could not find info-hash.</string></value></member>
                    </struct></value></fault>
                """.trimIndent()
                else -> "<params/>"
            }
            val response = "<methodResponse>$parameters</methodResponse>".toByteArray()
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        val mediaHttp = io.github.gamesbyian.chunks.media.FakeMediaHttp()
        val controller = io.github.gamesbyian.chunks.media.TransferMediaController(
            io.github.gamesbyian.chunks.media.MediaEnrichmentService(emptyList(), mediaHttp,
                io.github.gamesbyian.chunks.media.InMemoryMediaQueryCache()),
            io.github.gamesbyian.chunks.media.artwork.ArtworkRepository(mediaHttp,
                io.github.gamesbyian.chunks.media.artwork.ArtworkDiskCache(java.io.File(root, "art")), hostPolicyFor = { null }),
            { io.github.gamesbyian.chunks.media.InMemoryTransferMediaAssignmentStore() },
            { io.github.gamesbyian.chunks.media.MediaPrivacySettings() },
            { io.github.gamesbyian.chunks.media.MediaNetworkState(false, false) },
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
            kotlinx.coroutines.Dispatchers.Unconfined, kotlinx.coroutines.Dispatchers.Unconfined,
            automationStoreFactory = {
                io.github.gamesbyian.chunks.media.FileMediaAutomationPreferences(java.io.File(root, "automation.json"))
            })
        val endpoint = "http://127.0.0.1:${server.address.port}/RPC2"
        val source = mutableStateOf("magnet:?xt=urn:btih:" + "c".repeat(40))
        val automatic = mutableStateOf(false)
        var settled = 0
        try {
            rule.setContent {
                androidx.compose.runtime.CompositionLocalProvider(
                    io.github.gamesbyian.chunks.media.LocalTransferMediaController provides controller) {
                    ChunksTheme { Surface {
                        VerifiedAddScreen(RTorrentRemote(RemoteCredentials(endpoint, "", "")), source.value, "/srv",
                            onMagnet = { source.value = it }, onDestination = {}, onBack = {}, onComplete = {},
                            onMutationStarted = { true }, onMutationSettled = { settled++ },
                            finishInOrderScope = endpoint + "\u0000", addArtworkState = automatic)
                    } }
                }
            }
            reveal("Add transfer")
            // The remote default Place is read asynchronously. The first
            // composition can display Add before the reviewed plan becomes
            // eligible to submit. Wait for that *read-only* precondition,
            // then make exactly one authorized click; never retry a mutation.
            rule.waitUntil(15_000) {
                runCatching {
                    rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).assertIsEnabled()
                    true
                }.getOrDefault(false)
            }
            rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).assertIsEnabled()
            // One explicit Add transfer click is the sole submission action.
            rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).performClick()
            rule.waitUntil(15_000) { settled == 1 }
            reveal("The artwork exclusion could not be saved. Nothing was added. Try again or change Artwork & metadata.")
            reveal("Magnet or torrent link")
            rule.onNodeWithTag(ChunksSemantics.ADD_SOURCE_FIELD).assertIsEnabled()
            reveal("Add transfer")
            rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).assertIsEnabled()
            org.junit.Assert.assertFalse("Refusal retains the opt-out", automatic.value)
            org.junit.Assert.assertTrue("Preflight looked for the exact existing hash", "d.name" in methods)
            org.junit.Assert.assertTrue("A failed preference may only have read the Place, exact absence and whether DHT is on",
                methods.all { it in setOf("directory.default", "d.multicall2", "d.name", "dht.statistics") })
            org.junit.Assert.assertTrue(mediaHttp.requests.isEmpty())
        } finally {
            server.stop(0)
            root.deleteRecursively()
        }
    }

    private fun show(initial: String, foreground: Boolean = false): androidx.compose.runtime.MutableState<String> {
        val magnet = mutableStateOf(initial)
        val remote = RTorrentRemote(RemoteCredentials("http://127.0.0.1:9/RPC2", "", ""))
        rule.setContent {
            val screen: @androidx.compose.runtime.Composable () -> Unit = {
                ChunksTheme { Surface {
                    VerifiedAddScreen(remote, magnet = magnet.value, destination = "/srv/one-off",
                        onMagnet = { magnet.value = it }, onDestination = {},
                        onBack = {}, onComplete = {},
                        onMutationStarted = { error("Review must never mutate a server") },
                        onMutationSettled = {})
                } }
            }
            if (foreground) {
                // The clipboard prefill path explicitly requires a focused
                // window. This source test supplies that known precondition;
                // clipboardIsReadOnlyOnceTheWindowHasFocus tests denial.
                val info = object : androidx.compose.ui.platform.WindowInfo {
                    override val isWindowFocused: Boolean get() = true
                }
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.ui.platform.LocalWindowInfo provides info) {
                    screen()
                }
            } else screen()
        }
        return magnet
    }

    private fun reveal(text: String) =
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text))

    @Test fun processOwnedSourceSurvivesSwitchingBetweenAddPresentationRoutes() {
        // The local and server forms receive the *same* owner-provided state.
        // This test uses a deliberately disconnected server: source continuity
        // alone must never attempt an RPC or authorize a torrent Add.
        val source = mutableStateOf("magnet:?xt=urn:btih:" + "a".repeat(40) + "&dn=LocalDraft")
        val onRemoteClient = mutableStateOf(false)
        val startChoice = mutableStateOf(true)
        val artworkChoice = mutableStateOf(true)
        val remote = RTorrentRemote(RemoteCredentials("http://127.0.0.1:9/RPC2", "", ""))
        rule.setContent {
            ChunksTheme { Surface {
                if (onRemoteClient.value) {
                    VerifiedAddScreen(remote, magnet = source.value, destination = "/srv/one-off",
                        onMagnet = { source.value = it }, onDestination = {},
                        onBack = {}, onComplete = {},
                        onMutationStarted = { error("Viewing a shared source cannot mutate a server") },
                        onMutationSettled = {}, addStartState = startChoice, addArtworkState = artworkChoice)
                } else {
                    androidx.compose.material3.Text("Local Add source is held by the app")
                }
            } }
        }
        rule.runOnIdle { onRemoteClient.value = true }
        reveal("Magnet for: LocalDraft")
        rule.onNodeWithText("Magnet for: LocalDraft").assertExists()
        reveal("Start when added")
        rule.onNodeWithText("Start when added").performClick()
        reveal("Artwork & metadata")
        rule.onNodeWithText("Artwork & metadata").performClick()
        reveal("Automatically identify and fetch artwork & metadata")
        rule.onNodeWithText("Automatically identify and fetch artwork & metadata").performClick()
        rule.runOnIdle { org.junit.Assert.assertFalse(artworkChoice.value) }
        rule.runOnIdle { org.junit.Assert.assertFalse("Start selection is shared with local", startChoice.value) }
        rule.runOnIdle {
            onRemoteClient.value = false
            source.value = "magnet:?xt=urn:btih:" + "b".repeat(40) + "&dn=EditedOnLocal"
        }
        rule.runOnIdle { onRemoteClient.value = true }
        reveal("Magnet for: EditedOnLocal")
        rule.onNodeWithText("Magnet for: EditedOnLocal").assertExists()
        rule.runOnIdle { org.junit.Assert.assertFalse("Unmount must not reset Start intent", startChoice.value) }
        rule.runOnIdle { org.junit.Assert.assertFalse("Unmount must not reset the artwork opt-out", artworkChoice.value) }
    }

    @Test fun base32MagnetIsReviewedAsItsStandardHashAtLargeText() {
        show("magnet:?xt=urn:btih:3WBFL3G4PSSV7MF37AJSHWDQMLNR63I4&dn=Sintel")
        reveal("Magnet for: Sintel")
        rule.onNodeWithText("Magnet for: Sintel").assertExists()
        reveal("Infohash: dd8255ecdc7ca55fb0bbf81323d87062db1f6d1c")
        rule.onNodeWithText("Infohash: dd8255ecdc7ca55fb0bbf81323d87062db1f6d1c").assertExists()
    }

    @Test fun mistypedMagnetIsExplainedBeforeReview() {
        show("magnet:?xt=urn:btih:" + "ab".repeat(19))
        reveal(MagnetDraftCheck.BAD_HASH)
        rule.onNodeWithText(MagnetDraftCheck.BAD_HASH).assertExists()
        // Requirement: no submission from an invalid source. The one Add action stays
        // visible but disabled (UX: never silently omitted).
        rule.onNode(androidx.compose.ui.test.hasScrollToIndexAction())
            .performScrollToNode(androidx.compose.ui.test.hasTestTag(ChunksSemantics.ADD_SUBMIT))
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).assertIsNotEnabled()
    }

    @Test fun copiedMagnetFillsAnEmptyServerAddWithItsNote() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val manager = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val originalClip = manager.primaryClip
        val originalPrefill = ClipboardMagnetPrefill.enabled(context)
        try {
            org.junit.Assert.assertTrue(ClipboardMagnetPrefill.setEnabled(context, true))
            manager.setPrimaryClip(android.content.ClipData.newPlainText("copied",
                "magnet:?xt=urn:btih:" + "e".repeat(40) + "&dn=Copied"))
            val magnet = show("", foreground = true)
            // Wait for the foreground-only clipboard state machine to
            // actually admit the draft before scrolling the lazy list.
            rule.waitUntil(10_000) { magnet.value.contains("e".repeat(40)) }
            reveal("Magnet for: Copied")
            rule.onNodeWithText("Filled from your clipboard. Nothing is added until you confirm.").assertExists()
        } finally {
            org.junit.Assert.assertTrue(ClipboardMagnetPrefill.setEnabled(context, originalPrefill))
            if (originalClip == null) manager.clearPrimaryClip()
            else manager.setPrimaryClip(originalClip)
        }
    }

    @Test fun aTorrentLinkReplacesTheMagnetCheckWithAnExplicitFetch() {
        show("https://archive.org/download/x/x_archive.torrent")
        reveal("Torrent link: archive.org · x_archive.torrent")
        rule.onNodeWithText("Get torrent from link").assertExists()
        rule.onNodeWithText(MagnetDraftCheck.NOT_A_MAGNET).assertDoesNotExist()
        // A link must be fetched and validated on this device before it can be added.
        rule.onNode(androidx.compose.ui.test.hasScrollToIndexAction())
            .performScrollToNode(androidx.compose.ui.test.hasTestTag(ChunksSemantics.ADD_SUBMIT))
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).assertIsNotEnabled()
        rule.onNodeWithText("Get the .torrent from this link first", substring = true).assertExists()
    }

    /** Opt-in real public HTTPS fetch with a redirect: the fetched .torrent is reviewed by its verified hash. */
    @Test fun realRedirectedLinkIsReviewedByItsVerifiedHash() {
        org.junit.Assume.assumeTrue(System.getenv("CHUNKS_REAL_LINK_FETCH") == "1")
        val source = mutableStateOf("https://archive.org/download/FREE_background_music_dhalius/FREE_background_music_dhalius_archive.torrent")
        val endpoint = "http://127.0.0.1:9/RPC2"
        val account = endpoint + "\u0000"
        val session = RemoteAddSession(account, "/srv/one-off")
        val showing = mutableStateOf(true)
        val remote = RTorrentRemote(RemoteCredentials(endpoint, "", ""))
        rule.setContent { ChunksTheme { Surface {
            if (showing.value) VerifiedAddScreen(remote, source.value, session.destination,
                onMagnet = { source.value = it }, onDestination = { session.destination = it },
                onBack = { showing.value = false }, onComplete = {},
                onMutationStarted = { error("Fetch/review/navigation must never authorize Add") },
                onMutationSettled = {}, finishInOrderScope = account, session = session)
        } } }
        reveal("Get torrent from link")
        rule.onNodeWithText("Get torrent from link").performClick()
        rule.waitUntil(30_000) { session.selectedBytes != null }
        rule.waitForIdle()
        org.junit.Assert.assertEquals("The fetched URL is no longer the editable text source", "", source.value)
        org.junit.Assert.assertTrue("Fetched metainfo must remain the selected source", session.useFile)
        reveal("Add transfer")
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).performClick()
        reveal("Infohash: e531c7ca2cca262ea75a3496a7bdbb53de90abed")
        rule.onNodeWithText("Infohash: e531c7ca2cca262ea75a3496a7bdbb53de90abed").assertExists()
        reveal("Source: Selected .torrent file")
        reveal("Back to transfers")
        rule.onNodeWithText("Back to transfers").performClick()
        rule.runOnIdle { showing.value = true }
        reveal("Add transfer")
        rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).performClick()
        reveal("Source: Selected .torrent file")

    }

    /** Android 10+ denies clipboard reads without window focus (ON_RESUME precedes focus): wait for it. */
    @Test fun clipboardIsReadOnlyOnceTheWindowHasFocus() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        (context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
            .setPrimaryClip(android.content.ClipData.newPlainText("copied",
                "magnet:?xt=urn:btih:" + "c".repeat(40) + "&dn=Focused"))
        val focused = mutableStateOf(false)
        val window = object : androidx.compose.ui.platform.WindowInfo {
            override val isWindowFocused: Boolean get() = focused.value
        }
        val magnet = mutableStateOf("")
        val remote = RTorrentRemote(RemoteCredentials("http://127.0.0.1:9/RPC2", "", ""))
        rule.setContent {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalWindowInfo provides window) {
                ChunksTheme { Surface {
                    androidx.compose.foundation.layout.Column {
                        VerifiedAddScreen(remote, magnet = magnet.value, destination = "/srv/one-off",
                            onMagnet = { magnet.value = it }, onDestination = {},
                            onBack = {}, onComplete = {},
                            onMutationStarted = { error("Review must never mutate a server") },
                            onMutationSettled = {})
                    }
                } }
            }
        }
        rule.waitForIdle()
        org.junit.Assert.assertEquals("No read while unfocused", "", magnet.value)
        focused.value = true
        rule.waitForIdle()
        rule.waitUntil(5_000) { magnet.value.contains("c".repeat(40)) }
        reveal("Magnet for: Focused")
    }
}
