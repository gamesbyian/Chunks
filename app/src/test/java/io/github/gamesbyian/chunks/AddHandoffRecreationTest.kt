package io.github.gamesbyian.chunks

import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import io.github.gamesbyian.chunks.snapshots.SnapshotManifestV1
import io.github.gamesbyian.chunks.snapshots.addSource
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A2611-02 step 2: the server-job handoff through the real composition and
 * through Activity recreation. Loopback-free; the owner is the only authority.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class AddHandoffRecreationTest {
    @get:Rule val rule = createComposeRule()
    private val magnet = "magnet:?xt=urn:btih:" + "c".repeat(40) + "&dn=handoff"
    private val other = "magnet:?xt=urn:btih:" + "d".repeat(40) + "&dn=typed"

    private fun show(restoration: StateRestorationTester, owner: LocalAddAttemptOwner) {
        restoration.setContent { ChunksTheme { ChunksApp(owner, RemoteSessionOwner()) } }
    }

    @Test fun snapshotKeepsTheWholeIdentityWithoutAcquiringTheArchiveGrantOrOverwritingIntake() {
        for (format in listOf("v2", "hybrid")) {
            val bytes = requireNotNull(javaClass.getResourceAsStream("/bep52/$format.torrent")).use { it.readBytes() }
            val original = TorrentMetainfoReader.reviewLocalFile(bytes)
            val row = SnapshotManifestV1.Bep52Inventory(original.identity, original.name, hasDefinition = true)
            val hash = requireNotNull(original.v2InfoHash)
            val manifest = SnapshotManifestV1.Manifest("chunks-android", "2026-10-27T18:00:00Z",
                SnapshotManifestV1.Source.LOCAL, emptyList(), listOf(row))
            val archive = SnapshotManifestV1.decode(SnapshotManifestV1.encode(manifest, mapOf(hash to bytes)))
            assertThrows(IllegalArgumentException::class.java) { archive.addSource(hash.take(40), row) }
            assertThrows(IllegalArgumentException::class.java) { archive.addSource(hash, row.copy(originalName = "wrong")) }
            val (review, copy) = archive.addSource(hash, row)
            val draft = PendingLocalAdd(review, copy)
            val owner = LocalAddAttemptOwner()
            owner.pendingSharedMagnet.value = other
            assertFalse(owner.stageSnapshotSource(draft))
            owner.pendingSharedMagnet.value = null
            owner.sourceDraft.value = magnet
            assertFalse(owner.stageSnapshotSource(draft))
            owner.sourceDraft.value = ""
            assertTrue(owner.stageSnapshotSource(draft))
            assertFalse(owner.stageSnapshotSource(draft))
            assertEquals(UniversalAddRouteTarget.Local, owner.addDestination.value)
            assertEquals(original.routingKey(), owner.routingPersonChoiceFor.value)
            assertEquals(original.identity, review.identity)
            assertNull(draft.originalDocument)
            assertTrue(draft.stillMatchesReviewedSource(bytes))
            assertSame(draft, owner.reviewedTorrent.value)
            assertNull(owner.session.attemptedTicket)
        }
    }

    @Test fun anEmptyDraftReceivesTheHandoffOnceAndRecreationNeverReplaysIt() {
        val owner = LocalAddAttemptOwner()
        val restoration = StateRestorationTester(rule)
        owner.handoff.stage(magnet)
        show(restoration, owner)
        rule.waitUntil(15_000) { owner.sourceDraft.value == magnet }
        rule.waitUntil(15_000) { owner.handoff.staged == null }

        // The person clears the source; a recreation must not bring the old handoff back.
        rule.runOnIdle { owner.sourceDraft.value = "" }
        restoration.emulateSavedInstanceStateRestore()
        rule.waitForIdle()
        assertEquals("a consumed handoff is never replayed", "", owner.sourceDraft.value)
        assertNull(owner.handoff.staged)
    }

    @Test fun anOccupiedDraftIsNeverReplacedAndTheHandoffIsRefusedNotKept() {
        val owner = LocalAddAttemptOwner()
        val restoration = StateRestorationTester(rule)
        owner.sourceDraft.value = other
        owner.handoff.stage(magnet)
        show(restoration, owner)
        rule.waitUntil(15_000) { owner.handoff.staged == null }
        assertEquals("the typed source is untouched", other, owner.sourceDraft.value)

        // It does not wait unseen to overwrite the draft after the attempt later clears.
        rule.runOnIdle { owner.sourceDraft.value = "" }
        restoration.emulateSavedInstanceStateRestore()
        rule.waitForIdle()
        assertEquals("", owner.sourceDraft.value)
        assertNull(owner.handoff.staged)
    }

    @Test fun aHandoffStagedForAnotherSessionIsDroppedWhenNoSessionIsLive() {
        val owner = LocalAddAttemptOwner()
        val restoration = StateRestorationTester(rule)
        owner.handoff.stage(magnet, RemoteSessionStamp(Any(), "https://x.example/RPC2\u0000u"))
        show(restoration, owner)
        rule.waitUntil(15_000) { owner.handoff.staged == null }
        assertEquals("a server job's link does not outlive its session", "", owner.sourceDraft.value)
    }
}
