package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/** Actual native engine Add plus fault-injected crash-unsafe mutation boundaries. */
class SnapshotRestoreOnceV1Test {
    @get:Rule val temp = TemporaryFolder()
    private val archive = "a".repeat(64)
    private val targetId = "b".repeat(64)
    private val place = "c".repeat(64) // Journal-only scope fixtures, not an authorized directory.
    private fun placeFor(folder: File) = LocalSnapshotRestoreFingerprint.of(
        "chunks-place-v1:" + folder.canonicalPath)

    private class Store : SnapshotRestoreJournalV1.Store {
        private val content = mutableMapOf<String, String>()
        var failWrites = false
        override fun read(key: String): String? = content[key]
        override fun compareAndCommit(key: String, expected: String?, value: String): Boolean {
            if (failWrites || content[key] != expected) return false
            content[key] = value
            return true
        }
        fun persisted(): String = content.values.single()
    }

    private fun original(): SnapshotVerifiedTorrentDocumentV1.Prepared {
        DesktopLibtorrent.ensureLoaded()
        val root = File(temp.root, "Original public torrent fixture").apply { mkdirs() }
        File(root, "sample.bin").writeBytes(ByteArray(8192) { it.toByte() })
        val bytes = TorrentBuilder().path(root).pieceSize(16 * 1024)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val parsed = TorrentMetainfoReader.preview(bytes)
        return SnapshotVerifiedTorrentDocumentV1.Prepared(
            parsed.infoHashV1, parsed.name, "private-document-name.torrent", bytes, multiFile = parsed.files.isNotEmpty())
    }

    private class FakeTarget : SnapshotRestoreOnceV1.LocalTarget {
        var hashes: List<String> = emptyList()
        var writes = 0
        var throwOnWrite = false
        var ambiguousWrite = false
        var nowStopped: Boolean? = true
        var observedPlace: File? = null
        override fun completeHashes(): List<String> = hashes.toList()
        override fun observedStoppedPlace(infoHashV1: String): File? =
            if (nowStopped == true) observedPlace else null
        override fun submitStopped(original: SnapshotRestoreOnceV1.FrozenOriginal, chosenPlace: File): Boolean {
            writes++
            observedPlace = chosenPlace
            if (throwOnWrite) throw IllegalStateException("lost response after possible Add")
            if (ambiguousWrite) return false
            hashes = hashes + TorrentMetainfoReader.preview(original.copyBytes()).infoHashV1
            return true
        }
    }

    @Test fun aChangedDestinationCannotBecomeTheReviewedPlaceAfterAdd() {
        val source = original()
        val first = temp.newFolder("first")
        val second = temp.newFolder("second")
        File(first, "place").mkdir()
        val replacement = File(second, "place").apply { mkdir() }
        val alias = File(temp.root, "choice").toPath()
        java.nio.file.Files.createSymbolicLink(alias, first.toPath())
        val chosen = File(alias.toFile(), "place")
        val reviewed = placeFor(chosen)
        val journal = SnapshotRestoreJournalV1.open(Store(), archive, targetId, listOf(source.infoHashV1))
        val target = object : SnapshotRestoreOnceV1.LocalTarget {
            private var submitted = false
            override fun completeHashes() = if (submitted) listOf(source.infoHashV1) else emptyList()
            override fun observedStoppedPlace(infoHashV1: String) = replacement
            override fun submitStopped(original: SnapshotRestoreOnceV1.FrozenOriginal, chosenPlace: File): Boolean {
                java.nio.file.Files.delete(alias)
                java.nio.file.Files.createSymbolicLink(alias, second.toPath())
                submitted = true
                return true
            }
        }
        assertEquals(SnapshotRestoreOnceV1.Outcome.UNCERTAIN,
            SnapshotRestoreOnceV1.execute(journal, source, chosen, reviewed, emptyList(), true, target))
        assertEquals(SnapshotRestoreJournalV1.Phase.ACK_UNVERIFIED, journal.entries().single().phase)
    }

    @Test fun realLocalEngineSubmitsExactlyOnceStoppedAndJournalSurvivesReopen() {
        val source = original()
        val folder = temp.newFolder("reviewed-original-place")
        val store = Store()
        val state = temp.newFolder("restored-engine-state")
        val engine = LocalTorrentEngine(LocalEngineConfig(
            listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true,
            stateDirectory = state))
        engine.start()
        try {
            val journal = SnapshotRestoreJournalV1.open(store, archive,
                targetId, listOf(source.infoHashV1))
            val target = SnapshotRestoreOnceV1.localEngine(engine)
            assertEquals(SnapshotRestoreOnceV1.Outcome.VERIFIED_PRESENT_STOPPED,
                SnapshotRestoreOnceV1.execute(journal, source, folder, placeFor(folder),
                    emptyList(), userApproved = true, target = target))
            val status = requireNotNull(engine.status(source.infoHashV1))
            assertTrue(status.stopped)
            assertEquals(0L, status.payloadDownloadedBytes)
            assertEquals(folder.absolutePath, status.savePath)
            assertEquals(SnapshotRestoreJournalV1.Phase.VERIFIED,
                SnapshotRestoreJournalV1.open(store, archive, targetId,
                    listOf(source.infoHashV1)).entries().single().phase)
            assertEquals(SnapshotRestoreOnceV1.Outcome.STALE_TARGET,
                SnapshotRestoreOnceV1.execute(journal, source, folder, placeFor(folder),
                    emptyList(), userApproved = true, target = target))
            assertTrue(store.persisted().contains("VERIFIED"))
            assertFalse(store.persisted().contains(folder.absolutePath))
            assertFalse(store.persisted().contains(source.originalName))
        } finally {
            engine.close()
        }
        val reopened = LocalTorrentEngine(LocalEngineConfig(
            listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true,
            stateDirectory = state))
        reopened.start()
        try {
            assertTrue(requireNotNull(reopened.status(source.infoHashV1)).stopped)
            assertEquals(folder.absolutePath, reopened.status(source.infoHashV1)?.savePath)
        } finally { reopened.close() }
    }

    @Test fun sameHashReplacementCannotConfirmTheEarlierSnapshotSubmission() {
        val source = original()
        val folder = temp.newFolder("exact-restore-place")
        val state = temp.newFolder("exact-restore-state")
        val canary = File(folder, "unrelated.txt").apply { writeText("keep this file") }
        val store = Store()
        val journal = SnapshotRestoreJournalV1.open(store, archive, targetId, listOf(source.infoHashV1))
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = state)
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            val target = SnapshotRestoreOnceV1.localEngine(engine)
            val replacedBeforeReadback = object : SnapshotRestoreOnceV1.LocalTarget by target {
                override fun submitStopped(original: SnapshotRestoreOnceV1.FrozenOriginal, chosenPlace: File): Boolean {
                    check(target.submitStopped(original, chosenPlace))
                    val first = requireNotNull(engine.status(source.infoHashV1))
                    check(engine.removeKeepingData(source.infoHashV1))
                    val deadline = System.nanoTime() + 5_000_000_000L
                    while (!engine.retiredNativeHandleDrained(source.infoHashV1) && System.nanoTime() < deadline) {
                        Thread.sleep(25)
                    }
                    check(engine.retiredNativeHandleDrained(source.infoHashV1))
                    val replacement = engine.addStoppedChecked(original.copyBytes(), chosenPlace) as LocalAddResult.AddedStopped
                    assertNotEquals(first.nativeReviewToken, replacement.status.nativeReviewToken)
                    assertEquals(first.savePath, replacement.status.savePath)
                    assertTrue(replacement.status.stopped)
                    return true
                }
            }
            assertEquals(SnapshotRestoreOnceV1.Outcome.UNCERTAIN,
                SnapshotRestoreOnceV1.execute(journal, source, folder, placeFor(folder),
                    emptyList(), userApproved = true, target = replacedBeforeReadback))
            assertEquals(SnapshotRestoreJournalV1.Phase.ACK_UNVERIFIED, journal.entries().single().phase)
            assertNull(target.observedStoppedPlace(source.infoHashV1))
            assertEquals(listOf(source.infoHashV1), engine.completeIdentityInventory())
            assertEquals(listOf(canary.name), requireNotNull(folder.list()).toList())
        }
        LocalTorrentEngine(config).use { reopened ->
            reopened.start()
            val previous = SnapshotRestoreJournalV1.openExisting(store, archive, targetId, listOf(source.infoHashV1))
            assertEquals(SnapshotRestoreOnceV1.Outcome.VERIFIED_PRESENT_STOPPED,
                SnapshotRestoreOnceV1.reconcilePending(previous, source.infoHashV1, folder,
                    placeFor(folder), SnapshotRestoreOnceV1.localEngine(reopened)))
            assertEquals(listOf(source.infoHashV1), reopened.completeIdentityInventory())
            assertEquals(listOf(canary.name), requireNotNull(folder.list()).toList())
            assertEquals("keep this file", canary.readText())
        }
    }

    @Test fun aDifferentPlaceCannotBorrowAnExistingReviewFingerprintForNativeAdd() {
        val source = original()
        val reviewed = temp.newFolder("approved-restore-place")
        val changed = temp.newFolder("different-restore-place")
        val journal = SnapshotRestoreJournalV1.open(
            Store(), archive, targetId, listOf(source.infoHashV1))
        val fake = FakeTarget()
        assertEquals(SnapshotRestoreOnceV1.Outcome.REFUSED,
            SnapshotRestoreOnceV1.execute(journal, source, changed,
                placeFor(reviewed), emptyList(), userApproved = true, target = fake))
        assertEquals("Mismatched Place must be refused before any native call", 0, fake.writes)
        assertEquals(SnapshotRestoreJournalV1.Phase.REVIEW, journal.entries().single().phase)
    }

    @Test fun aPreviouslyReadyJournalCannotAuthorizeADifferentPlace() {
        // A valid READY journal still belongs to its originally reviewed
        // absolute directory. A changed destination must refuse before it can
        // rewrite READY, mark IN_FLIGHT or invoke the native Add.
        val source = original()
        val approved = temp.newFolder("ready-reviewed-place")
        val changed = temp.newFolder("ready-different-place")
        val journal = SnapshotRestoreJournalV1.open(
            Store(), archive, targetId, listOf(source.infoHashV1))
        journal.prepare(source.infoHashV1, placeFor(approved))
        assertEquals(SnapshotRestoreJournalV1.Phase.READY, journal.entries().single().phase)
        val fake = FakeTarget()
        assertEquals(SnapshotRestoreOnceV1.Outcome.REFUSED,
            SnapshotRestoreOnceV1.execute(journal, source, changed,
                placeFor(approved), emptyList(), userApproved = true, target = fake))
        assertEquals(0, fake.writes)
        assertEquals(SnapshotRestoreJournalV1.Phase.READY, journal.entries().single().phase)
    }

    @Test fun aCanonicalFingerprintCannotAuthorizeARelativePlace() {
        // The reviewed digest alone is insufficient. Even a genuine canonical
        // digest must not turn a relative/current-working-directory selection
        // into an authorized native restore destination.
        val relative = File(".")
        assertTrue(relative.isDirectory)
        assertFalse(relative.isAbsolute)
        val source = original()
        val journal = SnapshotRestoreJournalV1.open(
            Store(), archive, targetId, listOf(source.infoHashV1))
        val fake = FakeTarget()
        assertEquals(SnapshotRestoreOnceV1.Outcome.REFUSED,
            SnapshotRestoreOnceV1.execute(journal, source, relative,
                placeFor(relative), emptyList(), userApproved = true, target = fake))
        assertEquals(0, fake.writes)
        assertEquals(SnapshotRestoreJournalV1.Phase.REVIEW, journal.entries().single().phase)
    }

    @Test fun recoveryCannotRelabelAStoppedJobAtAnUnreviewedPlace() {
        val source = original()
        val reviewed = temp.newFolder("original-recovery-place")
        val changed = temp.newFolder("unreviewed-recovery-place")
        val journal = SnapshotRestoreJournalV1.open(
            Store(), archive, targetId, listOf(source.infoHashV1))
        journal.prepare(source.infoHashV1, placeFor(reviewed))
        journal.beforeAdd(source.infoHashV1, placeFor(reviewed))
        val fake = FakeTarget().apply {
            hashes = listOf(source.infoHashV1)
            observedPlace = changed
        }
        assertEquals(SnapshotRestoreOnceV1.Outcome.REFUSED,
            SnapshotRestoreOnceV1.reconcilePending(journal, source.infoHashV1,
                changed, placeFor(reviewed), fake))
        assertEquals(0, fake.writes)
        assertEquals(SnapshotRestoreJournalV1.Phase.IN_FLIGHT, journal.entries().single().phase)
    }

    @Test fun failedDurablePreAddCommitNeverCallsTheEngine() {
        val source = original()
        val store = Store()
        val journal = SnapshotRestoreJournalV1.open(store, archive, targetId, listOf(source.infoHashV1))
        store.failWrites = true
        val fake = FakeTarget()
        val folder = temp.newFolder()
        assertEquals(SnapshotRestoreOnceV1.Outcome.JOURNAL_BLOCKED,
            SnapshotRestoreOnceV1.execute(journal, source, folder,
                placeFor(folder), emptyList(), true, fake))
        assertEquals(0, fake.writes)
        assertEquals(SnapshotRestoreJournalV1.Phase.REVIEW,
            journal.entries().single().phase)
    }

    @Test fun ambiguousWriteCannotBlindlyRetryEvenAfterFreshObservedAbsence() {
        val source = original()
        val store = Store()
        val journal = SnapshotRestoreJournalV1.open(store, archive, targetId, listOf(source.infoHashV1))
        val fake = FakeTarget().apply { throwOnWrite = true }
        val folder = temp.newFolder()
        assertEquals(SnapshotRestoreOnceV1.Outcome.UNCERTAIN,
            SnapshotRestoreOnceV1.execute(journal, source, folder, placeFor(folder), emptyList(), true, fake))
        assertEquals(1, fake.writes)
        assertEquals(SnapshotRestoreJournalV1.Phase.IN_FLIGHT,
            SnapshotRestoreJournalV1.open(store, archive, targetId,
                listOf(source.infoHashV1)).entries().single().phase)
        assertEquals(SnapshotRestoreOnceV1.Outcome.JOURNAL_BLOCKED,
            SnapshotRestoreOnceV1.execute(journal, source, folder, placeFor(folder), emptyList(), true, fake))
        assertEquals(1, fake.writes)
    }

    @Test fun changedOrDuplicateInventoryRefusesAnyNativeMutation() {
        val source = original()
        val journal = SnapshotRestoreJournalV1.open(Store(), archive, targetId,
            listOf(source.infoHashV1))
        val other = "f".repeat(40)
        val fake = FakeTarget().apply { hashes = listOf(other) }
        val folder = temp.newFolder()
        assertEquals(SnapshotRestoreOnceV1.Outcome.STALE_TARGET,
            SnapshotRestoreOnceV1.execute(journal, source, folder, placeFor(folder), emptyList(), true, fake))
        fake.hashes = listOf(other, other.uppercase())
        assertEquals(SnapshotRestoreOnceV1.Outcome.STALE_TARGET,
            SnapshotRestoreOnceV1.execute(journal, source, folder, placeFor(folder), fake.hashes, true, fake))
        fake.hashes = emptyList()
        assertEquals(SnapshotRestoreOnceV1.Outcome.REFUSED,
            SnapshotRestoreOnceV1.execute(journal, source, folder, placeFor(folder), emptyList(), false, fake))
        assertEquals(0, fake.writes)
    }

    @Test fun wrongObservedSavePathCannotMarkJournalVerified() {
        val source = original()
        val store = Store()
        val journal = SnapshotRestoreJournalV1.open(store, archive,
            targetId, listOf(source.infoHashV1))
        val destination = temp.newFolder("chosen-path")
        val other = temp.newFolder("wrong-path")
        val fake = object : SnapshotRestoreOnceV1.LocalTarget {
            var additions = 0
            var hashes = emptyList<String>()
            override fun completeHashes() = hashes
            override fun observedStoppedPlace(infoHashV1: String) = other
            override fun submitStopped(original: SnapshotRestoreOnceV1.FrozenOriginal, chosenPlace: File): Boolean {
                additions++
                hashes = listOf(source.infoHashV1)
                return true
            }
        }
        assertEquals(SnapshotRestoreOnceV1.Outcome.UNCERTAIN,
            SnapshotRestoreOnceV1.execute(journal, source, destination,
                placeFor(destination), emptyList(), true, fake))
        assertEquals(SnapshotRestoreJournalV1.Phase.ACK_UNVERIFIED,
            journal.entries().single().phase)
        assertEquals(SnapshotRestoreOnceV1.Outcome.STALE_TARGET,
            SnapshotRestoreOnceV1.execute(journal, source, destination,
                placeFor(destination), emptyList(), true, fake))
        assertEquals(1, fake.additions)
    }

    @Test fun interruptedRestoreCanBeConfirmedReadOnlyAfterRestartWithoutSecondAdd() {
        val source = original()
        val folder = temp.newFolder("confirmed-original-place")
        val store = Store()
        val journal = SnapshotRestoreJournalV1.open(store, archive, targetId,
            listOf(source.infoHashV1))
        val fake = FakeTarget().apply { throwOnWrite = true }
        assertEquals(SnapshotRestoreOnceV1.Outcome.UNCERTAIN,
            SnapshotRestoreOnceV1.execute(journal, source, folder, placeFor(folder),
                emptyList(), true, fake))
        assertEquals(1, fake.writes)
        // A real native Add could have registered the job before its caller
        // lost the return. Reopening the journal cannot replay it.
        fake.hashes = listOf(source.infoHashV1)
        fake.observedPlace = folder
        val reopened = SnapshotRestoreJournalV1.open(store, archive, targetId,
            listOf(source.infoHashV1))
        assertEquals(SnapshotRestoreOnceV1.Outcome.VERIFIED_PRESENT_STOPPED,
            SnapshotRestoreOnceV1.reconcilePending(reopened, source.infoHashV1,
                folder, placeFor(folder), fake))
        assertEquals(SnapshotRestoreJournalV1.Phase.VERIFIED,
            reopened.entries().single().phase)
        assertEquals(SnapshotRestoreOnceV1.Outcome.VERIFIED_PRESENT_STOPPED,
            SnapshotRestoreOnceV1.reconcilePending(reopened, source.infoHashV1,
                folder, placeFor(folder), fake))
        assertEquals(1, fake.writes)
    }

    @Test fun recoveryRefusesWrongPlaceAndHashOnlyEvidenceWithoutSendingAdd() {
        val source = original()
        val folder = temp.newFolder("reviewed-place")
        val wrongFolder = temp.newFolder("different-place")
        val store = Store()
        val journal = SnapshotRestoreJournalV1.open(store, archive, targetId,
            listOf(source.infoHashV1))
        val fake = FakeTarget().apply { throwOnWrite = true }
        assertEquals(SnapshotRestoreOnceV1.Outcome.JOURNAL_BLOCKED,
            SnapshotRestoreOnceV1.reconcilePending(journal, source.infoHashV1,
                folder, placeFor(folder), fake))
        assertEquals(SnapshotRestoreOnceV1.Outcome.UNCERTAIN,
            SnapshotRestoreOnceV1.execute(journal, source, folder, placeFor(folder),
                emptyList(), true, fake))
        assertEquals(SnapshotRestoreOnceV1.Outcome.UNCERTAIN,
            SnapshotRestoreOnceV1.reconcilePending(journal, source.infoHashV1,
                folder, placeFor(folder), fake))
        fake.hashes = listOf(source.infoHashV1)
        fake.observedPlace = wrongFolder
        assertEquals(SnapshotRestoreOnceV1.Outcome.UNCERTAIN,
            SnapshotRestoreOnceV1.reconcilePending(journal, source.infoHashV1,
                folder, placeFor(folder), fake))
        assertEquals(SnapshotRestoreOnceV1.Outcome.JOURNAL_BLOCKED,
            SnapshotRestoreOnceV1.reconcilePending(journal, source.infoHashV1,
                wrongFolder, "d".repeat(64), fake))
        fake.observedPlace = folder
        fake.nowStopped = false
        assertEquals(SnapshotRestoreOnceV1.Outcome.UNCERTAIN,
            SnapshotRestoreOnceV1.reconcilePending(journal, source.infoHashV1,
                folder, placeFor(folder), fake))
        assertEquals(SnapshotRestoreJournalV1.Phase.IN_FLIGHT,
            journal.entries().single().phase)
        assertEquals(1, fake.writes)
    }

    @Test fun twoMissingItemsFromSameArchiveDoNotCollideInDurableJournal() {
        val original = original()
        val secondHash = "d".repeat(40)
        val firstScope = SnapshotRestoreOnceV1.itemArchiveFingerprint(
            archive, original.infoHashV1)
        val secondScope = SnapshotRestoreOnceV1.itemArchiveFingerprint(
            archive, secondHash)
        assertFalse(firstScope == secondScope)
        assertEquals(firstScope, SnapshotRestoreOnceV1.itemArchiveFingerprint(
            archive, original.infoHashV1))
        val store = Store()
        val first = SnapshotRestoreJournalV1.open(store, firstScope, targetId,
            listOf(original.infoHashV1))
        first.prepare(original.infoHashV1, place)
        first.beforeAdd(original.infoHashV1, place)
        val second = SnapshotRestoreJournalV1.open(store, secondScope, targetId,
            listOf(secondHash))
        assertEquals(SnapshotRestoreJournalV1.Phase.REVIEW,
            second.entries().single().phase)
        second.prepare(secondHash, place)
        assertEquals(SnapshotRestoreJournalV1.Phase.IN_FLIGHT,
            SnapshotRestoreJournalV1.open(store, firstScope, targetId,
                listOf(original.infoHashV1)).entries().single().phase)
        assertEquals(SnapshotRestoreJournalV1.Phase.READY,
            SnapshotRestoreJournalV1.open(store, secondScope, targetId,
                listOf(secondHash)).entries().single().phase)
        try {
            SnapshotRestoreOnceV1.itemArchiveFingerprint(archive, "bad")
            fail("Invalid journal identity cannot be used")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun presenceWithoutStoppedReadbackNeverClaimsVerifiedRestore() {
        val source = original()
        val store = Store()
        val journal = SnapshotRestoreJournalV1.open(store, archive, targetId,
            listOf(source.infoHashV1))
        val fake = FakeTarget().apply { nowStopped = null }
        val folder = temp.newFolder()
        assertEquals(SnapshotRestoreOnceV1.Outcome.UNCERTAIN,
            SnapshotRestoreOnceV1.execute(journal, source, folder,
                placeFor(folder), emptyList(), true, fake))
        assertEquals(1, fake.writes)
        assertEquals(SnapshotRestoreJournalV1.Phase.ACK_UNVERIFIED,
            journal.entries().single().phase)
    }

    @Test fun restoreSubmitsTheVeryBytesValidatedBeforeMutableReviewSourceChanges() {
        val source = original()
        val authorizedBytes = source.bytes.copyOf()
        val folder = temp.newFolder("frozen-source-review")
        val journal = SnapshotRestoreJournalV1.open(
            Store(), archive, targetId, listOf(source.infoHashV1))
        var submitted: ByteArray? = null
        val target = object : SnapshotRestoreOnceV1.LocalTarget {
            var hashes = emptyList<String>()

            override fun completeHashes(): List<String> {
                // Simulate another holder changing the reviewed document's
                // backing array after metainfo validation but before Add.
                source.bytes.fill(0)
                return hashes.toList()
            }

            override fun observedStoppedPlace(infoHashV1: String): File? = folder

            override fun submitStopped(original: SnapshotRestoreOnceV1.FrozenOriginal, chosenPlace: File): Boolean {
                submitted = original.copyBytes()
                hashes = listOf(TorrentMetainfoReader.preview(original.copyBytes()).infoHashV1)
                return true
            }
        }

        assertEquals(SnapshotRestoreOnceV1.Outcome.VERIFIED_PRESENT_STOPPED,
            SnapshotRestoreOnceV1.execute(journal, source, folder, placeFor(folder),
                emptyList(), userApproved = true, target = target))
        assertTrue("Regression setup changed the shared review source",
            source.bytes.all { it == 0.toByte() })
        assertArrayEquals("The submitted torrent must be the verified snapshot",
            authorizedBytes, submitted)
        assertEquals(SnapshotRestoreJournalV1.Phase.VERIFIED,
            journal.entries().single().phase)
    }

    @Test fun changedSourceBeforeRestoreAuthorizationIsRefusedWithoutMutation() {
        val source = original()
        source.bytes.fill(0)
        val journal = SnapshotRestoreJournalV1.open(
            Store(), archive, targetId, listOf(source.infoHashV1))
        val fake = FakeTarget()
        val folder = temp.newFolder()

        assertEquals(SnapshotRestoreOnceV1.Outcome.REFUSED,
            SnapshotRestoreOnceV1.execute(journal, source, folder,
                placeFor(folder), emptyList(), userApproved = true, target = fake))
        assertEquals(0, fake.writes)
        assertEquals(SnapshotRestoreJournalV1.Phase.REVIEW,
            journal.entries().single().phase)
    }
}
