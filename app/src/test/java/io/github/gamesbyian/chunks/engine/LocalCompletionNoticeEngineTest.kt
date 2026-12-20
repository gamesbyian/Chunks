package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalCompletionWatches
import io.github.gamesbyian.chunks.observeCompletion
import java.io.File
import java.net.InetSocketAddress
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

class LocalCompletionNoticeEngineTest {
    @get:Rule val temp = TemporaryFolder()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()

    private fun engine(address: String) = LocalTorrentEngine(LocalEngineConfig(
        listenInterfaces = "$address:0", allowMultipleConnectionsPerIp = true, minReconnectSeconds = 1,
        peerTuning = LocalPeerTuning(minimumKiB = 4, maximumKiB = 16, bufferFactor = 1)
    )).also { it.start() }

    @Test fun verifiedPeerBytesTriggerOneNoticeForTheCurrentNativeSelection() = exercise(false)

    @Test fun copiedDeliveryPreferenceOffersReviewOnlyAfterVerifiedPeerBytes() = exercise(true)

    @Test fun collectionPlacementRequiresActualNativePieceVerification() = exercise(false, true)

    @Test fun withdrawnPlacementStillNotifiesAfterVerifiedPeerBytes() = exercise(false, withdraw = true)

    private fun exercise(copySettings: Boolean, place: Boolean = false, withdraw: Boolean = false) {
        val bytes = Random(42).nextBytes(512 * 1024)
        val source = temp.newFile("notice.bin").apply { writeBytes(bytes) }
        val torrent = TorrentBuilder().path(source).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val output = temp.newFolder("download")
        engine("127.0.0.2").use { seed ->
            engine("127.0.0.1").use { device ->
                val seedHash = (seed.addStopped(torrent, source.parentFile!!) as LocalAddResult.AddedStopped).status.infoHash
                seed.resume(seedHash)
                await("verified seeder") { seed.status(seedHash)?.state == LocalTransferState.SEEDING }
                val added = (device.addStopped(torrent, output) as LocalAddResult.AddedStopped).status
                assertEquals(seedHash, added.infoHash)
                assertEquals(LocalCommandOutcome.VERIFIED, device.resume(seedHash).outcome)
                await("running download before peer connect") {
                    device.status(seedHash)?.let { LocalCompletionWatches.canWatch(it) } == true
                }
                val initial = device.observeCompletion(seedHash, added.nativeReviewToken)
                assertNotNull(initial)
                requireNotNull(initial)
                assertFalse(initial.verifiedFilesComplete)
                assertEquals(1, initial.nonemptyFiles)
                assertEquals(0, initial.verifiedNonempty)
                val watches = LocalCompletionWatches()
                val collection = if (place || withdraw) LocalCompletionWatches.CollectionAction("Linux", 1) else null
                assertTrue(watches.watch(initial.status, initial.selectedFiles, collection = collection))
                if (withdraw) {
                    val reviewed = requireNotNull(watches.reviewRule(watches.centre.value.single().id))
                    assertFalse(watches.withdrawCollection(reviewed.copy(selectedFiles = 99)))
                    assertTrue(watches.withdrawCollection(reviewed))
                    assertFalse(watches.withdrawCollection(reviewed))
                    val kept = requireNotNull(watches.reviewRule(watches.centre.value.single().id))
                    assertEquals(reviewed.copy(id = kept.id, collection = null), kept)
                    assertFalse(watches.withdrawCollection(kept))
                }
                val placements = mutableListOf<LocalCompletionWatches.Placement>()
                if (copySettings) {
                    val other = temp.newFile("other.bin").apply { writeBytes(Random(100).nextBytes(32768)) }
                    val definition = TorrentBuilder().path(other).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
                        .generate().entry().bencode()
                    val second = (device.addStopped(definition, output) as LocalAddResult.AddedStopped).status
                    assertEquals(LocalCommandOutcome.VERIFIED, device.resume(second.infoHash).outcome)
                    await("second active rule") {
                        device.status(second.infoHash)?.let { LocalCompletionWatches.canWatch(it) } == true
                    }
                    val observation = requireNotNull(device.observeCompletion(second.infoHash, second.nativeReviewToken))
                    assertTrue(watches.watch(observation.status, observation.selectedFiles,
                        LocalCompletionWatches.Rule("Source", offerHandoff = true)))
                    val reviewed = requireNotNull(watches.reviewRule(watches.centre.value.single { it.activeName == "Source" }.id))
                    val targets = watches.copyTargets(reviewed)
                    assertEquals(1, targets.size)
                    assertTrue(watches.copySettings(reviewed, targets))
                    assertFalse(watches.copySettings(reviewed, targets))
                    assertEquals(reviewed, watches.reviewRule(reviewed.id))
                }
                val calls = ArrayList<Int>()
                fun poll() = watches.observe(device.list(), { device.observeCompletion(it.hash, it.generation) },
                    queuePlacement = { placements.add(it) }) {
                    calls += it
                    true
                }
                poll()
                assertTrue(calls.isEmpty())
                assertTrue(placements.isEmpty())
                device.connectPeer(seedHash, InetSocketAddress("127.0.0.2", seed.listenPort()))
                await("piece-verified completion") { poll(); calls.isNotEmpty() }
                poll()
                assertEquals(listOf(1), calls)
                val verified = requireNotNull(device.observeCompletion(seedHash, added.nativeReviewToken))
                assertEquals(1, verified.verifiedNonempty)
                assertEquals(null, device.observeCompletion(seedHash, "different generation"))
                if (withdraw) assertTrue(placements.isEmpty())
                if (place) {
                    val request = placements.single()
                    assertEquals(collection, request.action)
                    assertEquals(LocalCompletionWatches.key(initial.status), request.key)
                    assertTrue(request.evidence.verifiedFilesComplete)
                    assertEquals(initial.selectedFiles, request.evidence.selectedFiles)
                } else assertEquals(copySettings, watches.centre.value.single {
                    it.outcome == LocalCompletionWatches.Outcome.DELIVERED
                }.offerHandoff)
                assertArrayEquals(bytes, File(output, source.name).readBytes())
                println("CHUNKS_LOCAL_COMPLETION_NOTICE: notices=1 verified_bytes=${bytes.size}")
            }
        }
    }

    private fun await(label: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 30_000_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(100)
        }
        error("Timed out waiting for $label")
    }
}
