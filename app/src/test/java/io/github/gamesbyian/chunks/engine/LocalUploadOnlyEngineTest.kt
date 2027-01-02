package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.File
import java.net.InetSocketAddress
import java.util.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * O216 (NATIVE-ENGINE-CAPABILITIES): the person's own upload-only choice on the real native
 * engine, observed against a real seeding peer. While chosen, a connected transfer writes no
 * payload, through Stop/Start and a restart; a complete seed keeps delivering exact bytes; turning
 * it off clears the flag only when the engine holds nothing of its own, otherwise Start's
 * existing admission decides. The durable choice wins over a flag missing from resume data.
 */
class LocalUploadOnlyEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine(state: File? = null) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        allowMultipleConnectionsPerIp = true, stateDirectory = state)).also { it.start(); engines += it }

    private fun waitFor(timeoutMs: Long = 60_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for engine state")
            Thread.sleep(20)
        }
    }

    private class Payload(val root: File, val torrent: ByteArray, val bytes: ByteArray)

    private fun payload(name: String): Payload {
        val root = File(temp.newFolder("seed-$name"), name).apply { mkdirs() }
        val bytes = ByteArray(2 * 1024 * 1024).also { Random(name.hashCode().toLong()).nextBytes(it) }
        File(root, "video.bin").writeBytes(bytes)
        val torrent = TorrentBuilder().path(root).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        return Payload(root, torrent, bytes)
    }

    private fun seed(engine: LocalTorrentEngine, payload: Payload): String {
        val hash = (engine.addStopped(payload.torrent, payload.root.parentFile) as LocalAddResult.AddedStopped)
            .status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
        waitFor { engine.status(hash)?.state == LocalTransferState.SEEDING }
        assertTrue(engine.setUploadLimit(hash, 1024L * 1024))
        return hash
    }

    private fun addStopped(engine: LocalTorrentEngine, payload: Payload, destination: File) =
        (engine.addStopped(payload.torrent, destination) as LocalAddResult.AddedStopped).status.infoHash

    /**
     * Pointed at a live seed for a sampling window without receiving a single payload byte.
     * libtorrent itself drops a seed's connection to an upload-only peer (neither side wants
     * anything), so reachability is shown by [controlDownloads] against the same seed instead.
     */
    private fun assertNoPayloadFromSeed(engine: LocalTorrentEngine, hash: String, seeder: LocalTorrentEngine) {
        assertTrue(engine.connectPeer(hash, InetSocketAddress("127.0.0.1", seeder.listenPort())))
        val until = System.currentTimeMillis() + 4_000
        while (System.currentTimeMillis() < until) {
            val status = engine.status(hash)!!
            assertTrue("native flag stays set", status.uploadOnly)
            assertTrue("the choice is reported as the person's", status.uploadOnlyChosen)
            assertEquals("no verified payload", 0L, status.doneBytes)
            assertEquals("no payload received", 0L, status.payloadDownloadedBytes)
            Thread.sleep(100)
        }
    }

    /** An ordinary leecher of the same seed downloads within the window: the seed is reachable. */
    private fun controlDownloads(seeder: LocalTorrentEngine, payload: Payload) {
        val control = engine()
        val destination = temp.newFolder("control-${System.nanoTime()}")
        val hash = addStopped(control, payload, destination)
        assertEquals(LocalCommandOutcome.VERIFIED, control.resume(hash).outcome)
        assertTrue(control.connectPeer(hash, InetSocketAddress("127.0.0.1", seeder.listenPort())))
        waitFor(15_000) { (control.status(hash)?.payloadDownloadedBytes ?: 0) > 0 }
        control.close(); engines.remove(control)
    }

    private fun assertDownloads(engine: LocalTorrentEngine, hash: String, payload: Payload, destination: File) {
        waitFor(120_000) { engine.status(hash)?.progressPpm == 1_000_000 }
        assertTrue(engine.flushCompletedForLibraryRead(hash, timeoutMs = 30_000L))
        assertArrayEquals(payload.bytes, File(destination, "${payload.root.name}/video.bin").readBytes())
    }

    @Test fun refusesLinkedFoldersAndPreservesCompetingAndTemporaryFiles() {
        val dir = temp.newFolder("holds")
        val link = File(temp.root, "other")
        java.nio.file.Files.createSymbolicLink(link.toPath(), dir.toPath())
        val hash = "c".repeat(40)
        val id = TorrentIdentity(hash, null)
        val throughLink = LocalUploadOnlyIntents(link)
        assertTrue(throughLink.present(hash))
        assertEquals(null, throughLink.chosen(id))
        assertFalse(throughLink.record(id))
        assertTrue(dir.listFiles()!!.isEmpty())
        val tempFile = File(dir, "$hash.tmp").apply { writeText("unrelated") }
        val slot = File(dir, "$hash.upload-only")
        val competing = LocalUploadOnlyIntents(dir) {
            if (it == dir.parentFile) slot.writeText("other owner")
        }
        assertFalse(competing.record(id))
        assertFalse(competing.clear(id))
        assertEquals("other owner", slot.readText())
        assertEquals("unrelated", tempFile.readText())
    }

    @Test fun failedDirectorySyncNeverConfirmsARecordOrItsRetirement() {
        val dir = temp.newFolder("sync")
        val owner = TorrentIdentity("d".repeat(40), "e".repeat(64))
        val failing = LocalUploadOnlyIntents(dir) {
            if (it == dir) throw java.io.IOException("sync unavailable")
        }
        assertFalse(failing.record(owner))
        assertFalse(failing.record(owner))
        val reopened = LocalUploadOnlyIntents(dir)
        assertEquals(true, reopened.chosen(owner))
        assertTrue(reopened.record(owner))
        assertFalse(failing.clear(owner))
        assertFalse(failing.clear(owner))
        assertTrue(reopened.clear(owner))
        assertEquals(false, reopened.chosen(owner))
    }

    @Test fun differentOwnerAtOneLocatorKeepsTheHoldButCannotChangeTheChoice() {
        val dir = temp.newFolder("exact-holds")
        val digest = "a".repeat(64)
        val prefix = digest.take(40)
        val original = TorrentIdentity(null, digest)
        val slot = LocalUploadOnlyIntents(dir)
        assertTrue(slot.record(original))
        val reopened = LocalUploadOnlyIntents(dir)
        for (other in listOf(TorrentIdentity(prefix, null), TorrentIdentity(prefix, digest),
                TorrentIdentity(null, prefix + "b".repeat(24)))) {
            assertEquals(null, reopened.chosen(other))
            assertEquals(false, reopened.record(other))
            assertEquals(false, reopened.clear(other))
            assertEquals(true, reopened.chosen(original))
        }
        assertTrue(reopened.clear(original))
        assertTrue(reopened.record(prefix))
        assertEquals(null, reopened.chosen(original))
        assertEquals(false, reopened.clear(original))
        val file = dir.listFiles()!!.single()
        file.writeText("broken")
        assertTrue(reopened.present(prefix))
        assertEquals(null, reopened.chosen(TorrentIdentity(prefix, null)))
        assertEquals(false, reopened.clear(TorrentIdentity(prefix, null)))
        assertEquals("broken", file.readText())
    }

    @Test fun refusedWithoutATransferAndConfirmedOnlyByReadback() {
        val leecher = engine()
        assertEquals(LocalUploadOnlyOutcome.NOT_FOUND, leecher.setUploadOnly("c".repeat(40), true))
        val payload = payload("Readback")
        val hash = addStopped(leecher, payload, temp.newFolder("readback"))
        assertEquals(false to false, leecher.uploadOnlyFlags(hash))
        assertEquals(LocalUploadOnlyOutcome.APPLIED, leecher.setUploadOnly(hash, true))
        assertEquals(true to true, leecher.uploadOnlyFlags(hash))
    }

    @Test fun aChosenTransferReceivesNothingThroughStopAndStartUntilTurnedOff() {
        val shared = payload("Chosen")
        val seeder = engine()
        seed(seeder, shared)
        val leecher = engine()
        val destination = temp.newFolder("chosen")
        val hash = addStopped(leecher, shared, destination)
        assertEquals(LocalUploadOnlyOutcome.APPLIED, leecher.setUploadOnly(hash, true))
        // Start ends the engine's own path hold, not the person's choice.
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(hash).outcome)
        controlDownloads(seeder, shared)
        assertNoPayloadFromSeed(leecher, hash, seeder)
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.pause(hash).outcome)
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(hash).outcome)
        assertNoPayloadFromSeed(leecher, hash, seeder)

        // Running with no engine hold: off clears the native flag and downloading resumes.
        assertEquals(LocalUploadOnlyOutcome.APPLIED, leecher.setUploadOnly(hash, false))
        assertEquals(false to false, leecher.uploadOnlyFlags(hash))
        assertTrue(leecher.connectPeer(hash, InetSocketAddress("127.0.0.1", seeder.listenPort())))
        assertDownloads(leecher, hash, shared, destination)
    }

    @Test fun aCompleteSeedKeepsDeliveringExactBytesWhileUploadOnly() {
        val shared = payload("Seed")
        val seeder = engine()
        val hash = seed(seeder, shared)
        assertEquals(LocalUploadOnlyOutcome.APPLIED, seeder.setUploadOnly(hash, true))
        val leecher = engine()
        val destination = temp.newFolder("from-upload-only")
        val leech = addStopped(leecher, shared, destination)
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(leech).outcome)
        assertTrue(leecher.connectPeer(leech, InetSocketAddress("127.0.0.1", seeder.listenPort())))
        assertDownloads(leecher, leech, shared, destination)
        waitFor(15_000) { peerDelivered(leecher.status(leech), seeder.status(hash), shared.bytes.size.toLong()) }
        assertEquals(true to true, seeder.uploadOnlyFlags(hash))
        assertEquals("the seed's payload is untouched", shared.bytes.toList(),
            File(shared.root, "video.bin").readBytes().toList())
    }

    @Test fun turningOffAStoppedTransferLeavesTheEngineHoldToStart() {
        val shared = payload("Held")
        val seeder = engine()
        seed(seeder, shared)
        val leecher = engine()
        val destination = temp.newFolder("held")
        val hash = addStopped(leecher, shared, destination)
        assertEquals(LocalUploadOnlyOutcome.APPLIED, leecher.setUploadOnly(hash, true))
        assertEquals(LocalUploadOnlyOutcome.OFF_HELD, leecher.setUploadOnly(hash, false))
        assertEquals("the flag stays until Start's admission", true to false, leecher.uploadOnlyFlags(hash))
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(hash).outcome)
        assertEquals(false to false, leecher.uploadOnlyFlags(hash))
        assertTrue(leecher.connectPeer(hash, InetSocketAddress("127.0.0.1", seeder.listenPort())))
        assertDownloads(leecher, hash, shared, destination)
    }

    @Test fun theChoiceSurvivesARestartAndOutranksAFlagMissingFromResumeData() {
        val shared = payload("Restart")
        val seeder = engine()
        seed(seeder, shared)
        val state = temp.newFolder("state")
        val destination = temp.newFolder("restart")
        val first = engine(state)
        val hash = addStopped(first, shared, destination)
        assertEquals(LocalUploadOnlyOutcome.APPLIED, first.setUploadOnly(hash, true))
        first.close(); engines.remove(first)

        val second = engine(state)
        waitFor { second.status(hash) != null }
        assertEquals(true to true, second.uploadOnlyFlags(hash))
        assertEquals(LocalCommandOutcome.VERIFIED, second.resume(hash).outcome)
        controlDownloads(seeder, shared)
        assertNoPayloadFromSeed(second, hash, seeder)
        assertEquals(LocalCommandOutcome.VERIFIED, second.pause(hash).outcome)
        // A paused handle remembers its peer. The explicit OFF + Start below permits
        // downloads, so retire the seed before constructing the flag-missing snapshot.
        // Otherwise legitimate bytes can already be in the checkpoint at restart.
        seeder.close()
        engines.remove(seeder)
        assertEquals(LocalUploadOnlyOutcome.OFF_HELD, second.setUploadOnly(hash, false))
        assertEquals(LocalCommandOutcome.VERIFIED, second.resume(hash).outcome)
        assertEquals(false to false, second.uploadOnlyFlags(hash))
        assertEquals(LocalCommandOutcome.VERIFIED, second.pause(hash).outcome)
        val checkpoint = requireNotNull(second.status(hash))
        assertEquals("no verified payload before checkpoint", 0L, checkpoint.doneBytes)
        assertEquals("no downloaded payload before checkpoint", 0L, checkpoint.payloadDownloadedBytes)
        assertTrue(second.saveResumeDataFor(hash))
        second.close(); engines.remove(second)
        // Simulate the durable choice reaching disk before the native flag.
        assertTrue(LocalUploadOnlyIntents(File(state, "upload-only")).record(hash))

        val third = engine(state)
        waitFor { third.status(hash) != null }
        assertEquals(true to true, third.uploadOnlyFlags(hash))
        // A list reads the choices in one look and must agree with the single row.
        assertEquals(listOf(true), third.list().map { it.uploadOnlyChosen })
        assertEquals(listOf(true), requireNotNull(third.completePolicyInventory()).map { it.uploadOnlyChosen })
        assertEquals(LocalCommandOutcome.VERIFIED, third.resume(hash).outcome)
        val restartedSeed = engine()
        assertEquals(hash, seed(restartedSeed, shared))
        controlDownloads(restartedSeed, shared)
        assertNoPayloadFromSeed(third, hash, restartedSeed)

        // Removing the transfer keeps its files and ends the choice.
        assertTrue(third.removeKeepingData(hash))
        assertEquals(false, LocalUploadOnlyIntents(File(state, "upload-only")).present(hash))
    }
}
