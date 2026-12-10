package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.MagnetDraftCheck
import io.github.gamesbyian.chunks.model.SelectiveMagnet
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.net.InetSocketAddress
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.libtorrent4j.TorrentBuilder

/** One exact selection and independent file readback for both native engine packages. */
internal fun verifySelectiveMagnetTransfer(
    work: File,
    engine: () -> LocalTorrentEngine,
    await: (() -> Boolean) -> Unit,
    readback: (File, ByteArray) -> Unit
) {
    val seedFolder = File(work, "seed/Selective fixture").apply { check(mkdirs()) }
    val pieceSize = 16 * 1024
    val first = ByteArray(4 * pieceSize).also { Random(41).nextBytes(it) }
    val skipped = ByteArray(4 * pieceSize).also { Random(42).nextBytes(it) }
    val last = ByteArray(4 * pieceSize).also { Random(43).nextBytes(it) }
    val fixtures = linkedMapOf("first.bin" to first, "middle.bin" to skipped, "third.bin" to last)
    fixtures.forEach { (name, bytes) -> File(seedFolder, name).writeBytes(bytes) }
    val torrent = TorrentBuilder().path(seedFolder).pieceSize(pieceSize).flags(TorrentBuilder.V1_ONLY)
        .generate().entry().bencode()
    val preview = TorrentMetainfoReader.preview(torrent)
    val originalFiles = SelectiveMagnet.files(preview).sortedBy { it.index }
    assertEquals(3, originalFiles.size)
    val selectedFiles = listOf(originalFiles.first(), originalFiles.last())
    val selected = selectedFiles.map { it.path.substringAfterLast('/') }.toSet()
    val selectedIndexes = selectedFiles.map(SelectiveMagnet.File::index).toSet()
    val skippedName = originalFiles[1].path.substringAfterLast('/')
    val outgoing = requireNotNull(SelectiveMagnet.prepare(preview, selectedIndexes))
    val incoming = MagnetDraftCheck.inspect(outgoing) as MagnetDraftCheck.Valid
    assertTrue(incoming.includesFileSelectionHint)
    assertEquals(outgoing, incoming.normalized)

    val seed = engine().also { it.setDhtEnabled(false) }
    val seeded = (seed.addStopped(torrent, requireNotNull(seedFolder.parentFile)) as LocalAddResult.AddedStopped).status
    assertEquals(incoming.infoHash, seeded.infoHash)
    assertEquals(LocalCommandOutcome.VERIFIED, seed.resume(seeded.infoHash).outcome)
    await { seed.status(seeded.infoHash)?.state == LocalTransferState.SEEDING }
    val place = File(work, "selected").apply { check(mkdirs()) }
    val receiver = engine().also { it.setDhtEnabled(false) }
    val receiving = (receiver.addMagnet(incoming.normalized, place,
        listOf(InetSocketAddress("127.0.0.1", seed.listenPort())), autoStartAfterMetadata = false)
        as LocalAddResult.FetchingMetadata).status
    val hash = receiving.infoHash
    await { receiver.status(hash)?.let { it.metadataKnown && it.stopped } == true }
    val receivedFiles = requireNotNull(receiver.files(hash))
    assertEquals(selected, receivedFiles.filter { it.wanted }.map { it.path.substringAfterLast('/') }.toSet())
    assertTrue("Metadata review has no downloaded payload", receivedFiles.all { it.doneBytes == 0L })
    assertEquals(LocalCommandOutcome.VERIFIED, receiver.resume(hash).outcome)
    await { receiver.status(hash)?.progressPpm == 1_000_000 }
    assertTrue(receiver.flushCompletedForLibraryRead(hash, 20_000L))
    for (name in selected) {
        readback(File(place, "Selective fixture/$name"), fixtures.getValue(name))
    }
    val omitted = requireNotNull(receiver.files(hash)).single { it.path.substringAfterLast('/') == skippedName }
    assertEquals(0L, omitted.doneBytes)
    assertTrue("The skipped file did not receive any bytes", File(place, "Selective fixture/$skippedName").length() == 0L)
    fixtures.forEach { (name, bytes) -> assertArrayEquals(bytes, File(seedFolder, name).readBytes()) }
}
