package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.snapshotPriorities
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotPriorityRestore
import io.github.gamesbyian.chunks.snapshots.SnapshotRestorePreviewV1
import io.github.gamesbyian.chunks.snapshots.SnapshotFilePriorities
import io.github.gamesbyian.chunks.snapshots.SnapshotManifestV1
import io.github.gamesbyian.chunks.snapshots.SnapshotSettingsCapture

import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Random
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentStatus
import org.libtorrent4j.Vectors
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.int_string_map
import org.libtorrent4j.swig.libtorrent
import org.libtorrent4j.swig.torrent_flags_t
import org.libtorrent4j.swig.torrent_status

/**
 * Real libtorrent sessions transferring real bytes over loopback BitTorrent
 * (no trackers, DHT, LSD or port mapping; nothing leaves the machine).
 */
class LocalTorrentEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()

    @After fun stop() { engines.forEach { it.close() } }

    private fun engine(minReconnectSeconds: Int? = null): LocalTorrentEngine = LocalTorrentEngine(LocalEngineConfig(
        listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true,
        minReconnectSeconds = minReconnectSeconds
    )).also { it.start(); engines += it }

    private class Fixture(val root: File, val torrent: ByteArray, val files: Map<String, ByteArray>)

    private fun fixture(v1Only: Boolean = false): Fixture {
        val parent = temp.newFolder("seed")
        val root = File(parent, "Chunks public fixture").apply { mkdirs() }
        val random = Random(42)
        val files = linkedMapOf(
            "episode.bin" to ByteArray(1_300_000).also { random.nextBytes(it) },
            "extras/notes.txt" to "Locally generated test payload".toByteArray()
        )
        for ((name, bytes) in files) File(root, name).apply { parentFile.mkdirs() }.writeBytes(bytes)
        val builder = TorrentBuilder().path(root).pieceSize(64 * 1024)
        if (v1Only) builder.flags(TorrentBuilder.V1_ONLY)
        val torrent = builder.generate().entry().bencode()
        return Fixture(root, torrent, files)
    }

    private fun waitFor(timeoutMs: Long = 60_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for engine state")
            Thread.sleep(100)
        }
    }

    /**
     * libtorrent's verified-piece progress is not proof that its asynchronous
     * disk cache is already readable by an independent filesystem consumer.
     * Every post-download byte-array assertion must follow the same exact-hash
     * CACHE_FLUSHED gate used by Android's SAF library-copy path.
     */
    private fun requireFlushed(engine: LocalTorrentEngine, infoHash: String) {
        waitFor {
            val state = engine.status(infoHash)
            state?.progressPpm == 1_000_000 &&
                state.state in setOf(LocalTransferState.FINISHED, LocalTransferState.SEEDING)
        }
        assertTrue("Native cache flush must finish before disk byte readback",
            engine.flushCompletedForLibraryRead(infoHash, timeoutMs = 30_000L))
    }

    private fun added(result: LocalAddResult): LocalTransferStatus {
        assertTrue(result.toString(), result is LocalAddResult.AddedStopped)
        return (result as LocalAddResult.AddedStopped).status
    }

    @Test fun fileGeometryReturnsTheBoundedPayloadWithoutChangingTheJob() {
        val fixture = fixture(v1Only = true)
        val device = engine()
        val row = added(device.addStopped(fixture.torrent, temp.newFolder("geometry")))
        val identity = io.github.gamesbyian.chunks.model.TorrentIdentity(row.infoHash, null)
        val owner = LocalFolderOwner(identity, row.nativeReviewToken, row.savePath)
        val expected = requireNotNull(device.files(row.infoHash)).map { LocalFileGeometry(it.path, it.sizeBytes) }
        assertEquals(2, expected.size)
        assertEquals(expected, device.readFileGeometry(identity, 2, owner))
        assertEquals(expected.take(1), device.readFileGeometry(identity, 1))
        assertNull(device.readFileGeometry(identity, 2, owner.copy(token = "retired")))
        assertNull(device.readFileGeometry(identity, 2, owner.copy(place = "/different")))
        assertTrue(requireNotNull(device.status(row.infoHash)).stopped)
    }

    @Test fun scalarRunFlagsMatchThePackagedNativeMasks() {
        val masks = listOf(TorrentFlags.PAUSED, TorrentFlags.AUTO_MANAGED, TorrentFlags.UPLOAD_MODE,
            TorrentFlags.STOP_WHEN_READY, TorrentFlags.SHARE_MODE)
        val raw = torrent_status()
        try {
            for (combination in 0 until (1 shl masks.size)) {
                var flags = torrent_flags_t()
                try {
                    for ((index, mask) in masks.withIndex()) if (combination and (1 shl index) != 0) {
                        val next = flags.or_(mask)
                        flags.delete()
                        flags = next
                    }
                    raw.setFlags(flags)
                    val observed = TorrentStatus(raw).runFlags()
                    fun native(index: Int): Boolean {
                        val match = flags.and_(masks[index])
                        return try { match.non_zero() } finally { match.delete() }
                    }
                    assertEquals(native(0), observed.paused)
                    assertEquals(native(1), observed.automaticallyManaged)
                    assertEquals(native(0) && !native(1), observed.stopped)
                    assertEquals(native(2), observed.uploadOnly)
                    assertEquals(native(3), observed.stopWhenReady)
                    assertEquals(native(4), observed.shareMode)
                } finally {
                    flags.delete()
                }
            }
        } finally {
            raw.delete()
        }
    }

    @Test fun downloadsRealBytesFromALoopbackSeedAndThenSeeds() {
        val fixture = fixture()
        val seeder = engine()
        val seeded = added(seeder.addStopped(fixture.torrent, fixture.root.parentFile))
        assertTrue(seeded.stopped)
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seeded.infoHash).outcome)
        waitFor { seeder.status(seeded.infoHash)?.state == LocalTransferState.SEEDING }
        assertTrue(seeder.listenPort() > 0)

        val destination = temp.newFolder("chosen destination")
        val leecher = engine()
        val leeching = added(leecher.addStopped(fixture.torrent, destination,
            listOf(InetSocketAddress("127.0.0.1", seeder.listenPort()))))
        assertEquals(seeded.infoHash, leeching.infoHash)
        assertEquals("Chunks public fixture", leeching.name)
        assertEquals(0, leeching.progressPpm)
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(leeching.infoHash).outcome)
        waitFor {
            val state = leecher.status(leeching.infoHash)?.state
            state == LocalTransferState.SEEDING || state == LocalTransferState.FINISHED
        }

        requireFlushed(leecher, leeching.infoHash)
        for ((name, bytes) in fixture.files)
            assertArrayEquals(name, bytes, File(destination, "Chunks public fixture/$name").readBytes())
        val done = requireNotNull(leecher.status(leeching.infoHash))
        assertEquals(1_000_000, done.progressPpm)
        assertEquals(fixture.files.values.sumOf { it.size.toLong() }, done.doneBytes)
        // Session counters are refreshed on libtorrent's stats tick, not instantly.
        waitFor { (leecher.status(leeching.infoHash)?.payloadDownloadedBytes ?: 0) >= done.doneBytes }
        waitFor { (seeder.status(seeded.infoHash)?.payloadUploadedBytes ?: 0) >= done.doneBytes }
    }

    /**
     * #568 feasibility evidence: libtorrent4j exposes a built-in POSIX disk
     * backend. This tests only ordinary seekable File paths in a disposable
     * native JVM fixture, NOT Android SAF, public Downloads or provider FDs.
     */
    @Test fun posixDiskIoDownloadsRealMultiFileBytesAndRestoresStopped() {
        val fixture = fixture()
        val seeder = engine()
        val source = added(seeder.addStopped(fixture.torrent, fixture.root.parentFile))
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(source.infoHash).outcome)
        waitFor { seeder.status(source.infoHash)?.state == LocalTransferState.SEEDING }

        val state = temp.newFolder("posix-resume-state")
        val destination = temp.newFolder("posix-destination")
        fun posixEngine(): LocalTorrentEngine = LocalTorrentEngine(LocalEngineConfig(
            listenInterfaces = "127.0.0.1:0",
            allowMultipleConnectionsPerIp = true,
            stateDirectory = state,
            diskIoMode = LocalDiskIoMode.POSIX
        )).also { it.start(); engines += it }

        val first = posixEngine()
        val target = added(first.addStopped(fixture.torrent, destination,
            listOf(InetSocketAddress("127.0.0.1", seeder.listenPort()))))
        assertEquals(LocalCommandOutcome.VERIFIED, first.resume(target.infoHash).outcome)
        requireFlushed(first, target.infoHash)
        for ((name, bytes) in fixture.files) {
            assertArrayEquals(name, bytes, File(destination, "Chunks public fixture/$name").readBytes())
        }
        assertEquals(1_000_000, first.status(target.infoHash)?.progressPpm)
        assertEquals(1, first.saveResumeData())
        first.close()

        val reopened = posixEngine()
        assertTrue("No resume restore should fail", reopened.restoreProblems.isEmpty())
        val observed = requireNotNull(reopened.status(target.infoHash))
        assertTrue("Restored POSIX-backed torrent must be stopped", observed.stopped)
        assertEquals(destination.absolutePath, observed.savePath)
        waitFor { reopened.status(target.infoHash)?.progressPpm == 1_000_000 }
        for ((name, bytes) in fixture.files) {
            assertArrayEquals(name, bytes, File(destination, "Chunks public fixture/$name").readBytes())
        }
    }

    @Test fun stoppedAddWritesNothingAndPauseResumeReadBack() {
        val fixture = fixture()
        val destination = temp.newFolder("dest")
        val engine = engine()
        val status = added(engine.addStopped(fixture.torrent, destination))
        Thread.sleep(1_000)
        val still = requireNotNull(engine.status(status.infoHash))
        assertTrue(still.stopped)
        assertEquals(0L, still.payloadDownloadedBytes)
        assertEquals(destination.absolutePath, still.savePath)
        val resumed = engine.resume(status.infoHash)
        assertEquals(LocalCommandOutcome.VERIFIED, resumed.outcome)
        assertFalse(resumed.status!!.stopped)
        val paused = engine.pause(status.infoHash)
        assertEquals(LocalCommandOutcome.VERIFIED, paused.outcome)
        assertTrue(paused.status!!.stopped)
        assertEquals(LocalCommandOutcome.NOT_FOUND, engine.pause("b".repeat(40)).outcome)
    }

    @Test fun checkedTorrentRechecksAndReplacesExistingRegularPayloadWithoutTouchingSibling() {
        val fixture = fixture()
        val seeder = engine()
        val source = added(seeder.addStopped(fixture.torrent, fixture.root.parentFile))
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(source.infoHash).outcome)
        waitFor { seeder.status(source.infoHash)?.state == LocalTransferState.SEEDING }

        val destination = temp.newFolder("checked-first-start-existing")
        val receiver = engine()
        val added = added(receiver.addStoppedChecked(fixture.torrent, destination,
            listOf(InetSocketAddress("127.0.0.1", seeder.listenPort()))))
        val payload = File(destination, "Chunks public fixture/episode.bin")
        assertTrue(payload.parentFile.isDirectory || payload.parentFile.mkdirs())
        val existing = ByteArray(fixture.files.getValue("episode.bin").size)
            .also { Random(568).nextBytes(it) }
        payload.writeBytes(existing)
        val unrelated = File(destination, "Important unrelated document.txt")
        val siblingBytes = byteArrayOf(11, 22, 33, 44)
        unrelated.writeBytes(siblingBytes)

        assertEquals(LocalCommandOutcome.VERIFIED, receiver.resume(added.infoHash).outcome)
        requireFlushed(receiver, added.infoHash)
        assertArrayEquals("Conventional same-path BitTorrent replacement",
            fixture.files.getValue("episode.bin"), payload.readBytes())
        assertArrayEquals("A differently named sibling is not torrent payload",
            siblingBytes, unrelated.readBytes())
        assertArrayEquals(fixture.files.getValue("extras/notes.txt"),
            File(destination, "Chunks public fixture/extras/notes.txt").readBytes())
    }

    @Test fun checkedDifferentInfohashesCannotReserveOneStillEmptyNativePayload() {
        val fixture = fixture()
        // Two distinct torrent identities with IDENTICAL relative output
        // paths. No disk file yet exists, so a file-existence survey alone
        // would approve both jobs before either native writer is started.
        val otherParent = temp.newFolder("second-seed")
        val otherRoot = File(otherParent, "Chunks public fixture").apply { mkdirs() }
        File(otherRoot, "episode.bin").writeBytes(
            ByteArray(1_300_000).also { Random(569).nextBytes(it) })
        File(otherRoot, "extras/notes.txt").apply {
            parentFile.mkdirs()
            writeText("Different bytes for a different exact infohash")
        }
        val secondTorrent = TorrentBuilder().path(otherRoot)
            .pieceSize(64 * 1024).generate().entry().bencode()
        val dest = temp.newFolder("shared-stopped-target")
        val native = engine()
        val first = added(native.addStoppedChecked(fixture.torrent, dest))
        val refused = native.addStoppedChecked(secondTorrent, dest)
        assertTrue("A second checked job must not claim the same future writer paths: $refused",
            refused is LocalAddResult.Refused)
        assertTrue((refused as LocalAddResult.Refused).reason.contains("reserves"))
        assertEquals("Refused Add may not register a second native handle", 1,
            native.list().size)
        assertTrue(native.status(first.infoHash)?.stopped == true)
        assertFalse(File(dest, "Chunks public fixture/episode.bin").exists())

        // libtorrent removal is non-blocking. Even after the job disappears
        // from the visible inventory, queued native writes may retain its
        // handle. Do not let a different torrent claim that name in-session.
        assertTrue(native.removeKeepingData(first.infoHash))
        assertNull(native.status(first.infoHash))
        assertTrue(native.addStoppedChecked(secondTorrent, dest) is LocalAddResult.Refused)
        assertTrue(native.list().isEmpty())
        assertFalse(File(dest, "Chunks public fixture/episode.bin").exists())
    }

    /** Invariant control `local-delete-ignores-shared-payload`: no deletion of a payload another job references. */
    @Test fun removeWithDataRefusesWhileAnotherRegisteredTransferReferencesTheSamePayloadFiles() {
        val first = fixture()
        val otherParent = temp.newFolder("shared-delete-second")
        val otherRoot = File(otherParent, "Chunks public fixture").apply { mkdirs() }
        File(otherRoot, "episode.bin").writeBytes(ByteArray(1_300_000).also { Random(777).nextBytes(it) })
        File(otherRoot, "extras/notes.txt").apply { parentFile.mkdirs(); writeText("different bytes, same declared path") }
        val secondTorrent = TorrentBuilder().path(otherRoot).pieceSize(64 * 1024).generate().entry().bencode()
        val destination = first.root.parentFile
        val instance = engine()
        val a = added(instance.addStopped(first.torrent, destination))
        val b = instance.addStopped(secondTorrent, destination)
        assertTrue("setup: a second job may reference the same declared files: $b", b is LocalAddResult.AddedStopped)
        val status = requireNotNull(instance.status(a.infoHash))
        val receipt = instance.removeWithDataIfMatching(status.infoHash, status.name, status.savePath, status.nativeReviewToken)
        assertEquals("a shared payload is never deleted: ${receipt.reason}", LocalDeleteDataDispatch.REFUSED, receipt.dispatch)
        assertNotNull("the job stays registered", instance.status(a.infoHash))
        for ((name, bytes) in first.files) assertArrayEquals(name, bytes, File(first.root, name).readBytes())
    }

    @Test fun removeWithDataRefusesAnotherRegistrationThroughResolvedRootAlias() {
        val source = fixture()
        val destination = source.root.parentFile
        val aliasParent = temp.newFolder("shared-delete-alias")
        val aliasTarget = File(aliasParent, "indirect")
        Files.createSymbolicLink(aliasTarget.toPath(), destination.parentFile.toPath())
        val alias = File(aliasTarget, destination.name)
        val other = TorrentBuilder().path(source.root).pieceSize(32 * 1024)
            .flags(TorrentBuilder.V1_ONLY).setPrivate(true).generate().entry().bencode()
        val instance = engine()
        val first = added(instance.addStopped(source.torrent, destination))
        val second = added(instance.addStopped(other, alias))
        assertTrue(first.infoHash != second.infoHash)
        val status = requireNotNull(instance.status(first.infoHash))
        val receipt = instance.removeWithDataIfMatching(status.infoHash, status.name, status.savePath, status.nativeReviewToken)
        assertEquals(LocalDeleteDataDispatch.REFUSED, receipt.dispatch)
        assertEquals("Payload shared by another transfer", receipt.reason)
        assertNotNull(instance.status(first.infoHash))
        assertNotNull(instance.status(second.infoHash))
        for ((name, bytes) in source.files) assertArrayEquals(name, bytes, File(source.root, name).readBytes())
    }

    @Test fun newlyLinkedFileBlocksNativeDeletionAfterACleanPreview() {
        val source = fixture(v1Only = true)
        val instance = engine()
        val added = added(instance.addStopped(source.torrent, source.root.parentFile))
        val review = requireNotNull(instance.status(added.infoHash))
        assertEquals(2, (instance.previewDeleteWithData(review) as LocalDeleteDataPreview.Reviewed).fileCount)
        val payload = File(source.root, "episode.bin")
        val outside = File(temp.newFolder("another-library"), "shared-episode.bin")
        Files.createLink(outside.toPath(), payload.toPath())
        val expected = "A payload file has multiple hardlinks"
        assertEquals(LocalDeleteDataPreview.Blocked(expected), instance.previewDeleteWithData(review))
        val receipt = instance.removeWithDataIfMatching(review.infoHash, review.name, review.savePath,
            review.nativeReviewToken)
        assertEquals(LocalDeleteDataDispatch.REFUSED, receipt.dispatch)
        assertEquals(expected, receipt.reason)
        assertEquals(LocalDeleteDataReadback.UNAVAILABLE, receipt.payloadReadback())
        assertEquals(review.nativeReviewToken, instance.status(review.infoHash)?.nativeReviewToken)
        assertTrue(instance.removeKeepingDataIfMatching(review.infoHash, review.name, review.savePath,
            review.nativeReviewToken))
        assertNull(instance.status(review.infoHash))
        assertTrue(Files.isSameFile(payload.toPath(), outside.toPath()))
        assertArrayEquals(source.files.getValue("episode.bin"), outside.readBytes())
    }

    /** libtorrent lets go of a removed job a moment later, and only a few rounds in a hundred meet that moment. */
    @Test fun addingAgainRightAfterARemoveGivesThatRemoveAsTheReason() {
        val source = fixture(v1Only = true)
        val place = source.root.parentFile
        val instance = engine()
        var status = added(instance.addStoppedChecked(source.torrent, place))
        for (round in 0 until 80) {
            val withFiles = round % 2 == 1
            for ((name, bytes) in source.files) File(source.root, name).apply { parentFile.mkdirs() }.writeBytes(bytes)
            status = requireNotNull(instance.status(status.infoHash))
            if (withFiles) assertEquals(LocalDeleteDataDispatch.REQUESTED, instance.removeWithDataIfMatching(status.infoHash,
                status.name, status.savePath, status.nativeReviewToken).dispatch)
            else assertTrue(instance.removeKeepingDataIfMatching(status.infoHash, status.name, status.savePath, status.nativeReviewToken))
            val deadline = System.currentTimeMillis() + 20_000
            var again = instance.addStoppedChecked(source.torrent, place)
            while (again is LocalAddResult.Refused && System.currentTimeMillis() < deadline) {
                assertTrue("$round ${again.reason}", again.reason.startsWith("The previous Remove"))
                assertEquals("$round", !withFiles, "files were kept" in again.reason)
                Thread.sleep(5)
                again = instance.addStoppedChecked(source.torrent, place)
            }
            status = added(again)
            assertEquals("$round", !withFiles, File(source.root, "episode.bin").exists())
        }
    }

    /** Invariant control `local-delete-ignores-unsafe-path`: a payload path that cannot be proven contained is never deleted. */
    @Test fun removeWithDataRefusesWhenAPayloadDirectoryWasSwappedForASymlinkAfterReview() {
        val source = fixture()
        val destination = source.root.parentFile
        val instance = engine()
        val added = added(instance.addStopped(source.torrent, destination))
        val status = requireNotNull(instance.status(added.infoHash))
        val moved = File(destination, "moved-away-payload")
        assertTrue(source.root.renameTo(moved))
        java.nio.file.Files.createSymbolicLink(source.root.toPath(), moved.toPath())
        assertEquals(LocalDeleteDataPreview.Blocked("Torrent payload path crosses a symbolic link"),
            instance.previewDeleteWithData(status))
        val receipt = instance.removeWithDataIfMatching(status.infoHash, status.name, status.savePath, status.nativeReviewToken)
        assertEquals("an uncontained payload path is never deleted: ${receipt.reason}",
            LocalDeleteDataDispatch.REFUSED, receipt.dispatch)
        for ((name, bytes) in source.files) assertArrayEquals(name, bytes, File(moved, name).readBytes())
    }

    @Test fun restoredStoppedTorrentReservesItsPayloadPathsBeforeAnotherCheckedAdd() {
        val fixture = fixture()
        val otherParent = temp.newFolder("restored-conflict-source")
        val otherRoot = File(otherParent, "Chunks public fixture").apply { mkdirs() }
        File(otherRoot, "episode.bin").writeBytes(
            ByteArray(1_300_000).also { Random(1570).nextBytes(it) })
        File(otherRoot, "extras/notes.txt").apply {
            parentFile.mkdirs()
            writeText("Different content, identical declared backing path")
        }
        val otherTorrent = TorrentBuilder().path(otherRoot)
            .pieceSize(64 * 1024).generate().entry().bencode()

        val state = temp.newFolder("restored-reservation-state")
        val destination = temp.newFolder("restored-reservation-destination")
        val first = persistentEngine(state)
        val registered = added(first.addStoppedChecked(fixture.torrent, destination))
        assertTrue(registered.stopped)
        assertTrue(verifiedSavedResumeEvent(state, registered.infoHash))
        first.close()

        val restored = persistentEngine(state)
        assertTrue("A valid stopped job must restore: " + restored.restoreProblems,
            restored.restoreProblems.isEmpty())
        assertTrue(requireNotNull(restored.status(registered.infoHash)).stopped)
        val competing = restored.addStoppedChecked(otherTorrent, destination)
        assertTrue("Restored job must exclude a second checked native writer: $competing",
            competing is LocalAddResult.Refused)
        assertTrue((competing as LocalAddResult.Refused).reason.contains("reserves"))
        assertEquals(1, restored.list().size)
        assertEquals(LocalCommandOutcome.VERIFIED,
            restored.resume(registered.infoHash).outcome)
    }

    @Test fun restoredCheckedTorrentRefusesPayloadSymlinkOutsideChosenFolder() {
        val fixture = fixture()
        val state = temp.newFolder("restored-symlink-state")
        val destination = temp.newFolder("restored-symlink-destination")
        val first = persistentEngine(state)
        val registered = added(first.addStoppedChecked(fixture.torrent, destination))
        first.close()

        val outside = File(temp.newFolder("restored-external-canary"), "critical.txt")
            .apply { writeText("unrelated external data") }
        val link = File(destination, "Chunks public fixture/episode.bin")
        assertTrue(link.parentFile.isDirectory || link.parentFile.mkdirs())
        Files.createSymbolicLink(link.toPath(), outside.toPath())

        val restored = persistentEngine(state)
        assertNotNull("Recovered torrent remains visible, but stopped",
            restored.status(registered.infoHash))
        assertEquals(LocalCommandOutcome.REFUSED,
            restored.resume(registered.infoHash).outcome)
        assertEquals("unrelated external data", outside.readText())
        assertTrue(Files.isSymbolicLink(link.toPath()))
    }

    @Test fun checkedStoppedRestartMayRecheckExistingSkippedRegularFile() {
        val sourceParent = temp.newFolder("checked-post-stop-source")
        val sourceRoot = File(sourceParent, "Stopped checked fixture").apply { mkdirs() }
        val first = ByteArray(512 * 1024).also { Random(5681L).nextBytes(it) }
        val delayed = ByteArray(768 * 1024).also { Random(5682L).nextBytes(it) }
        File(sourceRoot, "initial.bin").writeBytes(first)
        File(sourceRoot, "delayed.bin").writeBytes(delayed)
        val metainfo = TorrentBuilder().path(sourceRoot).pieceSize(32 * 1024)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val seeder = engine()
        val source = added(seeder.addStopped(metainfo, sourceParent))
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(source.infoHash).outcome)
        waitFor { seeder.status(source.infoHash)?.state == LocalTransferState.SEEDING }

        val root = temp.newFolder("checked-stopped-existing-dest")
        val leecher = engine()
        val transfer = added(leecher.addStoppedChecked(metainfo, root))
        val skipped = requireNotNull(leecher.files(transfer.infoHash))
            .single { it.path.endsWith("/delayed.bin") }
        assertEquals(LocalCommandOutcome.VERIFIED,
            leecher.setFileWanted(transfer.infoHash, leecher.reviewFile(transfer.infoHash, skipped.index), false))
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(transfer.infoHash).outcome)
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.pause(transfer.infoHash).outcome)

        val payload = File(root, "Stopped checked fixture/delayed.bin")
        assertTrue(payload.parentFile.isDirectory || payload.parentFile.mkdirs())
        payload.writeBytes(ByteArray(delayed.size).also { Random(9878L).nextBytes(it) })
        val unrelated = File(root, "do-not-touch.txt").apply { writeText("keep me") }
        assertEquals(LocalCommandOutcome.VERIFIED,
            leecher.setFileWanted(transfer.infoHash, leecher.reviewFile(transfer.infoHash, skipped.index), true))
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(transfer.infoHash).outcome)
        assertTrue(leecher.connectPeer(transfer.infoHash,
            InetSocketAddress("127.0.0.1", seeder.listenPort())))
        requireFlushed(leecher, transfer.infoHash)
        assertArrayEquals(delayed, payload.readBytes())
        assertArrayEquals(first,
            File(root, "Stopped checked fixture/initial.bin").readBytes())
        assertEquals("keep me", unrelated.readText())
    }

    @Test fun checkedCompletedRestartRefusesSymlinkReplacedVerifiedPayload() {
        val fixture = fixture()
        val seeder = engine()
        val seeded = added(seeder.addStopped(fixture.torrent, fixture.root.parentFile))
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seeded.infoHash).outcome)
        waitFor { seeder.status(seeded.infoHash)?.state == LocalTransferState.SEEDING }
        val root = temp.newFolder("checked-restart-symlink")
        val receiver = engine()
        val checked = added(receiver.addStoppedChecked(fixture.torrent, root,
            listOf(InetSocketAddress("127.0.0.1", seeder.listenPort()))))
        assertEquals(LocalCommandOutcome.VERIFIED, receiver.resume(checked.infoHash).outcome)
        requireFlushed(receiver, checked.infoHash)
        assertEquals(LocalCommandOutcome.VERIFIED, receiver.pause(checked.infoHash).outcome)

        val payload = File(root, "Chunks public fixture/episode.bin")
        assertTrue("Only the test-owned completed payload may be replaced",
            payload.delete())
        val external = temp.newFile("external-unowned").apply {
            writeText("external data must not be adopted")
        }
        Files.createSymbolicLink(payload.toPath(), external.toPath())
        val refused = receiver.resume(checked.infoHash)
        assertEquals(LocalCommandOutcome.REFUSED, refused.outcome)
        assertTrue(requireNotNull(refused.status).stopped)
        assertEquals("external data must not be adopted", external.readText())
        assertTrue(Files.isSymbolicLink(payload.toPath()))
    }

    // Install an exclusive-create collision after startup inventory. Pending magnets remain
    // inspectable, so this reaches native registration and fails the actual first resume write.
    private fun blockInitialResume(state: File, torrent: ByteArray): File {
        val hash = org.libtorrent4j.TorrentInfo.bdecode(torrent).infoHashes().v1.toHex().lowercase()
        val collision = File(state, "$hash.resume-event.000000000001")
        Files.write(collision.toPath(), "preserve this record".toByteArray(), java.nio.file.StandardOpenOption.CREATE_NEW)
        return collision
    }

    @Test fun checkedPartialAddStillRefusesSymlinkEscapeBeforeFirstStart() {
        val fixture = fixture()
        val state = temp.newFolder("checked-partial-state")
        val moved = File(temp.root, "checked-state-still-preserved")
        val target = persistentEngine(state)
        assertTrue(state.renameTo(moved))
        state.writeText("no longer a writable resume directory")
        val destination = temp.newFolder("checked-partial-destination")
        assertTrue(target.addStoppedChecked(fixture.torrent, destination) is LocalAddResult.Refused)
        assertTrue(target.list().isEmpty())
        assertEquals("no longer a writable resume directory", state.readText())
        assertTrue(state.delete())
        assertTrue(moved.renameTo(state))
        val collision = blockInitialResume(state, fixture.torrent)
        try {
            target.addStoppedChecked(fixture.torrent, destination)
            fail("A failed initial resume write cannot report a complete Add")
        } catch (_: java.io.IOException) {
            // The native handle survives an uncertain resume commit.
        }
        assertEquals("preserve this record", collision.readText())
        val partial = target.list().single()
        assertTrue(partial.stopped)
        val outside = File(temp.newFolder("external-target"), "critical.bin")
            .apply { writeText("stay intact") }
        val payload = File(destination, "Chunks public fixture/episode.bin")
        assertTrue(payload.parentFile.isDirectory || payload.parentFile.mkdirs())
        Files.createSymbolicLink(payload.toPath(), outside.toPath())
        assertEquals(LocalCommandOutcome.REFUSED, target.resume(partial.infoHash).outcome)
        assertEquals("stay intact", outside.readText())
        assertTrue(Files.isSymbolicLink(payload.toPath()))
    }

    @Test fun checkedTorrentRefusesSymlinkParentIntroducedAfterAdd() {
        val fixture = fixture()
        val destination = temp.newFolder("checked-symlink-start")
        val external = temp.newFolder("checked-symlink-target")
        val target = engine()
        val added = added(target.addStoppedChecked(fixture.torrent, destination))
        val link = File(destination, "Chunks public fixture")
        // Paused libtorrent versions may materialize an empty parent directory
        // before Start. Replace only our own disposable empty test directory.
        if (link.exists()) {
            assertTrue(link.isDirectory)
            assertTrue(link.list().orEmpty().isEmpty())
            assertTrue(link.delete())
        }
        Files.createSymbolicLink(link.toPath(), external.toPath())

        val refused = target.resume(added.infoHash)
        assertEquals(LocalCommandOutcome.REFUSED, refused.outcome)
        assertTrue(requireNotNull(refused.status).stopped)
        assertTrue(refused.status?.error.orEmpty().contains("Cannot verify"))
        assertTrue("External directory cannot receive payload", external.list().isEmpty())
        assertTrue("The planted link must not be deleted", Files.isSymbolicLink(link.toPath()))
    }

    @Test fun checkedFirstStartAndStoppedCheckRefuseRetargetedRootAncestorAlias() {
        val source = fixture(v1Only = true)
        val oldParent = temp.newFolder("first-start-old-parent")
        val newParent = temp.newFolder("first-start-new-parent")
        val oldRoot = File(oldParent, "download").apply { mkdirs() }
        val newRoot = File(newParent, "download").apply { mkdirs() }
        val aliasParent = temp.newFolder("first-start-alias")
        val link = File(aliasParent, "indirect")
        Files.createSymbolicLink(link.toPath(), oldParent.toPath())
        val root = File(link, "download")
        // Both destinations hold identical disposable bytes. A content match
        // cannot authorize the different resolved path after the alias changes.
        assertTrue(source.root.copyRecursively(File(oldRoot, source.root.name)))
        assertTrue(source.root.copyRecursively(File(newRoot, source.root.name)))
        val instance = engine()
        val job = added(instance.addStoppedChecked(source.torrent, root))
        assertEquals(root.absolutePath, requireNotNull(instance.status(job.infoHash)).savePath)
        assertTrue(Files.deleteIfExists(link.toPath()))
        Files.createSymbolicLink(link.toPath(), newParent.toPath())
        assertFalse(instance.beginStoppedVerification(job.infoHash))
        assertEquals(LocalCommandOutcome.REFUSED, instance.recheckStopped(job.infoHash).outcome)
        val result = instance.resume(job.infoHash)
        assertEquals(LocalCommandOutcome.REFUSED, result.outcome)
        assertTrue(requireNotNull(result.status).stopped)
        assertTrue(result.status?.error.orEmpty().contains("reservation changed"))
        for ((name, bytes) in source.files) {
            assertArrayEquals(bytes, File(oldRoot, "${source.root.name}/$name").readBytes())
            assertArrayEquals(bytes, File(newRoot, "${source.root.name}/$name").readBytes())
        }
    }

    @Test fun checkedFirstStartRefusesRetargetedAliasEvenWhenBothRootsAreEmpty() {
        val source = fixture(v1Only = true)
        val originalParent = temp.newFolder("first-start-empty-original")
        val replacementParent = temp.newFolder("first-start-empty-replacement")
        val originalRoot = File(originalParent, "download").apply { assertTrue(mkdir()) }
        val replacementRoot = File(replacementParent, "download").apply { assertTrue(mkdir()) }
        val alias = File(temp.root, "first-start-empty-alias")
        Files.createSymbolicLink(alias.toPath(), originalParent.toPath())
        val root = File(alias, "download")
        val instance = engine()
        val job = added(instance.addStoppedChecked(source.torrent, root))
        assertEquals(root.absolutePath, requireNotNull(instance.status(job.infoHash)).savePath)
        Files.delete(alias.toPath())
        Files.createSymbolicLink(alias.toPath(), replacementParent.toPath())
        // An empty replacement root passes the older collision survey. The
        // exact reservation check must be what prevents native Start.
        val result = instance.resume(job.infoHash)
        assertEquals(LocalCommandOutcome.REFUSED, result.outcome)
        assertTrue(requireNotNull(result.status).stopped)
        assertTrue(result.status?.error.orEmpty().contains("reservation changed"))
        assertTrue(originalRoot.walk().none(File::isFile))
        assertTrue(replacementRoot.walk().none(File::isFile))
    }

    @Test fun checkedFirstStartRefusesWhenTheReviewedFileOrderDiffersFromNative() {
        val source = fixture(v1Only = true)
        val root = temp.newFolder("first-start-roster")
        val instance = engine()
        val job = added(instance.addStoppedChecked(source.torrent, root))
        val field = LocalTorrentEngine::class.java.getDeclaredField("checkedFirstStarts").apply { isAccessible = true }
        val reviews = field.get(instance) as Map<*, *>
        val review = requireNotNull(reviews[job.infoHash])
        val paths = review.javaClass.getDeclaredField("paths").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val reviewedPaths = paths.get(review) as MutableList<String>
        assertEquals(2, reviewedPaths.size)
        // Perturb only the retained review. Native metadata, the empty root
        // and the reserved set still match, so only ordered comparison can refuse.
        java.util.Collections.swap(reviewedPaths, 0, 1)
        val result = instance.resume(job.infoHash)
        assertEquals(LocalCommandOutcome.REFUSED, result.outcome)
        assertTrue(requireNotNull(result.status).stopped)
        assertTrue(result.status?.error.orEmpty().contains("file layout changed"))
    }

    @Test fun checkedTorrentFirstStartDownloadsAndHashesNormalBytes() {
        val fixture = fixture()
        val seeder = engine()
        val source = added(seeder.addStopped(fixture.torrent, fixture.root.parentFile))
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(source.infoHash).outcome)
        waitFor { seeder.status(source.infoHash)?.state == LocalTransferState.SEEDING }

        val destination = temp.newFolder("checked-normal-start")
        val leecher = engine()
        val checked = added(leecher.addStoppedChecked(fixture.torrent, destination,
            listOf(InetSocketAddress("127.0.0.1", seeder.listenPort()))))
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(checked.infoHash).outcome)
        requireFlushed(leecher, checked.infoHash)
        for ((name, bytes) in fixture.files) {
            assertArrayEquals(name, bytes,
                File(destination, "Chunks public fixture/$name").readBytes())
        }
    }

    /**
     * FOREIGN-PARTIAL-TORRENT-RECOVERY P0: a pre-existing exact-path payload whose
     * first half is valid and whose tail is absent (a short file left by another client or
     * an interrupted download) must be hash-verified and reused, never re-downloaded or
     * trusted by size. One corrupted piece inside the valid half must be re-fetched.
     */
    private class PartialFixture(val fixture: Fixture, val destination: File, val payload: File,
                                 val pieceSize: Int, val reusablePieces: Int, val corruptedPiece: Int)

    private fun partialExactPathFixture(name: String): PartialFixture {
        val fixture = fixture()
        val destination = temp.newFolder(name)
        val original = fixture.files.getValue("episode.bin")
        val pieceSize = 64 * 1024
        // The first half of episode.bin, whole pieces only, is already present.
        val keptPieces = original.size / pieceSize / 2
        val kept = original.copyOf(keptPieces * pieceSize)
        val corruptedPiece = keptPieces / 2
        for (i in 0 until 64) kept[corruptedPiece * pieceSize + 100 + i] = (kept[corruptedPiece * pieceSize + 100 + i] + 1).toByte()
        val payload = File(destination, "Chunks public fixture/episode.bin")
        assertTrue(payload.parentFile.mkdirs())
        payload.writeBytes(kept)
        return PartialFixture(fixture, destination, payload, pieceSize, keptPieces - 1, corruptedPiece)
    }

    private fun assertPartialReused(engine: LocalTorrentEngine, hash: String, partial: PartialFixture,
                                    seederPort: Int) {
        assertTrue(engine.connectPeer(hash, InetSocketAddress("127.0.0.1", seederPort)))
        requireFlushed(engine, hash)
        val original = partial.fixture.files.getValue("episode.bin")
        assertArrayEquals("Missing tail and the corrupted piece must be fetched; valid pieces kept",
            original, partial.payload.readBytes())
        assertArrayEquals(partial.fixture.files.getValue("extras/notes.txt"),
            File(partial.destination, "Chunks public fixture/extras/notes.txt").readBytes())
        val done = requireNotNull(engine.status(hash))
        val reusable = partial.reusablePieces.toLong() * partial.pieceSize
        val total = partial.fixture.files.values.sumOf { it.size.toLong() }
        waitFor { (engine.status(hash)?.payloadDownloadedBytes ?: 0L) > 0L }
        val downloaded = requireNotNull(engine.status(hash)).payloadDownloadedBytes
        assertTrue("Verified existing pieces must not be downloaded again: " +
            "downloaded=$downloaded total=$total reusable=$reusable",
            downloaded <= total - reusable + partial.pieceSize)
        assertEquals(1_000_000, done.progressPpm)
    }

    @Test fun checkedAddReusesVerifiedExistingPartialPayloadAndRefetchesOnlyMissingPieces() {
        val partial = partialExactPathFixture("partial-exact-path-in-session")
        val seeder = engine()
        val source = added(seeder.addStopped(partial.fixture.torrent, partial.fixture.root.parentFile))
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(source.infoHash).outcome)
        waitFor { seeder.status(source.infoHash)?.state == LocalTransferState.SEEDING }

        val receiver = engine()
        val checked = added(receiver.addStoppedChecked(partial.fixture.torrent, partial.destination))
        assertEquals("Add stopped must not download or claim progress by size", 0, checked.progressPpm)
        assertEquals(LocalCommandOutcome.VERIFIED, receiver.resume(checked.infoHash).outcome)
        assertPartialReused(receiver, checked.infoHash, partial, seeder.listenPort())
    }

    /**
     * WORK-QUEUE R3 "stopped after verification": a stopped checked Add over exact-path
     * existing data is hash-checked straight away and ends stopped, with the real seeder
     * offered as a peer the whole time. Nothing is downloaded or written; the later
     * ordinary Start still reuses the verified pieces and fetches only what is missing.
     */
    @Test fun stoppedCheckedAddVerifiesExistingPartialPayloadAndStaysStopped() {
        val partial = partialExactPathFixture("partial-exact-path-verify-stopped")
        val seeder = engine()
        val source = added(seeder.addStopped(partial.fixture.torrent, partial.fixture.root.parentFile))
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(source.infoHash).outcome)
        waitFor { seeder.status(source.infoHash)?.state == LocalTransferState.SEEDING }

        val receiver = engine()
        val checked = added(receiver.addStoppedChecked(partial.fixture.torrent, partial.destination,
            listOf(InetSocketAddress("127.0.0.1", seeder.listenPort()))))
        assertFalse("Not a payload Start before any check", checked.stopsAfterCheck)
        val before = partial.payload.readBytes()
        // Non-blocking: libtorrent checks and stops the job by itself.
        assertTrue(receiver.beginStoppedVerification(checked.infoHash.uppercase()))
        assertFalse("not a second concurrent verification", receiver.beginStoppedVerification(checked.infoHash))
        waitFor { receiver.status(checked.infoHash)?.let { it.stopped && !it.stopsAfterCheck &&
            it.state != LocalTransferState.CHECKING } == true }
        // Native STOP_WHEN_READY may already have cleared by the time another
        // Compose frame or worker asks. A completed automatic check is still
        // the same one-shot request, not permission to recheck again.
        assertFalse("a completed implicit verification must not be rearmed",
            receiver.beginStoppedVerification(checked.infoHash))
        val status = requireNotNull(receiver.status(checked.infoHash))
        assertTrue(status.toString(), status.stopped)
        assertFalse(status.toString(), status.stopsAfterCheck)
        val total = partial.fixture.files.values.sumOf { it.size.toLong() }
        val reusable = partial.reusablePieces.toLong() * partial.pieceSize
        assertEquals("Exactly the intact existing pieces are verified, not the corrupted one or the size",
            reusable, status.doneBytes)
        assertTrue(status.toString(), status.progressPpm in 1 until 1_000_000)
        assertTrue(total > reusable)
        Thread.sleep(1_500)
        val idle = requireNotNull(receiver.status(checked.infoHash))
        assertTrue("still stopped: $idle", idle.stopped)
        assertEquals("nothing downloaded while stopped", 0L, idle.payloadDownloadedBytes)
        assertArrayEquals("the check never writes payload", before, partial.payload.readBytes())

        assertEquals(LocalCommandOutcome.VERIFIED, receiver.resume(checked.infoHash).outcome)
        assertPartialReused(receiver, checked.infoHash, partial, seeder.listenPort())
    }

    @Test fun verifiedPieceDiagnosticReportsLibtorrentsHaveBitForTheExactJob() {
        val fixture = fixture()
        val seeder = engine()
        val seed = added(seeder.addStopped(fixture.torrent, fixture.root.parentFile))
        assertEquals(false, seeder.hasVerifiedPiece(seed.infoHash, 0))
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed.infoHash).outcome)
        waitFor { seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING }
        assertEquals(true, seeder.hasVerifiedPiece(seed.infoHash.uppercase(), 0))
        assertNull("out of range", seeder.hasVerifiedPiece(seed.infoHash, 1_000_000))
        assertNull("negative", seeder.hasVerifiedPiece(seed.infoHash, -1))
        assertNull("unknown job", seeder.hasVerifiedPiece("d".repeat(40), 0))
    }

    @Test fun stoppedVerificationRunsOnlyForReadableExistingDataInsideThePlace() {
        val fixture = fixture()
        val engine = engine()
        val empty = added(engine.addStoppedChecked(fixture.torrent, temp.newFolder("verify-empty")))
        assertFalse("An empty destination has nothing to verify",
            engine.beginStoppedVerification(empty.infoHash))
        assertTrue("and nothing changed", requireNotNull(engine.status(empty.infoHash)).stopped)
        assertTrue(engine.removeKeepingData(empty.infoHash))

        val other = TorrentBuilder().path(File(temp.newFolder("verify-symlink-source"), "Other").apply {
            mkdirs(); File(this, "a.bin").writeBytes(ByteArray(200_000).also { Random(7).nextBytes(it) })
        }).pieceSize(64 * 1024).generate().entry().bencode()
        val destination = temp.newFolder("verify-symlink")
        val job = added(engine.addStoppedChecked(other, destination))
        val outside = File(temp.newFolder("verify-outside"), "critical.bin")
            .apply { writeBytes(ByteArray(200_000)) }
        val payload = File(destination, "Other/a.bin")
        assertTrue(payload.parentFile.isDirectory || payload.parentFile.mkdirs())
        Files.createSymbolicLink(payload.toPath(), outside.toPath())
        assertFalse("A symlinked payload path is never read",
            engine.beginStoppedVerification(job.infoHash))
        val refused = engine.recheckStopped(job.infoHash)
        assertEquals(refused.toString(), LocalCommandOutcome.REFUSED, refused.outcome)
        assertTrue(requireNotNull(engine.status(job.infoHash)).stopped)
        assertFalse(engine.beginStoppedVerification("c".repeat(40)))
    }

    @Test fun restartedCheckedAddStillVerifiesExistingPartialPayloadInsteadOfTrustingInitialResume() {
        val partial = partialExactPathFixture("partial-exact-path-restart")
        val seeder = engine()
        val source = added(seeder.addStopped(partial.fixture.torrent, partial.fixture.root.parentFile))
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(source.infoHash).outcome)
        waitFor { seeder.status(source.infoHash)?.state == LocalTransferState.SEEDING }

        val state = temp.newFolder("partial-exact-path-state")
        val first = persistentEngine(state)
        val checked = added(first.addStoppedChecked(partial.fixture.torrent, partial.destination))
        // Process death right after Add: only the initial zero-piece resume snapshot exists.
        first.close()
        val restarted = persistentEngine(state)
        assertTrue(restarted.restoreProblems.isEmpty())
        val restored = requireNotNull(restarted.status(checked.infoHash))
        assertTrue(restored.stopped)
        assertEquals(LocalCommandOutcome.VERIFIED, restarted.resume(checked.infoHash).outcome)
        assertPartialReused(restarted, checked.infoHash, partial, seeder.listenPort())
    }

    @Test fun refusesDuplicatesInvalidMetadataAndUnchosenFolders() {
        val fixture = fixture()
        val engine = engine()
        val destination = temp.newFolder("dest")
        added(engine.addStopped(fixture.torrent, destination))
        assertTrue(engine.addStopped(fixture.torrent, destination) is LocalAddResult.Refused)
        assertTrue(engine.addStopped("not bencode".toByteArray(), destination) is LocalAddResult.Refused)
        assertTrue(engine.addStopped(fixture.torrent, File(destination, "missing")) is LocalAddResult.Refused)
        assertTrue(engine.addStopped(fixture.torrent, File("relative")) is LocalAddResult.Refused)
        assertEquals(1, engine.list().size)
    }

    @Test fun sessionOnlyRemovalKeepsPayloadBytes() {
        val fixture = fixture()
        val engine = engine()
        val status = added(engine.addStopped(fixture.torrent, fixture.root.parentFile))
        engine.resume(status.infoHash)
        waitFor { engine.status(status.infoHash)?.state == LocalTransferState.SEEDING }
        assertTrue(engine.removeKeepingData(status.infoHash.uppercase()))
        assertNull(engine.status(status.infoHash))
        assertFalse(engine.removeKeepingData(status.infoHash))
        Thread.sleep(500)
        for ((name, bytes) in fixture.files) assertArrayEquals(bytes, File(fixture.root, name).readBytes())
    }

    @Test fun sameHashReaddAfterKeepDataRequiresFreshGenerationAndCanDeleteExactFiles() {
        val source = fixture()
        val destination = source.root.parentFile
        val foreign = File(destination, "foreign-not-part-of-torrent.txt").apply {
            writeText("preserve unrelated file")
        }
        val instance = engine()
        val original = added(instance.addStopped(source.torrent, destination))
        val firstReview = original.nativeReviewToken
        assertTrue("First native generation must have a review token", firstReview.isNotBlank())
        assertTrue("Session-only Remove must be verified", instance.removeKeepingData(original.infoHash))
        assertNull(instance.status(original.infoHash))
        for ((name, bytes) in source.files) {
            assertArrayEquals(name, bytes, File(source.root, name).readBytes())
        }

        // New Add of the same exact torrent is a distinct native handle, even
        // though the same files remain at the originally authorized path.
        val readded = added(instance.addStopped(source.torrent, destination))
        assertEquals(original.infoHash, readded.infoHash)
        assertNotEquals("A new session must mint a fresh native review generation",
            firstReview, readded.nativeReviewToken)
        val stale = instance.removeWithDataIfMatching(
            readded.infoHash, readded.name, readded.savePath, firstReview)
        assertEquals(LocalDeleteDataDispatch.REFUSED, stale.dispatch)
        assertEquals(LocalDeleteDataReadback.UNAVAILABLE, stale.payloadReadback())
        assertNotNull("Old Remove authorization must not touch the new session",
            instance.status(readded.infoHash))
        for ((name, bytes) in source.files) {
            assertArrayEquals(name, bytes, File(source.root, name).readBytes())
        }

        // The new user's deliberate review may Remove-and-data. It includes
        // exact pre-existing files and cannot authorize deleting a sibling.
        val latest = requireNotNull(instance.status(readded.infoHash))
        val approved = instance.removeWithDataIfMatching(latest.infoHash,
            latest.name, latest.savePath, latest.nativeReviewToken)
        assertEquals(LocalDeleteDataDispatch.REQUESTED, approved.dispatch)
        assertNull(instance.status(readded.infoHash))
        val deadline = System.nanoTime() + 30_000_000_000L
        var readback = approved.payloadReadback()
        while (readback == LocalDeleteDataReadback.UNAVAILABLE &&
            System.nanoTime() < deadline) {
            Thread.sleep(100)
            readback = approved.payloadReadback()
        }
        assertEquals("Native completion=" + approved.nativeDeletionResult() +
            ", observed alerts=" + instance.nativeDeletionAlertCounts(),
            LocalDeleteDataReadback.ABSENT, readback)
        for (name in source.files.keys) assertFalse(File(source.root, name).exists())
        assertEquals("preserve unrelated file", foreign.readText())
    }

    @Test fun userAuthorizedDeleteWithForeignDirectoryCanaryReportsNativeFailureEvenWhenBytesGone() {
        val source = fixture()
        val destination = source.root.parentFile
        val unrelated = File(source.root, "unrelated.txt").apply { writeText("keep me") }
        val rootSibling = File(destination, "another-file.txt").apply { writeText("keep root sibling") }
        val instance = engine()
        // Payload existed BEFORE Chunks added the torrent. No creator proof is required.
        val status = added(instance.addStopped(source.torrent, destination))
        assertArrayEquals(source.files.getValue("episode.bin"), File(source.root, "episode.bin").readBytes())
        val stale = instance.removeWithDataIfMatching(status.infoHash, status.name,
            status.savePath, "not-this-generation")
        assertEquals(LocalDeleteDataDispatch.REFUSED, stale.dispatch)
        assertEquals(LocalDeleteDataReadback.UNAVAILABLE, stale.payloadReadback())
        assertTrue(File(source.root, "episode.bin").exists())
        val actual = requireNotNull(instance.status(status.infoHash))
        val receipt = instance.removeWithDataIfMatching(
            status.infoHash, actual.name, actual.savePath, actual.nativeReviewToken)
        assertEquals(LocalDeleteDataDispatch.REQUESTED, receipt.dispatch)
        assertNull(instance.status(status.infoHash))
        assertEquals(source.files.size, receipt.targets.size)
        val deadline = System.nanoTime() + 30_000_000_000L
        var readback = receipt.payloadReadback()
        while (readback == LocalDeleteDataReadback.UNAVAILABLE &&
            System.nanoTime() < deadline) {
            Thread.sleep(100)
            readback = receipt.payloadReadback()
        }
        assertEquals("Native alert=" + receipt.nativeDeletionResult() +
            ", observed/unmatched alerts=" + instance.nativeDeletionAlertCounts() +
            ", exact surviving files=" + receipt.targets.count { it.exists() },
            LocalDeleteDataReadback.NATIVE_FAILED, readback)
        // libtorrent may remove exact files yet report a native error when the
        // containing directory still holds a foreign file. Never claim success.
        for (name in source.files.keys) assertFalse(File(source.root, name).exists())
        assertEquals("keep me", unrelated.readText())
        assertEquals("keep root sibling", rootSibling.readText())
    }

    @Test fun restartingOneManagerDeliversEachDeleteAlertExactlyOnce() {
        val source = fixture()
        val instance = engine()
        val tokens = mutableSetOf<String>()
        repeat(3) { index ->
            if (index > 0) {
                for ((name, bytes) in source.files) File(source.root, name).apply { parentFile.mkdirs() }.writeBytes(bytes)
                instance.start()
            }
            instance.start()
            val row = added(instance.addStopped(source.torrent, source.root.parentFile))
            assertTrue(tokens.add(row.nativeReviewToken))
            for (old in tokens - row.nativeReviewToken)
                assertEquals(LocalDeleteDataDispatch.REFUSED, instance.removeWithDataIfMatching(
                    row.infoHash, row.name, row.savePath, old).dispatch)
            val receipt = instance.removeWithDataIfMatching(row.infoHash, row.name, row.savePath, row.nativeReviewToken)
            assertEquals(LocalDeleteDataDispatch.REQUESTED, receipt.dispatch)
            val end = System.nanoTime() + 15_000_000_000L
            while (receipt.payloadReadback() == LocalDeleteDataReadback.UNAVAILABLE && System.nanoTime() < end)
                Thread.sleep(40)
            assertEquals(LocalDeleteDataReadback.ABSENT, receipt.payloadReadback())
            instance.close()
            assertEquals(index + 1 to 0, instance.nativeDeletionAlertCounts())
        }
    }

    @Test fun userAuthorizedDeleteCompletesWithNativeSuccessAndExactFileAbsence() {
        val source = fixture()
        val destination = source.root.parentFile
        val unrelatedSibling = File(destination, "unrelated-sibling.txt").apply {
            writeText("keep sibling")
        }
        val instance = engine()
        val added = added(instance.addStopped(source.torrent, destination))
        val current = requireNotNull(instance.status(added.infoHash))
        val receipt = instance.removeWithDataIfMatching(
            current.infoHash, current.name, current.savePath, current.nativeReviewToken)
        assertEquals(LocalDeleteDataDispatch.REQUESTED, receipt.dispatch)
        val deadline = System.nanoTime() + 30_000_000_000L
        var observed = receipt.payloadReadback()
        while (observed == LocalDeleteDataReadback.UNAVAILABLE && System.nanoTime() < deadline) {
            Thread.sleep(100)
            observed = receipt.payloadReadback()
        }
        assertEquals("Native alert=" + receipt.nativeDeletionResult() +
            ", observed/unmatched alerts=" + instance.nativeDeletionAlertCounts() +
            ", exact surviving files=" + receipt.targets.count { it.exists() },
            LocalDeleteDataReadback.ABSENT, observed)
        for (name in source.files.keys) assertFalse(File(source.root, name).exists())
        assertEquals("keep sibling", unrelatedSibling.readText())
    }

    @Test fun deleteReceiptRequiresNativeConfirmationEvenWhenPathsAreAlreadyAbsent() {
        val empty = temp.newFile("already-gone.txt")
        assertTrue(empty.delete())
        val native = kotlinx.coroutines.CompletableDeferred<Boolean?>()
        val receipt = LocalDeleteDataReceipt(LocalDeleteDataDispatch.REQUESTED,
            listOf(empty), nativeCompletion = native)
        assertEquals(LocalDeleteDataReadback.UNAVAILABLE, receipt.payloadReadback())
        native.complete(false)
        assertEquals(LocalDeleteDataReadback.NATIVE_FAILED, receipt.payloadReadback())
        val successful = receipt.copy(nativeCompletion = kotlinx.coroutines.CompletableDeferred<Boolean?>(true))
        assertEquals(LocalDeleteDataReadback.ABSENT, successful.payloadReadback())
        empty.writeText("still here")
        assertEquals(LocalDeleteDataReadback.STILL_PRESENT, successful.payloadReadback())
    }

    @Test fun aTimedOutDeletionWaitDoesNotRetireTheNativeReceipt() = kotlinx.coroutines.runBlocking {
        val target = temp.newFile("later-delete.txt")
        val native = kotlinx.coroutines.CompletableDeferred<Boolean?>()
        val receipt = LocalDeleteDataReceipt(LocalDeleteDataDispatch.REQUESTED, listOf(target), nativeCompletion = native)
        assertEquals(LocalDeleteDataReadback.UNAVAILABLE, receipt.awaitReadback(1))
        assertFalse(native.isCompleted)
        assertTrue(target.delete())
        native.complete(true)
        assertEquals(LocalDeleteDataReadback.ABSENT, receipt.awaitReadback(1_000))
    }

    @Test fun deleteDataRefusesInvalidReviewedIdentityWithoutMutatingPayload() {
        val source = fixture()
        val instance = engine()
        val added = added(instance.addStopped(source.torrent, source.root.parentFile))
        val result = instance.removeWithDataIfMatching(
            added.infoHash, added.name, added.savePath, "expired-review")
        assertEquals(LocalDeleteDataDispatch.REFUSED, result.dispatch)
        assertNotNull(instance.status(added.infoHash))
        for ((name, bytes) in source.files) assertArrayEquals(bytes, File(source.root, name).readBytes())
    }

    @Test fun rejectsMalformedIdentities() {
        val engine = engine()
        try {
            engine.status("../../etc")
            fail("expected refusal")
        } catch (_: IllegalArgumentException) { }
        assertNull(engine.status("a".repeat(40)))
    }

    private fun persistentEngine(state: File) = LocalTorrentEngine(LocalEngineConfig(
        listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true, stateDirectory = state
    )).also { it.start(); engines += it }

    @Test fun lostResumeDirectoryDuringAddIsObservableWithoutDeletingPayload() {
        val fixture = fixture()
        val state = temp.newFolder("state-disappears-on-add")
        val moved = File(temp.root, "state-preserved-on-add")
        val instance = persistentEngine(state)
        // Simulate access loss AFTER startup preflight, but BEFORE the initial
        // app-private resume write. This must not become a false successful Add.
        assertTrue(state.renameTo(moved))
        state.writeText("temporary inaccessible state placeholder")
        val destination = temp.newFolder("lost-resume-destination")
        assertTrue(instance.addStopped(fixture.torrent, destination) is LocalAddResult.Refused)
        assertTrue(instance.list().isEmpty())
        assertEquals("temporary inaccessible state placeholder", state.readText())
        assertTrue(state.delete())
        assertTrue(moved.renameTo(state))
        val collision = blockInitialResume(state, fixture.torrent)
        try {
            instance.addStopped(fixture.torrent, destination)
            fail("Add without durable resume state must not be reported successful")
        } catch (_: java.io.IOException) {
            // A native handle may already have been registered. The caller
            // correctly treats this exception as uncertain and refreshes inventory.
        }
        val observed = instance.list().single()
        assertTrue("A partial Add must remain inspectable, not disappear", observed.stopped)
        assertEquals(destination.absolutePath, observed.savePath)
        assertEquals("preserve this record", collision.readText())
        // Retire only the test's blocker before the explicitly confirmed session-only Remove.
        assertTrue(collision.delete())
        assertTrue(instance.removeKeepingData(observed.infoHash))
        assertTrue(instance.list().isEmpty())
        for ((name, bytes) in fixture.files)
            assertArrayEquals(bytes, File(fixture.root, name).readBytes())
    }

    @Test fun exactStoppedJobCanPersistCrashRecoveryWithoutSavingEveryTorrent() {
        val fixture = fixture()
        val state = temp.newFolder("exact-stop-state")
        val destination = temp.newFolder("exact-stop-payload")
        val instance = persistentEngine(state)
        val hash = added(instance.addStopped(fixture.torrent, destination)).infoHash
        assertFalse("An unrelated hash cannot receive a checkpoint receipt",
            instance.saveResumeDataFor("f".repeat(40), timeoutMs = 0))
        assertEquals(LocalCommandOutcome.VERIFIED, instance.resume(hash).outcome)
        assertEquals(LocalCommandOutcome.VERIFIED, instance.pause(hash).outcome)
        assertTrue("Stop requires an exact native callback and persisted resume state",
            instance.saveResumeDataFor(hash, timeoutMs = 5_000))
        assertTrue("The checkpoint must be independently present in the store",
            verifiedSavedResumeEvent(state, hash))
        assertTrue(instance.removeKeepingData(hash))
        assertFalse("A removed native generation cannot be saved",
            instance.saveResumeDataFor(hash, timeoutMs = 0))
        for ((name, bytes) in fixture.files)
            assertArrayEquals(bytes, File(fixture.root, name).readBytes())
    }

    @Test fun completedTransferSurvivesRestartAndReturnsStopped() {
        val fixture = fixture()
        val seeder = engine()
        val seed = added(seeder.addStopped(fixture.torrent, fixture.root.parentFile))
        seeder.resume(seed.infoHash)
        waitFor { seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING }

        val state = temp.newFolder("engine-state")
        val destination = temp.newFolder("persistent destination")
        val first = persistentEngine(state)
        val leech = added(first.addStopped(fixture.torrent, destination,
            listOf(InetSocketAddress("127.0.0.1", seeder.listenPort()))))
        assertTrue("Completed transfer must persist a validated immutable snapshot",
            verifiedSavedResumeEvent(state, leech.infoHash))
        first.resume(leech.infoHash)
        waitFor { first.status(leech.infoHash)?.progressPpm == 1_000_000 }
        requireFlushed(first, leech.infoHash)
        assertEquals(1, first.saveResumeData())
        first.close()

        val second = persistentEngine(state)
        assertTrue(second.restoreProblems.isEmpty())
        assertTrue("An intact payload is trusted without a full re-hash", second.restoredPayloadRechecks.isEmpty())
        val restored = requireNotNull(second.status(leech.infoHash))
        assertTrue("Restored transfers must not start on their own", restored.stopped)
        assertEquals(destination.absolutePath, restored.savePath)
        waitFor { second.status(leech.infoHash)?.progressPpm == 1_000_000 }
        for ((name, bytes) in fixture.files)
            assertArrayEquals(bytes, File(destination, "Chunks public fixture/$name").readBytes())

        assertTrue(second.removeKeepingData(leech.infoHash))
        assertFalse(File(state, leech.infoHash + ".resume").exists())
        assertTrue(File(destination, "Chunks public fixture/episode.bin").isFile)
    }

    /**
     * Payload damaged while the app was not running (a file manager or
     * interrupted copy truncated one file) must never restore as a complete,
     * verified job: libtorrent's fastresume size check must reject the saved
     * piece bitfield so progress reflects only bytes still on disk, and a
     * later Start re-fetches exactly what is missing. The untouched sibling
     * file is never rewritten.
     */
    @Test fun completedJobWithPayloadDamagedWhileStoppedNeverRestoresAsComplete() {
        val fixture = fixture()
        val seeder = engine()
        val seed = added(seeder.addStopped(fixture.torrent, fixture.root.parentFile))
        seeder.resume(seed.infoHash)
        waitFor { seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING }

        val state = temp.newFolder("damaged-state")
        val destination = temp.newFolder("damaged destination")
        val first = persistentEngine(state)
        val leech = added(first.addStoppedChecked(fixture.torrent, destination)).infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, first.resume(leech).outcome)
        assertTrue(first.connectPeer(leech, InetSocketAddress("127.0.0.1", seeder.listenPort())))
        requireFlushed(first, leech)
        assertEquals(LocalCommandOutcome.VERIFIED, first.pause(leech).outcome)
        assertTrue(first.saveResumeDataFor(leech))
        first.close()
        engines -= first

        val episode = File(destination, "Chunks public fixture/episode.bin")
        val notes = File(destination, "Chunks public fixture/extras/notes.txt")
        val notesModified = notes.lastModified()
        java.io.RandomAccessFile(episode, "rw").use { it.setLength(episode.length() / 2) }

        val second = persistentEngine(state)
        assertTrue(second.restoreProblems.isEmpty())
        assertTrue("The short file must trigger libtorrent's own stopped recheck",
            leech in second.restoredPayloadRechecks)
        waitFor { second.status(leech)?.let { it.state != LocalTransferState.CHECKING && it.stopped } == true }
        val restored = requireNotNull(second.status(leech))
        assertTrue("Restored transfers must not start on their own", restored.stopped)
        assertFalse(restored.stopsAfterCheck)
        Thread.sleep(1_000)
        assertEquals("The recheck reads only; no payload traffic while stopped",
            restored.payloadDownloadedBytes, requireNotNull(second.status(leech)).payloadDownloadedBytes)
        assertTrue("A truncated payload must not restore as complete: $restored",
            restored.progressPpm < 1_000_000)
        assertTrue("Progress may only count bytes still on disk: $restored",
            restored.doneBytes <= episode.length() + notes.length())
        assertEquals(notesModified, notes.lastModified())

        assertEquals(LocalCommandOutcome.VERIFIED, second.resume(leech).outcome)
        assertTrue(second.connectPeer(leech, InetSocketAddress("127.0.0.1", seeder.listenPort())))
        requireFlushed(second, leech)
        for ((name, bytes) in fixture.files)
            assertArrayEquals(bytes, File(destination, "Chunks public fixture/$name").readBytes())
    }

    /**
     * The same damage while Chunks keeps running: a stopped, complete job
     * whose file another app truncated must not resume as a complete seed
     * serving a short file. Start re-hashes what is really on disk first and
     * then downloads only the missing pieces to the exact source bytes.
     */
    @Test fun startAfterPayloadTruncatedWhileStoppedRehashesAndRefetchesMissingPieces() {
        val fixture = fixture()
        // A full-suite failure can occur at several distinct 60-second
        // libtorrent waits. Identify the exact step without changing timeouts
        // or adding retries; all fixture paths and peer details stay private.
        fun awaitStage(stage: String, condition: () -> Boolean) {
            try { waitFor(condition = condition) }
            catch (timeout: AssertionError) {
                throw AssertionError("Truncated-payload fixture timed out at $stage", timeout)
            }
        }
        // The seeder is paused and resumed below, which closes the loopback
        // connection. libtorrent then withholds a reconnect to that peer for
        // min_reconnect_time (default 60 s) unless the close happened in the
        // session's first second (last_connected == 0 means "never"), and
        // connect_peer only re-adds the peer to that list. That was the
        // intermittent repaired-download-flush timeout (reproduced locally:
        // zero peers for the whole 60 s wait). Shorten only that backoff.
        val seeder = engine(minReconnectSeconds = 1)
        val seed = added(seeder.addStopped(fixture.torrent, fixture.root.parentFile))
        seeder.resume(seed.infoHash)
        awaitStage("initial-seeder-ready") {
            seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING
        }

        val destination = temp.newFolder("truncated while running")
        val local = engine(minReconnectSeconds = 1)
        val leech = added(local.addStoppedChecked(fixture.torrent, destination)).infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, local.resume(leech).outcome)
        assertTrue(local.connectPeer(leech, InetSocketAddress("127.0.0.1", seeder.listenPort())))
        try { requireFlushed(local, leech) }
        catch (timeout: AssertionError) {
            throw AssertionError("Truncated-payload fixture timed out at first-download-flush", timeout)
        }
        assertEquals(LocalCommandOutcome.VERIFIED, local.pause(leech).outcome)
        // Keep the already-connected, very fast loopback seeder stopped until
        // the damaged download has completed its forced recheck. Otherwise the
        // missing ~900 KiB can arrive before the 100 ms status poll observes
        // DOWNLOADING, making a successful repair indistinguishable from a
        // timeout. This also proves the check itself cannot fabricate pieces.
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.pause(seed.infoHash).outcome)
        assertTrue(requireNotNull(seeder.status(seed.infoHash)).stopped)

        val episode = File(destination, "Chunks public fixture/episode.bin")
        java.io.RandomAccessFile(episode, "rw").use { it.setLength(episode.length() / 3) }
        val before = requireNotNull(local.status(leech)).payloadDownloadedBytes

        assertEquals(LocalCommandOutcome.VERIFIED, local.resume(leech).outcome)
        assertTrue("Start must re-hash the shortened payload first", leech in local.startPayloadRechecks)
        // The asynchronous check must report missing pieces while no peer can
        // supply them. Any unexpected SEEDING/CHECKING timeout is a genuine
        // engine-recheck failure, not a race with instant loopback completion.
        try {
            waitFor { local.status(leech)?.state == LocalTransferState.DOWNLOADING }
        } catch (timeout: AssertionError) {
            val observed = local.status(leech)
            throw AssertionError(
                "Damaged payload did not settle as partial with seeder stopped: " +
                    "state=${observed?.state}, stopped=${observed?.stopped}, " +
                    "progressPpm=${observed?.progressPpm}, " +
                    "recheckRecorded=${leech in local.startPayloadRechecks}",
                timeout
            )
        }
        val rechecked = requireNotNull(local.status(leech))
        assertTrue("Only bytes still on disk count: $rechecked",
            rechecked.doneBytes <= episode.length() + fixture.files.getValue("extras/notes.txt").size)
        // Only now supply the missing pieces. Retain the original independent
        // exact-byte flush/readback and bounded downloaded-byte assertions.
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed.infoHash).outcome)
        awaitStage("resumed-seeder-ready") {
            seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING
        }
        assertTrue(local.connectPeer(leech, InetSocketAddress("127.0.0.1", seeder.listenPort())))
        // #2114: libtorrent keeps the peer entry of the seeder from when this
        // job was complete but not as a connect candidate, and Start after a
        // damaged payload used to leave it that way (load-dependent: it depends
        // on whether libtorrent's connect pass ran while the job still counted
        // as finished). Start now drops stale peer entries; no re-offer needed.
        try { waitFor { local.status(leech)?.progressPpm == 1_000_000 } }
        catch (timeout: AssertionError) {
            val leeched = local.status(leech)
            throw AssertionError("Truncated-payload fixture timed out at repaired-download-complete: " +
                "leech state=${leeched?.state} progressPpm=${leeched?.progressPpm} peers=${leeched?.peers} " +
                "seeder peers=${seeder.status(seed.infoHash)?.peers} " +
                "leech native=[${local.nativePeerDiagnostics(leech)}]", timeout)
        }
        try { requireFlushed(local, leech) }
        catch (timeout: AssertionError) {
            // Report what the leecher and seeder saw, so a recurrence shows
            // whether the peer never reconnected or pieces stalled.
            val leeched = local.status(leech)
            val seeding = seeder.status(seed.infoHash)
            throw AssertionError("Truncated-payload fixture timed out at repaired-download-flush: " +
                "leech state=${leeched?.state} progressPpm=${leeched?.progressPpm} peers=${leeched?.peers} " +
                "seeder state=${seeding?.state} peers=${seeding?.peers}", timeout)
        }
        for ((name, bytes) in fixture.files)
            assertArrayEquals(bytes, File(destination, "Chunks public fixture/$name").readBytes())
        // All-time counters lag the stats tick; a later sample can only grow.
        Thread.sleep(3_000)
        val fetched = requireNotNull(local.status(leech)).payloadDownloadedBytes - before
        assertTrue("Only the truncated remainder is fetched again: $fetched",
            fetched in 1..(fixture.files.getValue("episode.bin").size * 2L / 3 + 2L * 64 * 1024))
    }

    /**
     * A tracker-backed download stopped part-way keeps its verified pieces
     * across an engine restart, comes back stopped and silent, and after an
     * explicit Start finishes from where it was rather than starting over.
     * The leecher only learns the (throttled) seeder from the tracker.
     */
    @Test fun interruptedTrackerDownloadKeepsPiecesAcrossRestartAndFinishesAfterStart() {
        LoopbackTracker().use { tracker ->
            val parent = temp.newFolder("interrupted-seed")
            val root = File(parent, "Interrupted fixture").apply { mkdirs() }
            val payload = ByteArray(1_600_000).also { Random(11).nextBytes(it) }
            File(root, "payload.bin").writeBytes(payload)
            val pieceSize = 32 * 1024
            val torrent = TorrentBuilder().path(root).pieceSize(pieceSize)
                .addTracker(tracker.announceUrl).generate().entry().bencode()

            val seeder = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
                allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true)).also { it.start(); engines += it }
            seeder.setRateLimits(LocalRateLimits(uploadBytesPerSecond = 128 * 1024))
            val seed = added(seeder.addStopped(torrent, parent))
            assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed.infoHash).outcome)
            waitFor { seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING }
            waitFor(20_000) { tracker.announces.get() >= 1 }

            val state = temp.newFolder("interrupted-state")
            val destination = temp.newFolder("interrupted-destination")
            val first = persistentEngine(state)
            val hash = added(first.addStopped(torrent, destination)).infoHash
            assertEquals(LocalCommandOutcome.VERIFIED, first.resume(hash).outcome)
            waitFor(60_000) { (first.status(hash)?.doneBytes ?: 0) >= 640_000 }
            val stop = first.pause(hash)
            assertEquals(LocalCommandOutcome.VERIFIED, stop.outcome)
            val interruptedAt = stop.status!!.doneBytes
            assertTrue("interrupted at $interruptedAt", interruptedAt < payload.size)
            assertTrue(first.saveResumeData() >= 1)
            first.close()

            val second = persistentEngine(state)
            assertTrue(second.restoreProblems.isEmpty())
            waitFor { second.status(hash)?.state !in setOf(LocalTransferState.CHECKING, null) }
            val restored = requireNotNull(second.status(hash))
            assertTrue("Restored transfers must not start on their own", restored.stopped)
            // doneBytes at pause also counts blocks of partial pieces that may not
            // have been flushed before the resume data was written; those few
            // in-flight pieces can be lost, every verified piece must not be.
            assertTrue("restored ${restored.doneBytes} lost more than in-flight pieces of $interruptedAt",
                restored.doneBytes >= interruptedAt - 8L * pieceSize)
            // The byte counters are all-time totals carried in the resume file.
            Thread.sleep(1_500)
            val idle = requireNotNull(second.status(hash))
            assertTrue(idle.stopped)
            assertEquals("A stopped restored transfer downloads nothing",
                restored.payloadDownloadedBytes, idle.payloadDownloadedBytes)
            assertEquals(restored.doneBytes, idle.doneBytes)

            seeder.setRateLimits(LocalRateLimits())
            assertEquals(LocalCommandOutcome.VERIFIED, second.resume(hash).outcome)
            requireFlushed(second, hash)
            assertArrayEquals(payload, File(destination, "Interrupted fixture/payload.bin").readBytes())
            // Only the missing remainder (plus a few in-flight pieces) crosses the wire again.
            // All-time counters lag the stats tick; a later sample can only grow.
            Thread.sleep(3_000)
            val fetchedAgain = requireNotNull(second.status(hash)).payloadDownloadedBytes - idle.payloadDownloadedBytes
            assertTrue("re-downloaded $fetchedAgain after restoring ${restored.doneBytes}",
                fetchedAgain <= payload.size - restored.doneBytes + 8L * pieceSize)
        }
    }

    @Test fun inaccessibleStatePathCannotStartNativeSessionAndMayBeRetriedSafely() {
        val state = File(temp.root, "state-path-is-a-file").apply {
            writeText("existing state sentinel")
        }
        val instance = LocalTorrentEngine(LocalEngineConfig(
            listenInterfaces = "127.0.0.1:0", stateDirectory = state
        ))
        engines += instance
        try {
            instance.start()
            fail("An invalid state directory must refuse startup")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("unavailable"))
        }
        assertEquals("existing state sentinel", state.readText())
        assertTrue(state.delete())
        assertTrue(state.mkdirs())
        // The failed attempt must not have started JNI or marked the engine
        // active. A retry on the SAME instance must now start normally.
        instance.start()
        assertTrue(instance.list().isEmpty())
        assertTrue(instance.restoreProblems.isEmpty())
    }

    @Test fun unusableResumeFilesAreReportedAndLeftUntouched() {
        val fixture = fixture()
        val state = temp.newFolder("engine-state")
        val good = persistentEngine(state)
        val status = added(good.addStopped(fixture.torrent, temp.newFolder("d")))
        good.close()
        // A cryptographically valid source resume EVENT copied under a foreign
        // identity must be detected via the bound key and never adopted.
        val source = File(state, status.infoHash + ".resume-event.000000000001")
        assertTrue("Legitimate immutable generation must exist first", source.isFile)
        val wrongKey = "c".repeat(40)
        val wrongName = File(state, "$wrongKey.resume-event.000000000001")
        source.copyTo(wrongName)
        val garbage = File(state, "d".repeat(40) + ".resume").apply { writeText("not bencode") }
        File(state, "notes.txt").writeText("ignored")

        val restarted = persistentEngine(state)
        assertEquals(listOf(status.infoHash), restarted.list().map { it.infoHash })
        assertEquals(setOf("$wrongKey.resume-event (unsafe/incomplete history)", garbage.name),
            restarted.restoreProblems.toSet())
        assertTrue(wrongName.isFile && garbage.isFile)
        assertEquals("not bencode", garbage.readText())
    }

    @Test fun mappedResumeIsRetainedWithoutRegisteringItsNativeHandle() {
        val state = temp.newFolder("mapped-resume-state")
        val place = temp.newFolder("mapped-resume-place")
        val payload = ByteArray(48_777) { (it * 31).toByte() }
        val original = File(place, "original.bin").apply { writeBytes(payload) }
        val renamed = File(place, "renamed.bin")
        val definition = TorrentBuilder().path(original).pieceSize(16 * 1024)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val first = persistentEngine(state)
        val mapped = added(first.addStopped(definition, place))
        val ordinary = added(first.addStopped(fixture(v1Only = true).torrent, temp.newFolder("ordinary-place")))
        first.close()

        val mappedResume = LocalResumeEventStore.open(state, state.listFiles().orEmpty().toList()).use { store ->
            val error = error_code()
            val raw = requireNotNull(libtorrent.read_resume_data_ex(
                Vectors.bytes2byte_vector(requireNotNull(store.current(mapped.infoHash))), error))
            assertEquals(0, error.value())
            raw.set_renamed_files(int_string_map().apply { put(0, renamed.name) })
            Vectors.byte_vector2bytes(libtorrent.write_resume_data_buf_ex(raw)).also {
                store.save(mapped.infoHash, it)
            }
        }
        Files.move(original.toPath(), renamed.toPath())
        val unrelated = ByteArray(payload.size) { 77 }
        original.writeBytes(unrelated)

        val restarted = persistentEngine(state)
        assertEquals(listOf(ordinary.infoHash), restarted.completeIdentityInventory())
        assertEquals(listOf(ordinary.savePath), restarted.completePolicyInventory()?.map { it.savePath })
        assertEquals(listOf(ordinary.savePath), restarted.completeSavePathInventory())
        assertTrue(requireNotNull(restarted.status(ordinary.infoHash)).stopped)
        assertEquals(listOf("${mapped.infoHash}.resume-event (native file layout is unsupported)"),
            restarted.restoreProblems)
        assertEquals(LocalDeleteDataDispatch.NOT_FOUND, restarted.removeWithDataIfMatching(
            mapped.infoHash, mapped.name, mapped.savePath, mapped.nativeReviewToken).dispatch)
        assertTrue(restarted.addStoppedChecked(definition, place) is LocalAddResult.Refused)
        restarted.close()

        LocalResumeEventStore.open(state, state.listFiles().orEmpty().toList()).use { store ->
            assertArrayEquals(mappedResume, store.current(mapped.infoHash))
        }
        assertArrayEquals(unrelated, original.readBytes())
        assertArrayEquals(payload, renamed.readBytes())
    }

    private fun conflictingFixture(): Fixture {
        val root = File(temp.newFolder("other-seed"), "Chunks public fixture")
            .apply { mkdirs() }
        val files = linkedMapOf(
            "episode.bin" to ByteArray(1_300_000).also { Random(873).nextBytes(it) },
            "extras/notes.txt" to "This different content yields another infohash".toByteArray()
        )
        for ((name, bytes) in files) {
            File(root, name).apply { parentFile.mkdirs() }.writeBytes(bytes)
        }
        return Fixture(root,
            TorrentBuilder().path(root).pieceSize(64 * 1024).generate().entry().bencode(),
            files)
    }

    @Test fun metadataReadyMagnetCannotAutoStartOverStoppedCheckedJobReservation() {
        val firstFixture = fixture()
        val other = conflictingFixture()
        val seeder = engine()
        val seeded = added(seeder.addStopped(other.torrent, other.root.parentFile))
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seeded.infoHash).outcome)
        waitFor { seeder.status(seeded.infoHash)?.state == LocalTransferState.SEEDING }

        val target = engine()
        val destination = temp.newFolder("checked-versus-magnet")
        val existing = added(target.addStoppedChecked(firstFixture.torrent, destination))
        assertTrue(existing.stopped)
        assertFalse("The first job must have no backing bytes yet",
            File(destination, "Chunks public fixture/episode.bin").exists())
        val magnet = "magnet:?xt=urn:btih:" + seeded.infoHash
        assertTrue(target.addMagnet(magnet, destination,
            listOf(InetSocketAddress("127.0.0.1", seeder.listenPort())),
            autoStartAfterMetadata = true) is LocalAddResult.FetchingMetadata)
        waitFor {
            target.status(seeded.infoHash)?.let { it.metadataKnown && it.stopped } == true
        }
        val blocked = requireNotNull(target.status(seeded.infoHash))
        assertTrue("Collision refusal cannot unset upload-only", blocked.uploadOnly)
        assertTrue("The second job must disclose the reservation collision",
            blocked.error.orEmpty().contains("reserves"))
        assertEquals(0L, blocked.payloadDownloadedBytes)
        Thread.sleep(500)
        assertFalse("No torrent may create competing backing bytes",
            File(destination, "Chunks public fixture/episode.bin").exists())
        assertFalse(File(destination, "Chunks public fixture/extras/notes.txt").exists())

        // The checked job's native Remove is asynchronous, so its tombstone
        // must continue to prohibit the second handle from starting.
        assertTrue(target.removeKeepingData(existing.infoHash))
        assertEquals(LocalCommandOutcome.REFUSED, target.resume(seeded.infoHash).outcome)
        assertFalse(File(destination, "Chunks public fixture/episode.bin").exists())
    }

    @Test fun metadataReadyStoppedMagnetReservesEmptyPathsBeforeAnotherCheckedAdd() {
        val firstFixture = fixture()
        val other = conflictingFixture()
        val seeder = engine()
        val seeded = added(seeder.addStopped(firstFixture.torrent, firstFixture.root.parentFile))
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seeded.infoHash).outcome)
        waitFor { seeder.status(seeded.infoHash)?.state == LocalTransferState.SEEDING }

        val target = engine()
        val destination = temp.newFolder("magnet-versus-checked")
        assertTrue(target.addMagnet("magnet:?xt=urn:btih:" + seeded.infoHash,
            destination, listOf(InetSocketAddress("127.0.0.1", seeder.listenPort())))
            is LocalAddResult.FetchingMetadata)
        waitFor {
            target.status(seeded.infoHash)?.let { it.metadataKnown && it.stopped } == true
        }
        assertTrue(requireNotNull(target.status(seeded.infoHash)).uploadOnly)
        val refused = target.addStoppedChecked(other.torrent, destination)
        assertTrue("Metadata should reserve missing paths before checked Add: $refused",
            refused is LocalAddResult.Refused)
        assertTrue((refused as LocalAddResult.Refused).reason.contains("reserves"))
        assertEquals(1, target.list().size)
        assertFalse(File(destination, "Chunks public fixture/episode.bin").exists())

        // The same magnet's explicit later Start is allowed to revalidate its
        // *exact* reservation instead of treating itself as a foreign writer.
        assertEquals(LocalCommandOutcome.VERIFIED, target.resume(seeded.infoHash).outcome)
        requireFlushed(target, seeded.infoHash)
        for ((name, bytes) in firstFixture.files) {
            assertArrayEquals(name, bytes,
                File(destination, "Chunks public fixture/$name").readBytes())
        }
    }

    @Test fun magnetFetchesOnlyMetadataFromAPeerThenStopsUntilStarted() {
        val fixture = fixture()
        val seeder = engine()
        val seed = added(seeder.addStopped(fixture.torrent, fixture.root.parentFile))
        seeder.resume(seed.infoHash)
        waitFor { seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING }

        val destination = temp.newFolder("magnet destination")
        val leecher = engine()
        val magnet = "magnet:?xt=urn:btih:${seed.infoHash.uppercase()}&dn=Chunks%20public%20fixture"
        val result = leecher.addMagnet(magnet, destination, listOf(InetSocketAddress("127.0.0.1", seeder.listenPort())))
        assertTrue(result.toString(), result is LocalAddResult.FetchingMetadata)
        waitFor {
            val status = leecher.status(seed.infoHash)
            status != null && status.metadataKnown && status.stopped
        }
        val stopped = requireNotNull(leecher.status(seed.infoHash))
        assertEquals("Chunks public fixture", stopped.name)
        assertEquals(fixture.files.values.sumOf { it.size.toLong() }, stopped.wantedBytes)
        // Upload mode requests no payload pieces before the user presses Start.
        assertEquals(0L, stopped.doneBytes)
        assertEquals(0L, stopped.payloadDownloadedBytes)
        // A zero-byte payload pathname is still a mutation of an unowned
        // destination. UPLOAD_MODE must keep every metadata-only file absent,
        // even after native asynchronous file-layout processing settles.
        Thread.sleep(1_000)
        for (name in fixture.files.keys) {
            val path = File(destination, "Chunks public fixture/$name")
            assertFalse("Magnet metadata alone created a payload path: $name", path.exists())
        }

        assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(seed.infoHash).outcome)
        waitFor { leecher.status(seed.infoHash)?.progressPpm == 1_000_000 }
        requireFlushed(leecher, seed.infoHash)
        assertArrayEquals(fixture.files.getValue("episode.bin"),
            File(destination, "Chunks public fixture/episode.bin").readBytes())
    }

    @Test fun explicitStartBeforeQueuedMetadataCallbackDoesNotResurveyItsOwnPayload() {
        val fixture = fixture()
        val seeder = engine()
        val seed = added(seeder.addStopped(fixture.torrent, fixture.root.parentFile))
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed.infoHash).outcome)
        waitFor { seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING }
        val destination = temp.newFolder("queued-metadata-start")
        val leecher = engine()
        assertTrue(leecher.addMagnet("magnet:?xt=urn:btih:" + seed.infoHash, destination)
            is LocalAddResult.FetchingMetadata)
        // Delay Java alert dispatch using the existing handle monitor while
        // the real C++ session discovers metadata and writes payload. No test
        // hook or alternate disk backend changes the production behaviour.
        val handles = LocalTorrentEngine::class.java.getDeclaredField("handles")
            .apply { isAccessible = true }.get(leecher)
        synchronized(leecher) {
            synchronized(handles) {
                assertTrue(leecher.connectPeer(seed.infoHash,
                    InetSocketAddress("127.0.0.1", seeder.listenPort())))
                waitFor(20_000) {
                    leecher.status(seed.infoHash)?.metadataKnown == true &&
                        Thread.getAllStackTraces().any { (thread, stack) ->
                            thread.state == Thread.State.BLOCKED && stack.any {
                                it.className.startsWith(LocalTorrentEngine::class.java.name) &&
                                    it.methodName == "alert"
                            }
                        }
                }
                assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(seed.infoHash).outcome)
                waitFor(20_000) { leecher.status(seed.infoHash)?.progressPpm == 1_000_000 }
                assertTrue("Payload must exist before the queued callback is released",
                    File(destination, "Chunks public fixture/episode.bin").isFile)
            }
        }
        // CACHE_FLUSHED travels through the same real dispatcher, proving the
        // earlier queued metadata callback has run before final assertions.
        requireFlushed(leecher, seed.infoHash)
        val afterCallback = requireNotNull(leecher.status(seed.infoHash))
        assertNull("Our own approved payload must not become a foreign collision", afterCallback.error)
        assertFalse("The delayed callback must not undo explicit Start", afterCallback.stopped)
        for ((name, bytes) in fixture.files)
            assertArrayEquals(name, bytes, File(destination, "Chunks public fixture/$name").readBytes())
    }

    @Test fun hybridMagnetRejectsSameV1WrongFullV2BeforePayloadAndRestoresPendingStopped() {
        val fixture = fixture()
        val identity = TorrentMetainfoReader.inspectV2(fixture.torrent).identity
        val v2 = requireNotNull(identity.v2)
        val seeder = engine()
        val seed = added(seeder.addStopped(fixture.torrent, fixture.root.parentFile))
        assertEquals(identity.v1, seed.infoHash)
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed.infoHash).outcome)
        waitFor { seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING }
        val peer = InetSocketAddress("127.0.0.1", seeder.listenPort())
        val base = "magnet:?xt=urn:btih:${seed.infoHash}&xt=urn:btmh:1220"
        val control = engine()
        assertTrue(control.addMagnet(base + v2, temp.newFolder("control"), listOf(peer))
            is LocalAddResult.FetchingMetadata)
        waitFor { control.status(seed.infoHash)?.let { it.metadataKnown && it.stopped } == true }
        val wrong = v2.dropLast(1) + if (v2.last() == '0') "1" else "0"
        val state = temp.newFolder("pending hybrid")
        val destination = temp.newFolder("wrong digest")
        val receiver = persistentEngine(state)
        assertTrue(receiver.addMagnet(base + wrong, destination, listOf(peer), autoStartAfterMetadata = true)
            is LocalAddResult.FetchingMetadata)
        // Wait for an actual rejected response. An unreachable peer would be insufficient.
        waitFor { receiver.status(seed.infoHash)?.error?.contains("metadata failed verification") == true }
        val pending = requireNotNull(receiver.status(seed.infoHash))
        assertFalse(pending.metadataKnown)
        assertTrue(pending.uploadOnly)
        assertNull(pending.verifiedV2Identity)
        assertEquals(0L, pending.payloadDownloadedBytes)
        receiver.close()
        val restored = requireNotNull(persistentEngine(state).status(seed.infoHash))
        assertTrue(restored.stopped && restored.uploadOnly && !restored.metadataKnown)
        assertNull(restored.verifiedV2Identity)
        assertTrue(requireNotNull(destination.listFiles()).isEmpty())
    }

    @Test fun resolvedMagnetIsPersistedImmediatelyAndRestoresStopped() {
        val fixture = fixture()
        val seeder = engine()
        val seed = added(seeder.addStopped(fixture.torrent, fixture.root.parentFile))
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed.infoHash).outcome)
        waitFor { seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING }

        val state = temp.newFolder("magnet immediate resume state")
        val destination = temp.newFolder("magnet immediate resume destination")
        val first = persistentEngine(state)
        val magnet = "magnet:?xt=urn:btih:${seed.infoHash}"
        assertTrue(first.addMagnet(magnet, destination,
            listOf(InetSocketAddress("127.0.0.1", seeder.listenPort()))) is LocalAddResult.FetchingMetadata)
        waitFor {
            val current = first.status(seed.infoHash)
            current != null && current.metadataKnown && current.stopped
        }
        // Do not call saveResumeData(), wait for a periodic UI poll or close:
        // the metadata callback itself must independently persist a usable
        // resume witness before the engine is shut down.
        waitFor(15_000L) {
            verifiedSavedResumeEvent(state, seed.infoHash)
        }
        first.close()
        val second = persistentEngine(state)
        assertTrue(second.restoreProblems.isEmpty())
        val restored = requireNotNull(second.status(seed.infoHash))
        assertTrue("Metadata-ready magnet must restore stopped", restored.stopped)
        assertTrue(restored.metadataKnown)
        assertEquals(destination.absolutePath, restored.savePath)
    }

    /** A Start-off magnet over exact-path partial data is verified when metadata arrives and stays stopped. */
    @Test fun stoppedMagnetVerifiesExistingPartialPayloadWhenMetadataArrives() {
        val partial = partialExactPathFixture("partial-magnet-stopped")
        val seeder = engine()
        val seed = added(seeder.addStopped(partial.fixture.torrent, partial.fixture.root.parentFile))
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed.infoHash).outcome)
        waitFor { seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING }
        val before = partial.payload.readBytes()

        val receiver = engine()
        assertTrue(receiver.addMagnet("magnet:?xt=urn:btih:" + seed.infoHash, partial.destination,
            listOf(InetSocketAddress("127.0.0.1", seeder.listenPort())),
            autoStartAfterMetadata = false) is LocalAddResult.FetchingMetadata)
        val reusable = partial.reusablePieces.toLong() * partial.pieceSize
        try {
            waitFor { receiver.status(seed.infoHash)?.let {
                it.metadataKnown && it.stopped && !it.stopsAfterCheck &&
                    it.state != LocalTransferState.CHECKING &&
                    it.doneBytes == reusable } == true }
        } catch (timeout: AssertionError) {
            // Native metadata/check/stop transitions can race under full-suite
            // load. Report only bounded state, never torrent identity, paths,
            // announce URLs, payload bytes or native error message.
            val observed = runCatching { receiver.status(seed.infoHash) }.getOrNull()
            val seedObserved = runCatching { seeder.status(seed.infoHash) }.getOrNull()
            org.junit.Assert.fail("stopped-magnet JVM timeout:" +
                " handle=${observed != null}" +
                " metadata=${observed?.metadataKnown}" +
                " stopped=${observed?.stopped}" +
                " stopsAfterCheck=${observed?.stopsAfterCheck}" +
                " checking=${observed?.state == LocalTransferState.CHECKING}" +
                " reusableBytes=${observed?.doneBytes == reusable}" +
                " peers=${observed?.peers ?: -1}" +
                " errorPresent=${observed?.error != null}" +
                " seedRunning=${seedObserved?.stopped == false}" +
                " seedPeers=${seedObserved?.peers ?: -1}")
        }
        Thread.sleep(1_500)
        val idle = requireNotNull(receiver.status(seed.infoHash))
        assertTrue("still stopped: $idle", idle.stopped)
        assertEquals("only metadata, no payload, while stopped", 0L, idle.payloadDownloadedBytes)
        assertArrayEquals("verification never writes payload", before, partial.payload.readBytes())

        // The ordinary Start still reuses the verified pieces and fetches only what is missing.
        assertEquals(LocalCommandOutcome.VERIFIED, receiver.resume(seed.infoHash).outcome)
        assertPartialReused(receiver, seed.infoHash, partial, seeder.listenPort())
    }

    @Test fun metadataReadyMagnetRechecksExistingRegularPayloadAndRestoresVerifiedSeeding() {
        val fixture = fixture()
        val seeder = engine()
        val seed = added(seeder.addStopped(fixture.torrent, fixture.root.parentFile))
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed.infoHash).outcome)
        waitFor { seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING }

        val destination = temp.newFolder("magnet-existing-payload-destination")
        val payload = File(destination, "Chunks public fixture/episode.bin")
        assertTrue(payload.parentFile.mkdirs())
        val existing = ByteArray(fixture.files.getValue("episode.bin").size)
        java.util.Random(568L).nextBytes(existing)
        payload.writeBytes(existing)
        val unrelated = File(destination, "not-a-torrent-file.txt")
        val siblingBytes = "Unrelated data must survive".toByteArray()
        unrelated.writeBytes(siblingBytes)
        val magnet = "magnet:?xt=urn:btih:" + seed.infoHash

        val state = temp.newFolder("magnet-existing-resume-state")
        val leecher = persistentEngine(state)
        assertTrue(leecher.addMagnet(magnet, destination,
            listOf(InetSocketAddress("127.0.0.1", seeder.listenPort())),
            autoStartAfterMetadata = true) is LocalAddResult.FetchingMetadata)
        waitFor {
            leecher.status(seed.infoHash)?.let {
                it.metadataKnown && it.progressPpm == 1_000_000
            } == true
        }
        requireFlushed(leecher, seed.infoHash)
        assertArrayEquals("Peer must replace mismatched bytes at the selected declared path",
            fixture.files.getValue("episode.bin"), payload.readBytes())
        assertArrayEquals("Unrelated sibling cannot become torrent payload",
            siblingBytes, unrelated.readBytes())
        assertArrayEquals(fixture.files.getValue("extras/notes.txt"),
            File(destination, "Chunks public fixture/extras/notes.txt").readBytes())
        // Metadata may already have persisted this handle; libtorrent can
        // decline a redundant callback. Require independently parsed durable
        // state, then retain the real restart/seeding/byte checks below.
        waitFor(15_000L) {
            leecher.saveResumeData(timeoutMs = 3_000L)
            verifiedSavedResumeEvent(state, seed.infoHash)
        }
        leecher.close()

        val restarted = persistentEngine(state)
        assertTrue("Rechecked magnet restore must not invent errors: " + restarted.restoreProblems,
            restarted.restoreProblems.isEmpty())
        val restored = requireNotNull(restarted.status(seed.infoHash))
        assertTrue("Restore starts stopped", restored.stopped)
        assertTrue(restored.metadataKnown)
        assertEquals(destination.absolutePath, restored.savePath)
        assertEquals(LocalCommandOutcome.VERIFIED, restarted.resume(seed.infoHash).outcome)
        waitFor { restarted.status(seed.infoHash)?.state == LocalTransferState.SEEDING }
        assertArrayEquals("Restart must seed the verified selected-path payload",
            fixture.files.getValue("episode.bin"), payload.readBytes())
        assertArrayEquals("Restart must not alter unrelated sibling",
            siblingBytes, unrelated.readBytes())
    }

    @Test fun manualStartBeforeMagnetMetadataPersistsThroughDiscoveryAndDownloadsBytes() {
        val fixture = fixture()
        val seeder = engine()
        val seed = added(seeder.addStopped(fixture.torrent, fixture.root.parentFile))
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed.infoHash).outcome)
        waitFor { seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING }

        val destination = temp.newFolder("manual early magnet")
        val leecher = engine()
        // No initial peer or DHT means metadata cannot race ahead of manual
        // Start. Only after explicitly starting do we connect the test seeder.
        val magnet = "magnet:?xt=urn:btih:${seed.infoHash}"
        assertTrue(leecher.addMagnet(magnet, destination) is LocalAddResult.FetchingMetadata)
        val before = requireNotNull(leecher.status(seed.infoHash))
        assertFalse(before.metadataKnown)
        assertTrue(before.uploadOnly)
        val started = leecher.resume(seed.infoHash)
        assertEquals(LocalCommandOutcome.VERIFIED, started.outcome)
        assertFalse("Still metadata-only before a peer is introduced",
            requireNotNull(leecher.status(seed.infoHash)).metadataKnown)
        assertTrue(leecher.connectPeer(seed.infoHash, InetSocketAddress("127.0.0.1", seeder.listenPort())))
        waitFor {
            val state = leecher.status(seed.infoHash)
            state != null && state.metadataKnown && !state.stopped && !state.uploadOnly
        }
        waitFor { leecher.status(seed.infoHash)?.progressPpm == 1_000_000 }
        requireFlushed(leecher, seed.infoHash)
        for ((name, bytes) in fixture.files) {
            assertArrayEquals(name, bytes, File(destination, "Chunks public fixture/$name").readBytes())
        }
    }

    @Test fun optedInMagnetStartsPayloadAfterMetadataAndDownloadsExactBytes() {
        val fixture = fixture()
        val seeder = engine()
        val seeded = added(seeder.addStopped(fixture.torrent, fixture.root.parentFile))
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seeded.infoHash).outcome)
        waitFor { seeder.status(seeded.infoHash)?.state == LocalTransferState.SEEDING }

        val destination = temp.newFolder("auto magnet destination")
        val leecher = engine()
        val magnet = "magnet:?xt=urn:btih:${seeded.infoHash}"
        val added = leecher.addMagnet(magnet, destination,
            listOf(InetSocketAddress("127.0.0.1", seeder.listenPort())),
            autoStartAfterMetadata = true)
        assertTrue(added is LocalAddResult.FetchingMetadata)
        waitFor {
            val state = leecher.status(seeded.infoHash)
            state != null && state.metadataKnown && !state.stopped
        }
        waitFor { leecher.status(seeded.infoHash)?.progressPpm == 1_000_000 }
        requireFlushed(leecher, seeded.infoHash)
        assertArrayEquals(fixture.files.getValue("episode.bin"),
            File(destination, "Chunks public fixture/episode.bin").readBytes())
    }

    @Test fun legacyTrackerRepairVerifiesExactOriginalAndSurvivesRestartWithoutStarting() {
        val fixture = fixture()
        // libtorrent 2.1's TorrentBuilder defaults to hybrid v1/v2,
        // intentionally refused by the app's strict v1 review importer.
        // Generate a real v1-only definition for the exact user-source path.
        val originalV1 = TorrentBuilder().path(fixture.root).pieceSize(64 * 1024)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val savedState = temp.newFolder("legacy-tracker-state")
        val downloadPlace = temp.newFolder("legacy-tracker-place")
        val engine = persistentEngine(savedState)
        val existing = added(engine.addStopped(originalV1, downloadPlace))
        val key = existing.infoHash
        assertTrue(requireNotNull(engine.status(key)).stopped)
        assertEquals(0, requireNotNull(engine.status(key)).trackers?.total)

        val announce = "http://127.0.0.1:1/announce"
        // Add announce at the root of the exact v1 torrent; keep the info
        // dictionary identical so its infohash (and downloaded data) match.
        val restoredSource = org.libtorrent4j.Entry.bdecode(originalV1)
        restoredSource.dictionary()["announce"] = org.libtorrent4j.Entry(announce)
        val repairedMetainfo = restoredSource.bencode()
        val fromSource = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(repairedMetainfo)
        assertEquals(key, fromSource.infoHashV1)
        assertEquals(1, fromSource.trackerCount)

        assertEquals(LocalTrackerRepairOutcome.NOT_FOUND,
            engine.repairMissingTrackers(existing.copy(infoHash = "f".repeat(40)), repairedMetainfo))
        for (stale in listOf(existing.copy(nativeReviewToken = "expired"),
            existing.copy(savePath = savedState.absolutePath), existing.copy(identityUnresolved = true))) {
            assertEquals(LocalTrackerRepairOutcome.REFUSED, engine.repairMissingTrackers(stale, repairedMetainfo))
        }
        assertEquals(0, engine.status(key)?.trackers?.total)
        val otherHash = originalV1.copyOf().apply { this[lastIndex - 8] = 'X'.code.toByte() }
        assertEquals(LocalTrackerRepairOutcome.REFUSED,
            engine.repairMissingTrackers(existing, otherHash))
        assertEquals(LocalTrackerRepairOutcome.REFUSED,
            engine.repairMissingTrackers(existing, originalV1))
        assertEquals(LocalTrackerRepairOutcome.VERIFIED,
            engine.repairMissingTrackers(existing, repairedMetainfo))
        val after = requireNotNull(engine.status(key))
        assertTrue("Repair must not implicitly Start a legacy transfer", after.stopped)
        assertEquals(1, after.trackers?.total)
        assertEquals(downloadPlace.absolutePath, after.savePath)
        assertEquals(0L, after.payloadDownloadedBytes)
        assertEquals(LocalTrackerRepairOutcome.REFUSED,
            engine.repairMissingTrackers(existing, repairedMetainfo))
        engine.close()

        val restored = persistentEngine(savedState)
        val reopened = requireNotNull(restored.status(key))
        assertTrue("Restored legacy transfer still requires manual Start", reopened.stopped)
        assertEquals(1, reopened.trackers?.total)
        assertEquals(downloadPlace.absolutePath, reopened.savePath)
        assertEquals(0L, reopened.payloadDownloadedBytes)
        assertFalse("Repair never creates payload bytes",
            File(downloadPlace, "Chunks public fixture/episode.bin").exists())
    }

    @Test fun legacyTrackerRepairRejectsRunningTorrentWithoutChangingItsTrackers() {
        val fixture = fixture()
        val originalV1 = TorrentBuilder().path(fixture.root).pieceSize(64 * 1024)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val engine = persistentEngine(temp.newFolder("running-repair-state"))
        val original = added(engine.addStopped(originalV1, temp.newFolder("running-repair-place")))
        val announce = "https://tracker.example.invalid/announce"
        val withTracker = org.libtorrent4j.Entry.bdecode(originalV1)
        withTracker.dictionary()["announce"] = org.libtorrent4j.Entry(announce)
        val replacement = withTracker.bencode()
        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(original.infoHash).outcome)
        assertEquals(LocalTrackerRepairOutcome.REFUSED,
            engine.repairMissingTrackers(original, replacement))
        assertEquals(0, engine.status(original.infoHash)?.trackers?.total)
    }

    @Test fun refusesMagnetsWithoutExactlyOneV1Identity() {
        val engine = engine()
        val destination = temp.newFolder("d")
        for (bad in listOf("magnet:?dn=x", "https://example.org", "magnet:?xt=urn:btih:abc",
            "magnet:?xt=urn:btih:${"a".repeat(40)}&xt=urn:btih:${"b".repeat(40)}",
            "magnet:?xt=urn:btih:${"a".repeat(40)}&xt=urn:btmh:1220${"c".repeat(40)}",
            "magnet:?xt=urn:btih:${"a".repeat(40)}&xt=urn:btmh:1220${"b".repeat(64)}&%78t=urn:btmh:1220${"c".repeat(64)}",
            "magnet:?xt=urn:btmh:1220${"c".repeat(64)}"))
            assertTrue(bad, engine.addMagnet(bad, destination) is LocalAddResult.Refused)
        assertTrue(engine.list().isEmpty())
    }

    @Test fun speedLimitsStartUnlimitedAndReadBack() {
        val engine = engine()
        assertEquals(LocalRateLimits(0, 0), engine.rateLimits())
        val limited = LocalRateLimits(downloadBytesPerSecond = 512 * 1024, uploadBytesPerSecond = 64 * 1024)
        assertEquals(limited, engine.setRateLimits(limited))
        assertEquals(limited, engine.rateLimits())
        assertEquals(LocalRateLimits(), engine.setRateLimits(LocalRateLimits()))
        try {
            LocalRateLimits(uploadBytesPerSecond = -1)
            fail("expected refusal")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun uploadLimitThrottlesARealTransfer() {
        val fixture = fixture()
        val seeder = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            allowMultipleConnectionsPerIp = true, peerTuning = LocalPeerTuning(limitLan = true))).also { it.start(); engines += it }
        assertEquals(true, seeder.peerTuning()?.limitLan)
        val limit = 128 * 1024
        assertEquals(limit, seeder.setRateLimits(LocalRateLimits(uploadBytesPerSecond = limit)).uploadBytesPerSecond)
        val seed = added(seeder.addStopped(fixture.torrent, fixture.root.parentFile))
        seeder.resume(seed.infoHash)
        waitFor { seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING }

        val leecher = engine()
        val destination = temp.newFolder("throttled")
        val leech = added(leecher.addStopped(fixture.torrent, destination,
            listOf(InetSocketAddress("127.0.0.1", seeder.listenPort()))))
        val started = System.nanoTime()
        leecher.resume(leech.infoHash)
        waitFor(120_000) { leecher.status(leech.infoHash)?.progressPpm == 1_000_000 }
        val seconds = (System.nanoTime() - started) / 1e9
        val total = fixture.files.values.sumOf { it.size.toLong() }
        // ~1.3 MB at 128 KiB/s is about 10 s; unthrottled loopback takes well under 2 s.
        assertTrue("finished in $seconds s", seconds > total / limit.toDouble() * 0.6)
        requireFlushed(leecher, leech.infoHash)
        assertReadbackOrDiagnose(leecher, leech.infoHash, fixture.files.getValue("episode.bin"),
            File(destination, "Chunks public fixture/episode.bin"))
    }

    /**
     * Same strict byte assertion, but a mismatch (seen once, 2026-11-13, zeros
     * at 884,736 after CACHE_FLUSHED) records the native state and re-reads
     * after a delay: "late" means the write landed after the flush gate,
     * "persistent" means the bytes were lost. Either outcome still fails.
     */
    private fun assertReadbackOrDiagnose(engine: LocalTorrentEngine, infoHash: String,
                                         expected: ByteArray, file: File) {
        val first = file.readBytes()
        if (first.contentEquals(expected)) return
        val at = (0 until minOf(first.size, expected.size)).firstOrNull { first[it] != expected[it] }
            ?: minOf(first.size, expected.size)
        val zeroRun = (at until first.size).takeWhile { first[it] == 0.toByte() }.count()
        val status = engine.status(infoHash)
        Thread.sleep(2_000)
        val later = file.readBytes().contentEquals(expected)
        fail("Readback mismatch at $at (piece ${at / (64 * 1024)}, block ${at / (16 * 1024)}), " +
            "zeroRun=$zeroRun size=${first.size}/${expected.size}, " +
            "after 2 s ${if (later) "late: now matches" else "persistent"}; status=$status")
    }

    /**
     * Real ENOSPC, opt-in: CHUNKS_TINY_FS_DIR must name an already mounted,
     * writable filesystem smaller than the 1.3 MB fixture (for example
     * `mount -t tmpfs -o size=512k tmpfs DIR`). Unprivileged CI cannot mount,
     * so it is skipped there; a skip is NOT acceptance of this path.
     *
     * On a failed write upstream libtorrent can enter upload mode with no
     * torrent error (measured: DOWNLOADING, uploadOnly, error=null), so the
     * transfer would silently stall. The failure must surface as an error and
     * must never pass the library-readback flush gate.
     */
    @Test fun failedDiskWriteSurfacesAnErrorAndBlocksReadback() {
        val tiny = System.getenv("CHUNKS_TINY_FS_DIR")?.let(::File)
        org.junit.Assume.assumeTrue("CHUNKS_TINY_FS_DIR not set", tiny != null && tiny.isDirectory)
        val fixture = fixture()
        val seeder = engine()
        val seed = added(seeder.addStopped(fixture.torrent, fixture.root.parentFile))
        seeder.resume(seed.infoHash)
        waitFor { seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING }

        val destination = File(requireNotNull(tiny), "enospc-${System.nanoTime()}").apply { mkdirs() }
        try {
            val leecher = engine()
            val leech = added(leecher.addStopped(fixture.torrent, destination,
                listOf(InetSocketAddress("127.0.0.1", seeder.listenPort()))))
            leecher.resume(leech.infoHash)
            try {
                waitFor(60_000) { leecher.status(leech.infoHash)?.error != null }
            } catch (timeout: AssertionError) {
                throw AssertionError("No storage error; tiny fs total=${tiny!!.totalSpace} " +
                    "usable=${tiny.usableSpace}; status=${leecher.status(leech.infoHash)}", timeout)
            }
            val failed = requireNotNull(leecher.status(leech.infoHash))
            assertFalse(failed.toString(), failed.error.isNullOrBlank())
            assertTrue(failed.toString(), failed.progressPpm < 1_000_000)
            assertFalse("A failed write must block readback publication",
                leecher.flushCompletedForLibraryRead(leech.infoHash, timeoutMs = 10_000L))
        } finally {
            destination.deleteRecursively()
        }
    }

    /**
     * Real ENOSPC recovery, opt-in like the test above, and additionally needs
     * permission to `mount -o remount,size=` that filesystem (root), standing in
     * for the person freeing space. Stop, free space, Start must resume the
     * SAME job to exact bytes: the ordinary qBittorrent-style recovery.
     */
    @Test fun startAfterFreeingSpaceRecoversADiskFullTransfer() {
        val tiny = System.getenv("CHUNKS_TINY_FS_DIR")?.let(::File)
        org.junit.Assume.assumeTrue("CHUNKS_TINY_FS_DIR not set", tiny != null && tiny.isDirectory)
        fun resize(size: String) = ProcessBuilder("mount", "-o", "remount,size=$size", tiny!!.absolutePath)
            .redirectErrorStream(true).start().let { it.waitFor(20, java.util.concurrent.TimeUnit.SECONDS) && it.exitValue() == 0 }
        org.junit.Assume.assumeTrue("cannot remount CHUNKS_TINY_FS_DIR", resize("512k"))
        val fixture = fixture()
        val seeder = engine()
        val seed = added(seeder.addStopped(fixture.torrent, fixture.root.parentFile))
        seeder.resume(seed.infoHash)
        waitFor { seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING }

        val destination = File(requireNotNull(tiny), "recover-${System.nanoTime()}").apply { mkdirs() }
        try {
            val leecher = engine()
            val leech = added(leecher.addStopped(fixture.torrent, destination,
                listOf(InetSocketAddress("127.0.0.1", seeder.listenPort()))))
            leecher.resume(leech.infoHash)
            waitFor(60_000) { leecher.status(leech.infoHash)?.error != null }
            assertEquals(LocalCommandOutcome.VERIFIED, leecher.pause(leech.infoHash).outcome)
            assertTrue("remount larger", resize("8m"))
            val restarted = leecher.resume(leech.infoHash)
            assertEquals(restarted.toString(), LocalCommandOutcome.VERIFIED, restarted.outcome)
            waitFor(120_000) {
                leecher.status(leech.infoHash)?.let { it.progressPpm == 1_000_000 && it.error == null } == true
            }
            requireFlushed(leecher, leech.infoHash)
            for ((name, bytes) in fixture.files)
                assertArrayEquals(name, bytes, File(destination, "Chunks public fixture/$name").readBytes())
        } finally {
            destination.deleteRecursively()
            resize("512k")
        }
    }

    @Test fun recheckOfAStartedThenStoppedJobWithNoPayloadOnDiskEndsStoppedNotRunning() {
        // The exact CI failure: with nothing on disk the check finishes at once, before the
        // auto-stop flag is set. The job must still end stopped (never running with the flag
        // consumed), within a bounded wait that a lost stop would exhaust.
        val fixture = fixture()
        val destination = temp.newFolder("empty recheck destination")
        val engine = engine()
        val job = added(engine.addStopped(fixture.torrent, destination))
        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(job.infoHash).outcome)
        assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(job.infoHash).outcome)
        repeat(5) { round ->
            val result = engine.recheckStopped(job.infoHash, timeoutMs = 20_000)
            assertEquals("round $round: $result", LocalCommandOutcome.VERIFIED, result.outcome)
            val after = requireNotNull(engine.status(job.infoHash))
            assertTrue("round $round: must be stopped, not running: $after", after.stopped)
            assertFalse("round $round: the auto-stop must be consumed: $after", after.stopsAfterCheck)
        }
    }

    @Test fun aRecheckThatOutlastsItsDeadlineNeverLeavesAStoppedJobRunning() {
        // timeoutMs = 0: the deadline is already past on the first poll, so the outcome is
        // decided by the engine's own contract rather than by waiting. Either the check had
        // already finished (VERIFIED) or the call gives up (UNCERTAIN); in BOTH cases the job
        // is stopped, or still checking with its stop armed so it stops itself. It never runs.
        val fixture = fixture()
        val destination = temp.newFolder("deadline destination")
        fixture.root.copyRecursively(File(destination, fixture.root.name))
        val engine = engine()
        val job = added(engine.addStopped(fixture.torrent, destination))
        val result = engine.recheckStopped(job.infoHash, timeoutMs = 0)
        assertTrue(result.toString(), result.outcome == LocalCommandOutcome.VERIFIED ||
            result.outcome == LocalCommandOutcome.UNCERTAIN)
        val now = requireNotNull(engine.status(job.infoHash))
        assertTrue("stopped, or still checking and armed: $now",
            now.stopped || (now.state == LocalTransferState.CHECKING && now.stopsAfterCheck))
        // Whatever it was, it ends stopped by itself with no payload traffic.
        waitFor { engine.status(job.infoHash)?.stopped == true }
        assertEquals(0L, requireNotNull(engine.status(job.infoHash)).payloadDownloadedBytes)
    }

    @Test fun recheckOfAStoppedJobReadsPiecesAndStaysStoppedUntilAnOrdinaryStart() {
        val fixture = fixture()
        val seeder = engine()
        val seed = added(seeder.addStopped(fixture.torrent, fixture.root.parentFile))
        seeder.resume(seed.infoHash)
        waitFor { seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING }

        // An independent copy of the complete payload, registered stopped,
        // with the real seeder offered as a peer the whole time.
        val destination = temp.newFolder("recheck destination")
        fixture.root.copyRecursively(File(destination, fixture.root.name))
        val engine = engine()
        val job = added(engine.addStopped(fixture.torrent, destination,
            listOf(InetSocketAddress("127.0.0.1", seeder.listenPort()))))
        assertEquals(0, job.progressPpm)

        val full = engine.recheckStopped(job.infoHash)
        assertEquals(full.toString(), LocalCommandOutcome.VERIFIED, full.outcome)
        assertTrue(full.toString(), full.status!!.stopped)
        assertEquals(1_000_000, full.status!!.progressPpm)

        // Damage one whole piece on disk; a recheck must find it missing and
        // must not repair it, because the job never leaves Stopped.
        val episode = File(destination, "${fixture.root.name}/episode.bin")
        val damaged = episode.readBytes().also { bytes -> for (i in 3 * 65536 until 4 * 65536) bytes[i] = 0 }
        episode.writeBytes(damaged)
        val partial = engine.recheckStopped(job.infoHash)
        assertEquals(partial.toString(), LocalCommandOutcome.VERIFIED, partial.outcome)
        assertTrue(partial.toString(), partial.status!!.stopped)
        assertTrue(partial.toString(), partial.status!!.progressPpm in 1 until 1_000_000)
        Thread.sleep(2_000)
        val idle = requireNotNull(engine.status(job.infoHash))
        assertTrue("still stopped: $idle", idle.stopped)
        assertEquals("no payload downloaded while stopped", 0L, idle.payloadDownloadedBytes)
        assertArrayEquals("recheck never writes payload", damaged, episode.readBytes())

        // A running job is refused.
        assertEquals(LocalCommandOutcome.REFUSED, seeder.recheckStopped(seed.infoHash).outcome)

        // The ordinary Start repairs the piece and does not auto-stop.
        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(job.infoHash).outcome)
        requireFlushed(engine, job.infoHash)
        for ((name, bytes) in fixture.files)
            assertArrayEquals(name, bytes, File(destination, "${fixture.root.name}/$name").readBytes())
        Thread.sleep(1_500)
        assertFalse("Start after a recheck keeps running", engine.status(job.infoHash)!!.stopped)
    }

    @Test fun dhtIsOffByDefaultAndTogglesOnlyOnRequest() {
        val engine = engine()
        assertFalse(engine.isDhtEnabled())
        // DHT starts and stops on libtorrent's network thread; loaded CI runners need longer than 2 s.
        assertTrue(engine.setDhtEnabled(true, readbackTimeoutMs = 15_000))
        assertTrue(engine.isDhtEnabled())
        assertFalse(engine.setDhtEnabled(false, readbackTimeoutMs = 15_000))
        assertFalse(engine.isDhtEnabled())
    }

    @Test fun unboundHybridCannotAuthorizeFileWritesFromALocator() {
        val native = engine()
        val row = added(native.addStopped(fixture().torrent, temp.newFolder("unbound")))
        assertTrue(row.identityUnresolved)
        val files = requireNotNull(native.files(row.infoHash))
        assertEquals(LocalFileBatchOutcome.STALE_REVIEW, native.setFilePriority(row.infoHash, files.first(), 7))
        assertEquals(LocalFileBatchOutcome.STALE_REVIEW, native.setFilesWantedBatch(row.infoHash, files, false))
        assertEquals(LocalCommandOutcome.REFUSED, native.setFileWanted(row.infoHash, files.first(), false))
        assertEquals(files, native.files(row.infoHash))
    }

    @Test fun reviewedFilePageBatchUsesRealLibtorrentPrioritiesAndRejectsStaleInputs() {
        val fixture = fixture(v1Only = true)
        val native = engine()
        val dest = temp.newFolder("batch-file-selection")
        val transfer = added(native.addStopped(fixture.torrent, dest))
        val before = requireNotNull(native.files(transfer.infoHash))
        assertEquals(2, before.size)
        assertTrue(before.all { it.wanted })
        assertEquals(LocalFileBatchOutcome.VERIFIED,
            native.setFilesWantedBatch(transfer.infoHash, before, false))
        val skipped = requireNotNull(native.files(transfer.infoHash))
        assertTrue(skipped.all { !it.wanted })
        assertEquals(LocalFileBatchOutcome.STALE_REVIEW,
            native.setFilesWantedBatch(transfer.infoHash, before, true))
        assertEquals(LocalFileBatchOutcome.UNCHANGED,
            native.setFilesWantedBatch(transfer.infoHash, skipped, false))
        assertEquals(LocalFileBatchOutcome.STALE_REVIEW,
            native.setFilesWantedBatch(transfer.infoHash,
                listOf(skipped.first().copy(path = "wrong-path"), skipped.last()), true))
        assertEquals(LocalFileBatchOutcome.VERIFIED,
            native.setFilesWantedBatch(transfer.infoHash, skipped, true))
        assertTrue(requireNotNull(native.files(transfer.infoHash)).all { it.wanted })
        assertEquals(LocalFileBatchOutcome.NOT_FOUND,
            native.setFilesWantedBatch("f".repeat(40), before, false))
        val state = requireNotNull(native.status(transfer.infoHash))
        assertTrue(state.stopped)
        assertEquals(0L, state.payloadDownloadedBytes)
    }

    @Test fun selectedPriorityReviewLeavesUnreviewedNativeSlotsAlone() {
        val native = engine()
        val definition = fixture(v1Only = true).torrent
        val transfer = added(native.addStopped(definition, temp.newFolder("selected-priority")))
        val before = requireNotNull(native.files(transfer.infoHash))
        val selected = before.last()
        assertTrue(before.size > 1)
        assertEquals(LocalFileBatchOutcome.STALE_REVIEW,
            native.setFilesWantedBatch(transfer.infoHash, listOf(selected, selected.copy(index = Int.MAX_VALUE)), false))
        assertEquals(before.map { it.priority }, requireNotNull(native.files(transfer.infoHash)).map { it.priority })
        assertEquals(LocalFileBatchOutcome.VERIFIED,
            native.setFilesWantedBatch(transfer.infoHash, listOf(selected), false, checkpoint = true))
        assertEquals(before.map { if (it.index == selected.index) 0 else it.priority },
            requireNotNull(native.files(transfer.infoHash)).map { it.priority })
    }

    @Test fun nativeLowNormalHighFilePrioritiesRequireExactFreshFileReview() {
        val fixture = fixture(v1Only = true)
        val native = engine()
        val dest = temp.newFolder("file-scheduling")
        val transfer = added(native.addStopped(fixture.torrent, dest))
        val original = requireNotNull(native.files(transfer.infoHash)).single {
            it.path.endsWith("episode.bin")
        }
        assertEquals(4, original.priority)
        assertTrue(original.wanted)
        assertEquals(LocalFileBatchOutcome.VERIFIED,
            native.setFilePriority(transfer.infoHash, original, 7))
        val top = requireNotNull(native.files(transfer.infoHash)).single {
            it.index == original.index
        }
        assertEquals(7, top.priority)
        assertTrue(top.wanted)
        assertEquals(LocalFileBatchOutcome.STALE_REVIEW,
            native.setFilePriority(transfer.infoHash, original, 1))
        assertEquals(LocalFileBatchOutcome.STALE_REVIEW,
            native.setFilePriority(transfer.infoHash, top.copy(path = "wrong"), 1))
        assertEquals(LocalFileBatchOutcome.UNCHANGED,
            native.setFilePriority(transfer.infoHash, top, 7))
        assertEquals(LocalFileBatchOutcome.VERIFIED,
            native.setFilePriority(transfer.infoHash, top, 1))
        val low = requireNotNull(native.files(transfer.infoHash)).single {
            it.index == original.index
        }
        assertEquals(1, low.priority)
        assertEquals(LocalFileBatchOutcome.VERIFIED,
            native.setFilePriority(transfer.infoHash, low, 4))
        assertEquals(4, requireNotNull(native.files(transfer.infoHash)).single {
            it.index == original.index
        }.priority)
        assertEquals(LocalFileBatchOutcome.NOT_FOUND,
            native.setFilePriority("f".repeat(40), low, 7))
        try {
            native.setFilePriority(transfer.infoHash, low, 0)
            fail("Skipping needs a separate file selection control")
        } catch (_: IllegalArgumentException) { }
        val selected = requireNotNull(native.files(transfer.infoHash)).single {
            it.index == original.index
        }
        assertEquals(LocalCommandOutcome.VERIFIED,
            native.setFileWanted(transfer.infoHash, native.reviewFile(transfer.infoHash, selected.index), false))
        val skipped = requireNotNull(native.files(transfer.infoHash)).single {
            it.index == original.index
        }
        assertEquals(0, skipped.priority)
        assertEquals(LocalFileBatchOutcome.STALE_REVIEW,
            native.setFilePriority(transfer.infoHash, skipped, 7))
        assertTrue(requireNotNull(native.status(transfer.infoHash)).stopped)
        assertEquals(0L, requireNotNull(native.status(transfer.infoHash)).payloadDownloadedBytes)
    }

    @Test fun reviewedNativeSchedulingPrioritySurvivesSavedEngineRestart() {
        val fixture = fixture(v1Only = true)
        val state = temp.newFolder("file-priority-resume-state")
        val destination = temp.newFolder("file-priority-resume-place")
        val initial = persistentEngine(state)
        val transfer = added(initial.addStopped(fixture.torrent, destination))
        val original = requireNotNull(initial.files(transfer.infoHash)).single {
            it.path.endsWith("episode.bin")
        }
        assertEquals(LocalFileBatchOutcome.VERIFIED,
            initial.setFilePriority(transfer.infoHash, original, 7))
        assertEquals(1, initial.saveResumeData())
        initial.close()

        val afterRestart = persistentEngine(state)
        assertTrue(afterRestart.restoreProblems.isEmpty())
        val restored = requireNotNull(afterRestart.files(transfer.infoHash)).single {
            it.index == original.index
        }
        assertTrue(restored.wanted)
        assertEquals(7, restored.priority)
        val session = requireNotNull(afterRestart.status(transfer.infoHash))
        assertTrue("An explicit scheduling preference must never auto-start", session.stopped)
        assertEquals(destination.absolutePath, session.savePath)
        assertEquals(0L, session.payloadDownloadedBytes)
    }

    @Test fun snapshotCapturesLivePrioritiesFromExactStoppedNativeV1Layout() {
        val fixture = fixture(v1Only = true)
        val destination = temp.newFolder("snapshot-priority-place")
        val native = engine()
        val transfer = added(native.addStopped(fixture.torrent, destination))
        val episode = requireNotNull(native.files(transfer.infoHash)).single {
            it.path.endsWith("episode.bin")
        }
        assertEquals(LocalFileBatchOutcome.VERIFIED,
            native.setFilePriority(transfer.infoHash, episode, 7))
        assertNull(native.snapshotPriorities(transfer.infoHash, listOf(transfer.copy(nativeReviewToken = "expired"))))
        assertNull(native.snapshotPriorities(transfer.infoHash, listOf(transfer.copy(savePath = "/different"))))
        val preview = TorrentMetainfoReader.preview(fixture.torrent)
        val originalItem = SnapshotManifestV1.Item(preview.infoHashV1, preview.name,
            SnapshotManifestV1.Recovery.METAINFO)
        val manifest = SnapshotManifestV1.Manifest("chunks-android", "2026-11-23T00:00:00Z",
            SnapshotManifestV1.Source.LOCAL, listOf(originalItem))
        val definitions = mapOf(preview.infoHashV1 to fixture.torrent)
        val captured = kotlinx.coroutines.runBlocking {
            SnapshotSettingsCapture({ null }, { hash ->
                native.snapshotPriorities(hash, listOf(transfer))?.map { row ->
                    SnapshotFilePriorities.Observation(
                        SnapshotFilePriorities.File(row.index, row.path, row.sizeBytes), row.priority)
                }
            }).collect(manifest, definitions)
        }
        val decoded = SnapshotManifestV1.decode(SnapshotManifestV1.encode(captured, definitions))
        val mappings = decoded.fileMappings.getValue(preview.infoHashV1)
        assertEquals(SnapshotFilePriorities.layout(preview), mappings.map { it.file })
        assertEquals(SnapshotFilePriorities.Level.HIGH,
            mappings.single { it.file.path.endsWith("episode.bin") }.level)
        assertNull(native.readFilePriorities("f".repeat(40), SnapshotFilePriorities.MAX_FILES))
        val session = requireNotNull(native.status(transfer.infoHash))
        assertTrue(session.stopped)
        assertEquals(destination.absolutePath, session.savePath)
        assertEquals(0L, session.payloadDownloadedBytes)
        assertTrue(destination.list().orEmpty().isEmpty())
    }

    @Test fun snapshotPrioritiesApplyOnlyAfterExactStoppedReviewAndSurviveRestart() {
        val fixture = fixture(v1Only = true)
        val preview = TorrentMetainfoReader.preview(fixture.torrent)
        val hash = preview.infoHashV1
        val source = engine()
        val sourcePlace = temp.newFolder("snapshot-source-private-place")
        added(source.addStopped(fixture.torrent, sourcePlace))
        val original = requireNotNull(source.readFilePriorities(hash, SnapshotFilePriorities.MAX_FILES))
        val episode = original.single { it.path.endsWith("episode.bin") }
        val notes = original.single { it.path.endsWith("notes.txt") }
        assertEquals(LocalFileBatchOutcome.VERIFIED, source.setFilePriority(hash, episode, 7))
        assertEquals(LocalCommandOutcome.VERIFIED, source.setFileWanted(hash, source.reviewFile(hash, notes.index), false))
        val sourceFiles = requireNotNull(source.readFilePriorities(hash, SnapshotFilePriorities.MAX_FILES))
        val manifest = SnapshotManifestV1.Manifest("chunks-android", "2026-11-23T00:00:00Z",
            SnapshotManifestV1.Source.LOCAL, listOf(SnapshotManifestV1.Item(hash, preview.name,
                SnapshotManifestV1.Recovery.METAINFO, sourceDirectoryHint = sourcePlace.absolutePath)))
        val definitions = mapOf(hash to fixture.torrent)
        val captured = kotlinx.coroutines.runBlocking {
            SnapshotSettingsCapture({ null }, {
                sourceFiles.map { file -> SnapshotFilePriorities.Observation(
                    SnapshotFilePriorities.File(file.index, file.path, file.sizeBytes), file.priority)
                }
            }).collect(manifest, definitions)
        }
        val verified = SnapshotManifestV1.decode(SnapshotManifestV1.encode(captured, definitions))

        val targetPlace = temp.newFolder("snapshot-target-reviewed-place")
        val state = temp.newFolder("snapshot-target-state")
        val target = persistentEngine(state)
        added(target.addStoppedChecked(fixture.torrent, targetPlace))
        val entry = SnapshotRestorePreviewV1.plan(verified, listOf(hash), true).entries.single()
        waitFor(5_000) { target.readStoppedFilePriorities(hash) != null }
        val initial = requireNotNull(target.readStoppedFilePriorities(hash))
        val plan = requireNotNull(LocalSnapshotPriorityRestore.plan(entry, initial))
        assertEquals(2, plan.changeCount)
        assertEquals(targetPlace.canonicalPath, plan.target.place)
        assertEquals(mapOf(episode.index to 7, notes.index to 0), plan.desiredByIndex)

        assertEquals(LocalFileBatchOutcome.STALE_REVIEW, target.applyStoppedFilePriorities(
            initial.copy(place = sourcePlace.canonicalPath), plan.desiredByIndex))
        assertEquals(LocalFileBatchOutcome.STALE_REVIEW, target.applyStoppedFilePriorities(
            initial.copy(registration = "different-registration"), plan.desiredByIndex))
        assertNull(LocalSnapshotPriorityRestore.plan(entry, initial.copy(files = initial.files.map {
            if (it.index == episode.index) it.copy(sizeBytes = it.sizeBytes + 1) else it
        })))
        assertEquals(initial, target.readStoppedFilePriorities(hash))
        val outside = temp.newFile("snapshot-unowned-sentinel").apply { writeText("untouched") }
        val targetRoot = File(targetPlace, preview.name).apply { mkdir() }
        val linked = File(targetPlace, episode.path)
        Files.createSymbolicLink(linked.toPath(), outside.toPath())
        assertEquals(LocalFileBatchOutcome.STALE_REVIEW,
            target.applyStoppedFilePriorities(plan.target, plan.desiredByIndex))
        assertEquals("untouched", outside.readText())
        assertEquals(initial, target.readStoppedFilePriorities(hash))
        assertTrue(linked.delete())
        assertTrue(targetRoot.delete())
        val partfile = File(targetPlace, ".$hash.parts")
        Files.createSymbolicLink(partfile.toPath(), outside.toPath())
        assertNull(target.readStoppedFilePriorities(hash))
        assertEquals(LocalFileBatchOutcome.STALE_REVIEW,
            target.applyStoppedFilePriorities(plan.target, plan.desiredByIndex))
        assertEquals("untouched", outside.readText())
        assertTrue(partfile.delete())
        val regularBytes = byteArrayOf(4, 2)
        partfile.writeBytes(regularBytes)
        assertEquals(LocalFileBatchOutcome.STALE_REVIEW,
            target.applyStoppedFilePriorities(plan.target, plan.desiredByIndex))
        assertArrayEquals(regularBytes, partfile.readBytes())
        assertTrue(partfile.delete())

        val liveEpisode = initial.files.single { it.index == episode.index }
        assertEquals(LocalFileBatchOutcome.VERIFIED, target.setFilePriority(hash, liveEpisode, 1))
        assertEquals(LocalFileBatchOutcome.STALE_REVIEW,
            target.applyStoppedFilePriorities(plan.target, plan.desiredByIndex))
        val fresh = requireNotNull(target.readStoppedFilePriorities(hash))
        assertEquals(1, fresh.files.single { it.index == episode.index }.priority)
        val reviewed = requireNotNull(LocalSnapshotPriorityRestore.plan(entry, fresh))
        assertEquals(LocalFileBatchOutcome.VERIFIED,
            target.applyStoppedFilePriorities(reviewed.target, reviewed.desiredByIndex))
        assertTrue(requireNotNull(target.status(hash)).stopped)
        assertEquals(listOf(hash), target.completeIdentityInventory())
        val now = requireNotNull(target.readStoppedFilePriorities(hash))
        assertEquals(LocalFileBatchOutcome.STALE_REVIEW,
            target.applyStoppedFilePriorities(now, reviewed.desiredByIndex + (notes.index to 4)))
        assertEquals(now, target.readStoppedFilePriorities(hash))
        assertEquals(sourceFiles, source.readFilePriorities(hash, SnapshotFilePriorities.MAX_FILES))
        assertTrue(targetPlace.list().orEmpty().isEmpty())
        target.close()

        val reopened = persistentEngine(state)
        waitFor(5_000) { reopened.readStoppedFilePriorities(hash) != null }
        val after = requireNotNull(reopened.readStoppedFilePriorities(hash))
        assertEquals(targetPlace.canonicalPath, after.place)
        assertEquals(plan.desiredByIndex, after.files.associate { it.index to it.priority })
        val status = requireNotNull(reopened.status(hash))
        assertTrue(status.stopped)
        assertEquals(0L, status.payloadDownloadedBytes)
        assertEquals(0L, status.payloadUploadedBytes)
        assertTrue(targetPlace.list().orEmpty().isEmpty())
    }

    @Test fun skippedFileIsNotDownloadedUntilSelected() {
        val fixture = fixture(v1Only = true)
        val seeder = engine()
        val seed = added(seeder.addStopped(fixture.torrent, fixture.root.parentFile))
        seeder.resume(seed.infoHash)
        waitFor { seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING }

        val destination = temp.newFolder("selective")
        val leecher = engine()
        val leech = added(leecher.addStopped(fixture.torrent, destination,
            listOf(InetSocketAddress("127.0.0.1", seeder.listenPort()))))
        val files = requireNotNull(leecher.files(leech.infoHash))
        assertEquals(2, files.size)
        assertTrue(files.all { it.wanted && it.doneBytes == 0L })
        val big = files.single { it.path.endsWith("episode.bin") }
        assertEquals(1_300_000L, big.sizeBytes)
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.setFileWanted(leech.infoHash, leecher.reviewFile(leech.infoHash, big.index), false))
        assertFalse(requireNotNull(leecher.files(leech.infoHash)).single { it.index == big.index }.wanted)

        leecher.resume(leech.infoHash)
        waitFor {
            leecher.files(leech.infoHash)?.single { it.path.endsWith("notes.txt") }?.let { it.doneBytes == it.sizeBytes } == true &&
                leecher.status(leech.infoHash)?.state == LocalTransferState.FINISHED
        }
        // Progress counts verified pieces; explicitly wait for stable disk readback.
        requireFlushed(leecher, leech.infoHash)
        val notes = File(destination, "Chunks public fixture/extras/notes.txt")
        waitFor { notes.isFile && notes.readBytes().contentEquals(fixture.files.getValue("extras/notes.txt")) }
        val skipped = requireNotNull(leecher.files(leech.infoHash)).single { it.index == big.index }
        assertTrue("Skipped file must not be fully downloaded", skipped.doneBytes < skipped.sizeBytes)

        assertEquals(LocalCommandOutcome.VERIFIED, leecher.setFileWanted(leech.infoHash, leecher.reviewFile(leech.infoHash, big.index), true))
        assertTrue(requireNotNull(leecher.files(leech.infoHash)).single { it.index == big.index }.wanted)

        // Kept partial data is completed by a later session (in-session resumption after
        // "finished" depends on peer rediscovery, which this tracker-less rig lacks).
        leecher.close()
        val resumed = engine()
        added(resumed.addStopped(fixture.torrent, destination, listOf(InetSocketAddress("127.0.0.1", seeder.listenPort()))))
        resumed.resume(leech.infoHash)
        waitFor { resumed.status(leech.infoHash)?.progressPpm == 1_000_000 }
        requireFlushed(resumed, leech.infoHash)
        assertArrayEquals(fixture.files.getValue("episode.bin"),
            File(destination, "Chunks public fixture/episode.bin").readBytes())
        assertEquals(LocalCommandOutcome.NOT_FOUND, leecher.setFileWanted("c".repeat(40), big, true))
    }

    /**
     * Regression: libtorrent 2.1 no longer carries a .torrent's announce /
     * announce-list inside torrent_info, so an Add built from torrent_info
     * alone never contacted its trackers and could only find injected peers.
     * Here the leecher learns the seeder ONLY from the torrent's tracker.
     */
    /**
     * Production magnet URI discovery without explicit peer injection.
     *
     * The installed two-process UI fixture supplies a known localhost peer to
     * isolate its lifecycle from tracker scheduling. This separate real-JNI
     * test makes the opposite promise: only a magnet's tr= tracker may reveal
     * the seed. DHT, LSD and port mapping stay disabled, and both independent
     * payload counters must prove actual transfer rather than cached progress.
     */
    @Test fun magnetTrackerDiscoversSeederAndDownloadsVerifiedBytesWithoutPeerInjection() {
        LoopbackTracker().use { tracker ->
            val parent = temp.newFolder("magnet-tracker-seed")
            val root = File(parent, "Magnet tracker fixture").apply { mkdirs() }
            val payload = ByteArray(384_000).also { Random(5691).nextBytes(it) }
            File(root, "payload.bin").writeBytes(payload)
            val torrent = TorrentBuilder().path(root).pieceSize(32 * 1024)
                .flags(TorrentBuilder.V1_ONLY).addTracker(tracker.announceUrl)
                .generate().entry().bencode()

            val seeder = engine()
            val seed = added(seeder.addStopped(torrent, parent))
            assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed.infoHash).outcome)
            waitFor { seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING }
            waitFor(20_000) { tracker.announces.get() >= 1 }
            val beforeSeedUpload = requireNotNull(seeder.status(seed.infoHash)).payloadUploadedBytes

            val destination = temp.newFolder("magnet-tracker-download")
            val leecher = engine()
            // Exactly one localhost tracker; no addMagnet peers, connectPeer,
            // DHT or LSD. Only the explicit Add-and-start consent may download.
            val magnet = "magnet:?xt=urn:btih:${seed.infoHash}&tr=" +
                java.net.URLEncoder.encode(tracker.announceUrl, "UTF-8")
            val first = leecher.addMagnet(magnet, destination,
                autoStartAfterMetadata = true)
            assertTrue("Magnet admission refused: $first",
                first is LocalAddResult.FetchingMetadata)
            assertEquals("Magnet may not begin with verified payload bytes", 0L,
                requireNotNull(leecher.status(seed.infoHash)).doneBytes)
            waitFor(90_000) {
                leecher.status(seed.infoHash)?.let {
                    it.metadataKnown && !it.stopped && it.progressPpm == 1_000_000
                } == true
            }
            requireFlushed(leecher, seed.infoHash)
            assertArrayEquals("Independent disk readback after real tracker-discovered peer",
                payload, File(destination, "Magnet tracker fixture/payload.bin").readBytes())
            waitFor(30_000) {
                (leecher.status(seed.infoHash)?.payloadDownloadedBytes ?: 0) >= payload.size &&
                    (seeder.status(seed.infoHash)?.payloadUploadedBytes ?: 0) - beforeSeedUpload >= payload.size
            }
            assertTrue("The magnet must make its own tracker announcement",
                tracker.announces.get() >= 2)
            assertNull("Magnet start must not retain a native error",
                leecher.status(seed.infoHash)?.error)
        }
    }

    @Test fun torrentFileTrackersAreAnnouncedSoPeersAreFoundWithoutInjection() {
        LoopbackTracker().use { tracker ->
            val parent = temp.newFolder("tracked-seed")
            val root = File(parent, "Tracked fixture").apply { mkdirs() }
            val payload = ByteArray(400_000).also { Random(7).nextBytes(it) }
            File(root, "payload.bin").writeBytes(payload)
            val torrent = TorrentBuilder().path(root).pieceSize(32 * 1024)
                .addTracker(tracker.announceUrl).generate().entry().bencode()

            val seeder = engine()
            val seed = added(seeder.addStopped(torrent, parent))
            assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed.infoHash).outcome)
            waitFor { seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING }
            waitFor(20_000) { tracker.announces.get() >= 1 }

            val state = temp.newFolder("tracked-state")
            val destination = temp.newFolder("tracked-destination")
            val leecher = persistentEngine(state)
            val leech = added(leecher.addStopped(torrent, destination))
            assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(leech.infoHash).outcome)
            requireFlushed(leecher, leech.infoHash)
            assertArrayEquals(payload, File(destination, "Tracked fixture/payload.bin").readBytes())
            assertTrue(leecher.saveResumeData() >= 1)
            leecher.close()

            // Trackers must also survive the resume file across a restart.
            val before = tracker.announces.get()
            val restarted = persistentEngine(state)
            assertTrue(restarted.restoreProblems.isEmpty())
            assertEquals(LocalCommandOutcome.VERIFIED, restarted.resume(leech.infoHash).outcome)
            waitFor(20_000) { tracker.announces.get() > before }
        }
    }

    @Test fun trackerTiersKeepAnnounceListOrderAndRejectUnsafeSchemes() {
        fun str(value: String) = "${value.length}:$value"
        fun list(vararg items: String) = "l" + items.joinToString("") + "e"
        val info = str("info") + "d" + str("length") + "i1e" + str("name") + str("x") +
            str("piece length") + "i16384e" + str("pieces") + str("01234567890123456789") + "e"
        fun parse(prefix: String) = engine().trackerTiers("d${prefix}${info}e".toByteArray())
        val tiered = parse(str("announce") + str("http://a/announce") + str("announce-list") + list(
            list(str("http://b/announce"), str("udp://c:80/anno")),
            list(str("http://b/announce"), str("file:///etc/pwd"), str("https://d/announce"))))
        assertEquals(listOf("http://b/announce", "udp://c:80/anno", "https://d/announce"), tiered.first)
        assertEquals(listOf(0, 0, 1), tiered.second)
        assertEquals(listOf("http://a/announce") to listOf(0),
            parse(str("announce") + str("http://a/announce")))
        assertEquals(emptyList<String>() to emptyList<Int>(), parse(""))
    }

    @Test fun trackerSummaryCountsWorkingTrackersWithoutExposingUrls() {
        LoopbackTracker().use { tracker ->
            val parent = temp.newFolder("summary-seed")
            val root = File(parent, "Summary fixture").apply { mkdirs() }
            File(root, "payload.bin").writeBytes(ByteArray(40_000).also { Random(3).nextBytes(it) })
            val torrent = TorrentBuilder().path(root).pieceSize(16 * 1024)
                .addTracker(tracker.announceUrl).generate().entry().bencode()
            val instance = engine()
            val status = added(instance.addStopped(torrent, parent))
            assertEquals(LocalTrackerSummary(1, 0, 0, 0), status.trackers)
            val light = instance.screenInventory(LocalInventoryDetailDemand()).single()
            assertNull(light.trackers)
            assertNull(light.swarm?.availabilityThousandths)
            assertEquals(status.nativeReviewToken, light.nativeReviewToken)
            assertEquals(status.swarm?.connectedSeeds, light.swarm?.connectedSeeds)
            val detail = requireNotNull(io.github.gamesbyian.chunks.EngineLocalDetailsPort(instance).status(status.infoHash))
            assertEquals(status.trackers, detail.trackers)
            assertEquals(status.nativeReviewToken, detail.nativeReviewToken)
            assertNull(detail.swarm?.availabilityThousandths)
            assertNull(instance.screenInventory(LocalInventoryDetailDemand(
                trackerRegistrations = setOf(status.infoHash to "stale-registration"))).single().trackers)
            assertEquals(status.trackers, instance.screenInventory(LocalInventoryDetailDemand(
                trackerRegistrations = setOf(status.infoHash to status.nativeReviewToken))).single().trackers)
            assertEquals(LocalCommandOutcome.VERIFIED, instance.resume(status.infoHash).outcome)
            waitFor(20_000) {
                instance.screenInventory(LocalInventoryDetailDemand(allTrackers = true)).single().trackers?.working == 1
            }
            assertTrue(instance.status(status.infoHash).toString().contains("trackers=LocalTrackerSummary"))
            assertTrue("Status must never carry tracker URLs",
                !instance.status(status.infoHash).toString().contains("announce"))
        }
    }

    @Test fun exportedTorrentKeepsIdentityAndTrackersForServerHandoff() {
        val fixture = fixture()
        val tracked = TorrentBuilder().path(fixture.root).pieceSize(64 * 1024)
            .flags(TorrentBuilder.V1_ONLY).addTracker("https://tracker.example/announce")
            .generate().entry().bencode()
        val instance = engine()
        val status = added(instance.addStopped(tracked, fixture.root.parentFile))
        val exported = requireNotNull(instance.exportTorrentFile(status.infoHash))
        // The same strict reader the rTorrent Add review uses must accept it.
        val preview = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(exported)
        assertEquals(status.infoHash, preview.infoHashV1)
        assertEquals(listOf("https://tracker.example/announce"), instance.trackerTiers(exported).first)
        assertTrue("Export must not change the transfer", instance.status(status.infoHash)!!.stopped)
        assertNull(instance.exportTorrentFile("d".repeat(40)))
    }

    @Test fun batchStartAndStopUseRealReadbackForEachSelectedTransfer() {
        val instance = engine()
        val ids = (1..2).map { n ->
            val parent = temp.newFolder("batch-$n")
            val root = File(parent, "Batch $n").apply { mkdirs() }
            File(root, "p.bin").writeBytes(ByteArray(20_000).also { Random(n.toLong()).nextBytes(it) })
            val torrent = TorrentBuilder().path(root).pieceSize(16 * 1024).generate().entry().bencode()
            added(instance.addStopped(torrent, parent)).infoHash
        }
        fun targets() = ids.map {
            io.github.gamesbyian.chunks.model.LocalBatchLifecycle.Target(it, instance.status(it)!!.stopped) }
        val started = io.github.gamesbyian.chunks.model.LocalBatchLifecycle.run(targets(), true) { h, s ->
            if (s) instance.resume(h).outcome else instance.pause(h).outcome }
        assertEquals(2, started.verified)
        assertTrue(ids.all { instance.status(it)?.stopped == false })
        val stopped = io.github.gamesbyian.chunks.model.LocalBatchLifecycle.run(targets(), false) { h, s ->
            if (s) instance.resume(h).outcome else instance.pause(h).outcome }
        assertEquals(2, stopped.verified)
        assertTrue(ids.all { instance.status(it)?.stopped == true })
    }
}
