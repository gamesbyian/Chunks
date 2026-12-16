package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.engine.ResumeHostOsShadow
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.snapshots.LocalBep52Restore.Outcome
import java.io.File
import java.nio.file.Files
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test
import org.libtorrent4j.TorrentBuilder

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalBep52RestoreEngineTest {
    @Test fun pureV2ReceiptSurvivesRestartButNotFolderReplacement() = restore(true)
    @Test fun hybridReceiptSurvivesRestartButNotFolderReplacement() = restore(false)
    @Test fun changedFolderAfterClaimNeverReachesNativeAdd() = restore(false, swap = true)
    @Test fun changedClaimNeverReachesNativeAdd() = restore(true, corrupt = 1)
    @Test fun changedSettlementCannotConfirmStoppedRegistration() = restore(false, corrupt = 2)

    private fun restore(pure: Boolean, swap: Boolean = false, corrupt: Int = 0) {
        DesktopLibtorrent.ensureLoaded()
        val root = Files.createTempDirectory("restore").toFile().canonicalFile
        try {
            val payload = File(root, "sample.bin").apply { writeBytes(ByteArray(65_537) { it.toByte() }) }
            val metadata = TorrentBuilder().path(payload).pieceSize(16_384)
                .apply { if (pure) flags(TorrentBuilder.V2_ONLY) }.generate().entry().bencode()
            val id = TorrentMetainfoReader.inspectV2(metadata).identity
            val status = LocalTransferStatus(id.legacyLocator(), payload.name, LocalTransferState.DOWNLOADING,
                true, 0, payload.length(), 0, 0, 0, 0, savePath = "/historical", error = null,
                nativeReviewToken = "old-device", verifiedV2Identity = id)
            val capture = LocalResumeMetainfoSourceV1.capture(root, listOf(status), Instant.EPOCH) { metadata }
            val archive = SnapshotManifestV1.decode(capture.toArchive())
            val row = archive.manifest.bep52.single()
            val empty = LocalBep52Restore.Review(archive, row, emptyList(), 1L)
            val folder = File(root, "chosen").apply { check(mkdir()) }
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = File(root, "state"))
            fun replace() {
                Files.move(folder.toPath(), File(root, "previous").toPath())
                check(folder.mkdir())
            }
            var writes = 0
            val journal = object : SnapshotRestoreJournalV1.Store {
                var record: String? = null
                override fun read(key: String) = record
                override fun compareAndCommit(key: String, expected: String?, value: String): Boolean {
                    check(record == expected)
                    writes++
                    record = if (writes == corrupt) "changed" else value
                    if (swap) replace()
                    return true
                }
            }
            val target = "1".repeat(64)
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                fun send() = LocalBep52Restore.execute(empty, engine, journal, target, folder, false)
                assertEquals(if (swap || corrupt != 0) Outcome.UNKNOWN else Outcome.VERIFIED, send())
                assertEquals(if (swap || corrupt == 1) 0 else 1, engine.list().size)
                assertEquals(Outcome.BLOCKED, send())
                assertEquals(if (swap || corrupt == 1) 1 else 2, writes)
            }
            if (swap || corrupt != 0) return
            LocalTorrentEngine(config).use { cold ->
                cold.start()
                val seen = cold.list().map(SnapshotRestorePreviewV1::observe)
                val review = LocalBep52Restore.Review(archive, row, seen, 2)
                fun inspect() = LocalBep52Restore.execute(review, cold, journal, target, folder, true)
                assertEquals(Outcome.VERIFIED, inspect())
                replace()
                assertEquals(Outcome.NO_RECORD, inspect())
                assertEquals(2, writes)
            }
        } finally { check(root.deleteRecursively()) }
    }
}
