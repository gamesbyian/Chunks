package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.MetainfoReview
import io.github.gamesbyian.chunks.model.metainfoReviewLines
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalDeleteDataDispatch
import io.github.gamesbyian.chunks.engine.LocalDeleteDataReceipt
import io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.LocalReachability
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** F08.07 in Local Details: read only when asked, off the main thread, and worded by locality. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h1600dp-xxhdpi")
class LocalDetailsReachabilityTest {
    @get:Rule val rule = createComposeRule()
    private val hash = "ab".repeat(20)

    private class Port(val reading: LocalReachability?, val definition: ByteArray? = null) : LocalDetailsPort {
        val reads = AtomicInteger()
        val metainfoReads = AtomicInteger()
        @Volatile var metainfoThread: Thread? = null
        override fun metainfo(infoHash: String): ByteArray? {
            metainfoReads.incrementAndGet(); metainfoThread = Thread.currentThread(); return definition
        }
        @Volatile var readThread: Thread? = null
        override fun reachability(infoHash: String): LocalReachability? {
            reads.incrementAndGet(); readThread = Thread.currentThread(); return reading
        }
        override fun status(infoHash: String) = LocalTransferStatus(infoHash, "Film", LocalTransferState.SEEDING, true,
            1_000_000, 10, 10, 0, 0, 0, "/storage/Download/Chunks Downloads", null, nativeReviewToken = "t")
        override fun files(infoHash: String) = emptyList<LocalTransferFile>()
        override fun setFileWanted(infoHash: String, reviewed: LocalTransferFile, wanted: Boolean) = LocalCommandOutcome.VERIFIED
        override fun setFilePriority(infoHash: String, reviewed: LocalTransferFile, priority: Int) = LocalFileBatchOutcome.VERIFIED
        override fun setFilesWantedBatch(infoHash: String, reviewed: List<LocalTransferFile>, wanted: Boolean) = LocalFileBatchOutcome.VERIFIED
        override fun focusEpisodesOnce(infoHash: String, plan: io.github.gamesbyian.chunks.engine.LocalEpisodeFocusPlanner.Plan) = LocalFileBatchOutcome.VERIFIED
        override fun removeKeepingDataIfMatching(infoHash: String, name: String, savePath: String, token: String) = false
        override fun removeWithDataIfMatching(infoHash: String, name: String, savePath: String, token: String) =
            LocalDeleteDataReceipt(LocalDeleteDataDispatch.REFUSED)
    }

    @Test fun readsOnlyWhenAskedOffTheMainThreadAndSaysLocalIsNotTheInternet() {
        val port = Port(LocalReachability(51413, false, 2, 0, 1, 0, true))
        var main: Thread? = null
        rule.setContent { main = Thread.currentThread(); ChunksTheme { LocalDetailsOperations(hash, current = true, stale = false, engine = { port }) } }
        rule.waitForIdle()
        assertEquals("nothing is read until the person asks", 0, port.reads.get())
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REACHABILITY).assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("This device is listening for peers on port 51413.").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, port.reads.get())
        assertNotEquals("the read runs off the main thread", main, port.readThread)
        rule.onNodeWithText("Tested: 1 of them connected from a private or local address", substring = true).assertExists()
        rule.onNodeWithText("Chunks runs no external port test.", substring = true).assertExists()
        rule.onNodeWithText("Check incoming connections again").assertExists()
    }

    @Test fun theActiveNetworkIsReadOnlyWhenAskedOffTheMainThreadAndAVpnIsNamed() {
        val port = Port(LocalReachability(51413, false, 2, 0, 0, 0, true))
        val networkReads = AtomicInteger()
        var networkThread: Thread? = null
        var main: Thread? = null
        val vpn = io.github.gamesbyian.chunks.model.LocalNetworkIdentity(setOf(
            io.github.gamesbyian.chunks.model.LocalNetworkIdentity.Transport.WIFI,
            io.github.gamesbyian.chunks.model.LocalNetworkIdentity.Transport.VPN), false)
        rule.setContent { main = Thread.currentThread(); ChunksTheme {
            LocalDetailsReachability(hash, engine = { port }, readNetwork = {
                networkReads.incrementAndGet(); networkThread = Thread.currentThread(); vpn })
        } }
        rule.waitForIdle()
        assertEquals("the network is not read until the person asks", 0, networkReads.get())
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REACHABILITY).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Android reports a VPN as this device's active network (over Wi-Fi).").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, networkReads.get())
        assertNotEquals("the network read runs off the main thread", main, networkThread)
        rule.onNodeWithText("If the VPN requires port forwarding", substring = true).assertExists()
        rule.onNodeWithText("cannot verify their route or Android's traffic blocking for Chunks",
            substring = true).assertExists()
        rule.onNodeWithText("Chunks runs no external port test.", substring = true).assertExists()
    }

    @Test fun anUnreadableEngineNeverReadsTheNetwork() {
        val networkReads = AtomicInteger()
        rule.setContent { ChunksTheme {
            LocalDetailsReachability(hash, engine = { Port(null) }, readNetwork = { networkReads.incrementAndGet(); null })
        } }
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REACHABILITY).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Incoming connections could not be read", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, networkReads.get())
    }

    @Test fun anUnreadableEngineSaysSoAndClaimsNothing() {
        rule.setContent { ChunksTheme { LocalDetailsOperations(hash, current = true, stale = false, engine = { Port(null) }) } }
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REACHABILITY).performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("Incoming connections could not be read. The local engine may not be running.")
                .fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(0, rule.onAllNodesWithText("Tested", substring = true).fetchSemanticsNodes().size)
    }

    /** F08.13: the definition review is read only when asked, off the main thread, and shows host names only. */
    @Test fun theDefinitionReviewReadsOnlyWhenAskedAndShowsNoTrackerPath() {
        val torrent = "d8:announce45:https://tracker.example.org/SECRET99/announce4:infod6:lengthi10e4:name4:Film12:piece lengthi16384e6:pieces20:aaaaaaaaaaaaaaaaaaaa7:privatei1eee"
            .toByteArray(Charsets.ISO_8859_1)
        val exact = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(torrent).infoHashV1
        val port = Port(null, torrent)
        var main: Thread? = null
        rule.setContent { main = Thread.currentThread(); ChunksTheme { LocalDetailsOperations(exact, current = true, stale = false, engine = { port }) } }
        rule.waitForIdle()
        assertEquals("nothing is read until the person asks", 0, port.metainfoReads.get())
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_METAINFO_REVIEW).assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Info hash (v1): $exact").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, port.metainfoReads.get())
        assertNotEquals("the read runs off the main thread", main, port.metainfoThread)
        rule.onNodeWithText("Trackers: 1 address on 1 host: tracker.example.org.").assertExists()
        rule.onNodeWithText("Private: yes.", substring = true).assertExists()
        assertEquals(0, rule.onAllNodesWithText("SECRET99", substring = true).fetchSemanticsNodes().size)
        rule.onNodeWithText("Review .torrent definition again").assertExists()
    }

    @Test fun definitionClipboardContainsOnlyTheDisplayedReviewAndRefusesAnExpiredOwner() {
        val torrent = "d8:announce45:https://tracker.example.org/SECRET99/announce4:infod6:lengthi10e4:name4:Film12:piece lengthi16384e6:pieces20:aaaaaaaaaaaaaaaaaaaa7:privatei1eee"
            .toByteArray(Charsets.ISO_8859_1)
        val exact = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(torrent).infoHashV1
        val port = Port(null, torrent)
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        var authorized = true
        rule.setContent { ChunksTheme {
            LocalDetailsMetainfoReview(exact, engine = { port }, copyOwner = DetailCopyOwner(exact) { authorized })
        } }
        rule.onNodeWithText("Copy definition summary").assertDoesNotExist()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_METAINFO_REVIEW).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Copy definition summary").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Copy definition summary").performClick()
        rule.runOnIdle {
            val copied = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
            assertEquals(metainfoReviewLines(MetainfoReview.of(torrent, exact)).joinToString("\n"), copied)
            assertTrue(copied?.contains("SECRET99") == false)
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            assertEquals(1, port.metainfoReads.get())
            authorized = false
            clipboard.setPrimaryClip(ClipData.newPlainText("fixture", "previous clipboard value"))
        }
        rule.onNodeWithText("Copy definition summary").performClick()
        rule.runOnIdle {
            assertEquals("previous clipboard value", clipboard.primaryClip?.getItemAt(0)?.text)
            assertEquals(1, port.metainfoReads.get())
        }
    }

    /** F08.13: a share copy is offered only after review, read fresh off the main thread, and holds no tracker. */
    @Test fun theShareCopyIsOfferedOnlyAfterReviewAndHoldsNoTrackerAddress() {
        val torrent = "d8:announce45:https://tracker.example.org/SECRET99/announce4:infod6:lengthi10e4:name4:Film12:piece lengthi16384e6:pieces20:aaaaaaaaaaaaaaaaaaaa7:privatei1eee"
            .toByteArray(Charsets.ISO_8859_1)
        val exact = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(torrent).infoHashV1
        val port = Port(null, torrent)
        var shared: Pair<String, ByteArray>? = null
        var main: Thread? = null
        rule.setContent { main = Thread.currentThread(); ChunksTheme {
            LocalDetailsMetainfoReview(exact, engine = { port }, shareCopy = { _, name, bytes -> shared = name to bytes })
        } }
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_METAINFO_SHARE).assertDoesNotExist()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_METAINFO_REVIEW).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag(ChunksSemantics.DETAILS_LOCAL_METAINFO_SHARE).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, port.metainfoReads.get())
        assertEquals("nothing is shared until the person asks", null, shared)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_METAINFO_SHARE).assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Nothing was added, started or changed.").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("the copy is built from a fresh read", 2, port.metainfoReads.get())
        assertNotEquals("the fresh read runs off the main thread", main, port.metainfoThread)
        val (name, bytes) = requireNotNull(shared)
        assertEquals("chunks-$exact-no-trackers.torrent", name)
        assertEquals("d4:info" + "d6:lengthi10e4:name4:Film12:piece lengthi16384e6:pieces20:aaaaaaaaaaaaaaaaaaaa7:privatei1ee" + "e",
            String(bytes, Charsets.ISO_8859_1))
        rule.onNodeWithText("Left out: every tracker address, so no passkey (removed: announce).").assertExists()
        rule.onNodeWithText("This is a private transfer.", substring = true).assertExists()
        assertEquals(0, rule.onAllNodesWithText("SECRET99", substring = true).fetchSemanticsNodes().size)
    }

    @Test fun aDefinitionThatChangedIdentityIsNeverShared() {
        val torrent = "d4:infod6:lengthi10e4:name4:Film12:piece lengthi16384e6:pieces20:aaaaaaaaaaaaaaaaaaaaee"
            .toByteArray(Charsets.ISO_8859_1)
        val exact = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(torrent).infoHashV1
        val other = "d4:infod6:lengthi11e4:name4:Film12:piece lengthi16384e6:pieces20:bbbbbbbbbbbbbbbbbbbbee"
            .toByteArray(Charsets.ISO_8859_1)
        var reads = 0
        val port = object : LocalDetailsPort by Port(null) {
            override fun metainfo(infoHash: String): ByteArray = if (++reads == 1) torrent else other
        }
        var shared = 0
        rule.setContent { ChunksTheme { LocalDetailsMetainfoReview(exact, engine = { port }, shareCopy = { _, _, _ -> shared++ }) } }
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_METAINFO_REVIEW).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag(ChunksSemantics.DETAILS_LOCAL_METAINFO_SHARE).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_METAINFO_SHARE).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("did not match this transfer's info hash", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, shared)
    }

    /** TRANSFER-SHARING phase 1: Share/Copy magnet only after review, from the exact identity, with no tracker. */
    @Test fun theMagnetIsOfferedOnlyAfterReviewAndCarriesNoTracker() {
        val torrent = "d8:announce45:https://tracker.example.org/SECRET99/announce4:infod6:lengthi10e4:name9:Film & Co12:piece lengthi16384e6:pieces20:aaaaaaaaaaaaaaaaaaaa7:privatei1eee"
            .toByteArray(Charsets.ISO_8859_1)
        val exact = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(torrent).infoHashV1
        val port = Port(null, torrent)
        val handed = mutableListOf<Pair<String, Boolean>>()
        rule.setContent { ChunksTheme {
            LocalDetailsMetainfoReview(exact, engine = { port }, shareCopy = { _, _, _ -> }, magnetAction = { _, m, copy -> handed.add(m to copy) })
        } }
        val share = ChunksSemantics.DETAILS_LOCAL_METAINFO_SHARE + ".magnet"
        val copy = ChunksSemantics.DETAILS_LOCAL_METAINFO_SHARE + ".copy_magnet"
        rule.onNodeWithTag(share).assertDoesNotExist()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_METAINFO_REVIEW).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag(share).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("without its tracker, a magnet link usually finds no peers", substring = true).assertExists()
        rule.onNodeWithTag(share).assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithTag(copy).assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithText("Copied a magnet link without trackers. Nothing was added, started or changed.").assertExists()
        val expected = "magnet:?xt=urn:btih:$exact&dn=Film%20%26%20Co"
        assertEquals(listOf(expected to false, expected to true), handed)
        assertEquals("the magnet needs no further engine read", 1, port.metainfoReads.get())
    }

    @Test fun copyMagnetPutsTheExactTrackerlessLinkOnTheClipboard() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        offerIdentityMagnet(context, "magnet:?xt=urn:btih:" + "a".repeat(40), copy = true)
        val clip = (context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).primaryClip
        assertEquals("magnet:?xt=urn:btih:" + "a".repeat(40), clip?.getItemAt(0)?.text?.toString())
    }

    /** The full definition, trackers included, is shared only after a separate passkey warning, byte for byte. */
    @Test fun theFullTorrentNeedsItsOwnConfirmationAndIsSharedUnchanged() {
        val torrent = "d8:announce45:https://tracker.example.org/SECRET99/announce4:infod6:lengthi10e4:name4:Film12:piece lengthi16384e6:pieces20:aaaaaaaaaaaaaaaaaaaa7:privatei1eee"
            .toByteArray(Charsets.ISO_8859_1)
        val exact = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(torrent).infoHashV1
        val port = Port(null, torrent)
        val shared = mutableListOf<Pair<String, ByteArray>>()
        rule.setContent { ChunksTheme {
            LocalDetailsMetainfoReview(exact, engine = { port }, copyOwner = DetailCopyOwner(exact) { true }, shareCopy = { _, n, b -> shared += n to b }, magnetAction = { _, _, _ -> true })
        } }
        val full = ChunksSemantics.DETAILS_LOCAL_METAINFO_SHARE + ".full"
        val confirm = ChunksSemantics.DETAILS_LOCAL_METAINFO_SHARE + ".full_confirm"
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_METAINFO_REVIEW).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag(full).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag(confirm).assertDoesNotExist()
        rule.onNodeWithTag(full).assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithText("usually contain your personal passkey", substring = true).assertExists()
        rule.onNodeWithText("1 tracker address on tracker.example.org", substring = true).assertExists()
        assertEquals(0, rule.onAllNodesWithText("SECRET99", substring = true).fetchSemanticsNodes().size)
        rule.onNodeWithText("Cancel").performClick()
        rule.onNodeWithTag(confirm).assertDoesNotExist()
        assertTrue("cancel shares nothing", shared.isEmpty())
        rule.onNodeWithTag(full).performClick()
        rule.onNodeWithTag(confirm).assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { shared.isNotEmpty() }
        assertEquals("chunks-$exact.torrent", shared.single().first)
        assertArrayEquals("the exact definition, unchanged", torrent, shared.single().second)
        assertEquals("shared from a fresh read", 2, port.metainfoReads.get())
    }

    @Test fun sensitiveMagnetUsesExactAddressesAndRefusesRotatedPasskeyEvenWithSameHash() {
        val tracker = "https://tracker.example.org/SECRET99/announce"
        val seed = "https://seed.example.org/path?a=1&b=2"
        val bytes = ("d8:announce${tracker.length}:$tracker" +
            "4:infod6:lengthi10e4:name4:Film12:piece lengthi16384e6:pieces20:aaaaaaaaaaaaaaaaaaaae" +
            "8:url-listl${seed.length}:${seed}ee").toByteArray()
        val exact = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(bytes).infoHashV1
        var definition = bytes
        val handed = mutableListOf<String>()
        val tag = "fixture"
        rule.setContent { ChunksTheme {
            MetainfoReviewSection(exact, { definition }, true, "review", tag, null,
                magnetAction = { _, link, _ -> handed.add(link) }, copyOwner = DetailCopyOwner(exact) { true })
        } }
        rule.onNodeWithTag("review").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("$tag.full").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("$tag.full").performClick()
        rule.onNodeWithText("web seed address on seed.example.org", substring = true).assertExists()
        assertEquals(0, rule.onAllNodesWithText("SECRET99", substring = true).fetchSemanticsNodes().size)
        rule.onNodeWithTag("$tag.address_magnet").performClick()
        rule.waitUntil(5_000) { handed.isNotEmpty() }
        val fields = handed.single().substringAfter('?').split('&').associate {
            it.substringBefore('=') to java.net.URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
        assertEquals(mapOf("xt" to "urn:btih:$exact", "dn" to "Film", "tr" to tracker, "ws" to seed), fields)
        rule.onNodeWithTag("$tag.full").performClick()
        definition = bytes.decodeToString().replace("SECRET99", "SECRET00").toByteArray()
        rule.onNodeWithTag("$tag.address_magnet").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("The definition or access changed", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, handed.size)
    }

    @Test fun aTrackerlessDefinitionOffersNoFullShare() {
        val torrent = "d4:infod6:lengthi10e4:name4:Film12:piece lengthi16384e6:pieces20:aaaaaaaaaaaaaaaaaaaaee".toByteArray(Charsets.ISO_8859_1)
        val exact = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(torrent).infoHashV1
        rule.setContent { ChunksTheme { LocalDetailsMetainfoReview(exact, engine = { Port(null, torrent) }, shareCopy = { _, _, _ -> }) } }
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_METAINFO_REVIEW).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag(ChunksSemantics.DETAILS_LOCAL_METAINFO_SHARE).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_METAINFO_SHARE + ".full").assertDoesNotExist()
    }

    @Test fun magnetCopyIsSensitiveAndRefusedOnceAuthorityIsGone() {
        val exact = "a".repeat(40)
        var current = true
        rule.setContent { ChunksTheme {
            TransferMagnetShareSection(exact, "Film", isPrivate = false, enabled = true, tag = "m",
                authorized = { current })
        } }
        val clipboard = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
            .getSystemService(android.content.ClipboardManager::class.java)
        rule.onNodeWithTag("m.copy_magnet").performClick()
        val clip = requireNotNull(clipboard.primaryClip)
        assertEquals("magnet:?xt=urn:btih:$exact&dn=Film", clip.getItemAt(0).text.toString())
        assertTrue(clip.description.extras.getBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE))
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("other", "kept"))
        current = false
        rule.onNodeWithTag("m.copy_magnet").performClick()
        rule.onNodeWithText("This transfer is no longer current. Nothing was shared.").assertExists()
        assertEquals("kept", clipboard.primaryClip?.getItemAt(0)?.text.toString())
    }
}
