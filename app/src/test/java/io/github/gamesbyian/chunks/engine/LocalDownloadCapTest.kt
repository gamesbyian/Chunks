package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalDownloadCapTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun independentCapsSurviveRestartAndStaleRegistrationsCannotChangeThem() {
        DesktopLibtorrent.ensureLoaded()
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"))
        val folder = temp.newFolder("downloads")
        val global = LocalRateLimits(524288, 8192)
        val caps = listOf(1024, 65536, LocalDownloadCap.MAX)
        val original = LocalTorrentEngine(config).use { engine ->
            engine.start()
            fun add(kind: Int): LocalFolderOwner {
                val file = temp.newFile("item-$kind").apply { writeBytes(ByteArray(65536) { kind.toByte() }) }
                val builder = TorrentBuilder().path(file).pieceSize(16384)
                if (kind == 0) builder.flags(TorrentBuilder.V1_ONLY)
                if (kind == 1) builder.flags(TorrentBuilder.V2_ONLY)
                val bytes = builder.generate().entry().bencode()
                val identity = TorrentMetainfoReader.reviewLocalFile(bytes).identity
                val added = if (kind == 0) engine.addStoppedChecked(bytes, folder)
                    else engine.addStoppedChecked(bytes, folder, identity)
                val row = (added as LocalAddResult.AddedStopped).status
                assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(row).outcome)
                return LocalFolderOwner(identity, row.nativeReviewToken, row.savePath)
            }
            val owners = caps.indices.map(::add)
            val first = requireNotNull(engine.downloadCap(owners.first()))
            assertEquals(global, engine.setRateLimits(global))
            assertEquals(LocalCapResult.REFUSED, engine.applyDownloadCap(first, 1024) { true })
            for ((index, owner) in owners.withIndex()) {
                val key = owner.identity.legacyLocator()
                assertTrue(engine.setUploadLimit(key, 3072L))
                val review = requireNotNull(engine.downloadCap(owner))
                assertEquals(0, review.bytes)
                assertEquals(global.downloadBytesPerSecond, review.sessionBytes)
                assertNull(engine.downloadCap(owner.copy(place = "/changed")))
                assertEquals(LocalCapResult.REFUSED, engine.applyDownloadCap(review, 1023) { true })
                assertEquals(LocalCapResult.REFUSED, engine.applyDownloadCap(review, caps[index]) { false })
                assertEquals(LocalCapResult.SAVED, engine.applyDownloadCap(review, caps[index]) { true })
                assertEquals(LocalCapResult.REFUSED, engine.applyDownloadCap(review, 1024) { true })
                val current = requireNotNull(engine.downloadCap(owner))
                assertEquals(caps[index], current.bytes)
                assertEquals(LocalCapResult.UNCHANGED, engine.applyDownloadCap(current, caps[index]) { true })
                assertEquals(3072, engine.uploadLimit(key))
                val before = requireNotNull(engine.reviewStoppedRates(owner))
                assertEquals(before.live, before.saved)
                assertEquals(LocalCapResult.REFUSED, engine.checkpointRates(owner, before) { true })
                assertTrue(engine.setUploadLimit(key, 4096L))
                val changed = requireNotNull(engine.reviewStoppedRates(owner))
                assertEquals(3072, changed.saved.uploadBytesPerSecond)
                assertEquals(4096, changed.live.uploadBytesPerSecond)
                assertEquals(LocalCapResult.REFUSED, engine.checkpointRates(owner.copy(token = "stale"), changed) { true })
                assertEquals(LocalCapResult.REFUSED, engine.checkpointRates(owner.copy(place = "/other"), changed) { true })
                assertEquals(LocalCapResult.REFUSED, engine.checkpointRates(owner, changed) { false })
                assertEquals(LocalCapResult.REFUSED, engine.checkpointRates(owner, changed.copy(saved = LocalRateLimits())) { true })
                var checks = 0
                assertEquals(LocalCapResult.REFUSED, engine.checkpointRates(owner, changed) { ++checks < 3 })
                assertEquals(changed, engine.reviewStoppedRates(owner))
                assertEquals(LocalCapResult.SAVED, engine.checkpointRates(owner, changed) { true })
                assertEquals(changed.live, engine.reviewStoppedRates(owner)?.saved)
                assertEquals(LocalCapResult.REFUSED, engine.checkpointRates(owner, changed) { true })
                assertTrue(requireNotNull(engine.status(key)).stopped)
            }
            assertEquals(global, engine.rateLimits())
            owners
        }
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            for ((index, old) in original.withIndex()) {
                assertNull(engine.downloadCap(old))
                assertNull(engine.reviewStoppedRates(old))
                assertEquals(4096, engine.uploadLimit(old.identity.legacyLocator()))
                val row = requireNotNull(engine.status(old.identity.legacyLocator()))
                val review = requireNotNull(engine.downloadCap(old.copy(token = row.nativeReviewToken)))
                assertEquals(caps[index], review.bytes)
                assertEquals(LocalCapResult.SAVED, engine.applyDownloadCap(review, 0) { true })
                assertEquals(0, engine.downloadCap(review.owner)?.bytes)
                assertTrue(row.stopped)
            }
        }
    }
}
