package io.github.gamesbyian.chunks

import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import io.github.gamesbyian.chunks.snapshots.SnapshotManifestV1
import io.github.gamesbyian.chunks.snapshots.SnapshotAddDraft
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
        rule.awaitAppShell()
    }

    @Test fun snapshotKeepsTheWholeIdentityWithoutAcquiringTheArchiveGrantOrOverwritingIntake() {
        for (format in listOf("v2", "hybrid")) {
            val bytes = requireNotNull(javaClass.getResourceAsStream("/bep52/$format.torrent")).use { it.readBytes() }
            val original = TorrentMetainfoReader.reviewLocalFile(bytes)
            val row = SnapshotManifestV1.Bep52Inventory(original.identity, original.name, hasDefinition = true, displayAlias = "Studio copy")
            val hash = requireNotNull(original.v2InfoHash)
            val manifest = SnapshotManifestV1.Manifest("chunks-android", "2026-10-27T18:00:00Z",
                SnapshotManifestV1.Source.LOCAL, emptyList(), listOf(row))
            val archive = SnapshotManifestV1.decode(SnapshotManifestV1.encode(manifest, mapOf(hash to bytes)))
            assertThrows(IllegalArgumentException::class.java) { archive.addSource(hash.take(40), row) }
            assertThrows(IllegalArgumentException::class.java) { archive.addSource(hash, row.copy(originalName = "wrong")) }
            val named = SnapshotAddDraft.Definition.prepare(archive, hash, row, true)
            assertNull(SnapshotAddDraft.Definition.prepare(archive, hash, row, false).alias)
            assertThrows(IllegalArgumentException::class.java) {
                SnapshotAddDraft.Definition.prepare(archive, hash, row.copy(displayAlias = "Changed"), true)
            }
            val namedOwner = LocalAddAttemptOwner()
            namedOwner.aliasDraft.value = "In progress"
            assertFalse(namedOwner.stageSnapshotSource(named))
            assertEquals("In progress", namedOwner.aliasDraft.value)
            namedOwner.aliasDraft.value = ""
            assertTrue(namedOwner.stageSnapshotSource(named))
            assertEquals("Studio copy", namedOwner.aliasDraft.value)
            assertEquals(original.identity, namedOwner.reviewedTorrent.value?.preview?.identity)
            assertNull(namedOwner.session.attemptedTicket)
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

    @Test fun decodedFallbackStagesOnlyTheSelectedMagnetAndNeverStartsOrReplaysIt() {
        val hash = "c".repeat(40)
        val link = magnet + "&tr=https%3A%2F%2Fexample.invalid%2Fprivate-key"
        fun archive(raw: String): SnapshotManifestV1.Verified {
            val item = SnapshotManifestV1.Item(hash, "handoff", SnapshotManifestV1.Recovery.MAGNET, raw,
                settings = SnapshotManifestV1.Settings(displayAlias = "Saved title"))
            val manifest = SnapshotManifestV1.Manifest("chunks-android", "2026-10-27T18:00:00Z",
                SnapshotManifestV1.Source.LOCAL, listOf(item))
            return SnapshotManifestV1.decode(SnapshotManifestV1.encode(manifest, emptyMap()))
        }
        val source = archive(link)
        val item = source.manifest.items.single()
        val draft = SnapshotAddDraft.Magnet.prepare(source, item)
        assertNull(draft.alias)
        val named = SnapshotAddDraft.Magnet.prepare(source, item, true)
        val namedOwner = LocalAddAttemptOwner()
        assertTrue(namedOwner.stageSnapshotSource(named))
        assertEquals("Saved title", namedOwner.aliasDraft.value)
        assertEquals(link, namedOwner.sourceDraft.value)
        assertFalse(named.toString().contains("Saved title"))
        assertFalse(draft.toString().contains("private-key"))
        assertThrows(IllegalArgumentException::class.java) {
            SnapshotAddDraft.Magnet.prepare(source, item.copy(magnet = magnet))
        }
        for (extra in listOf("&so=1", "&xs=https://example.invalid/one", "&%78t=urn:btmh:1220" + "d".repeat(64))) {
            val changed = archive(link + extra)
            assertThrows(IllegalArgumentException::class.java) {
                SnapshotAddDraft.Magnet.prepare(changed, changed.manifest.items.single())
            }
        }
        val owner = LocalAddAttemptOwner()
        owner.pendingSharedMagnet.value = other
        assertFalse(owner.stageSnapshotSource(draft))
        owner.pendingSharedMagnet.value = null
        assertTrue(owner.stageSnapshotSource(draft))
        assertFalse(owner.stageSnapshotSource(draft))
        assertEquals(UniversalAddRouteTarget.Local, owner.addDestination.value)
        assertEquals(hash, owner.routingPersonChoiceFor.value)
        assertEquals(link, owner.sourceDraft.value)
        assertNull(owner.reviewedTorrent.value)
        assertNull(owner.session.attemptedTicket)
        val restoration = StateRestorationTester(rule)
        show(restoration, owner)
        rule.runOnIdle { owner.sourceDraft.value = "" }
        restoration.emulateSavedInstanceStateRestore()
        rule.awaitAppShell()
        rule.waitForIdle()
        assertEquals("", owner.sourceDraft.value)
        assertNull(owner.session.attemptedTicket)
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
        rule.awaitAppShell()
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
        rule.awaitAppShell()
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
