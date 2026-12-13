package io.github.gamesbyian.chunks

import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test
import org.libtorrent4j.TorrentBuilder

class FullIdentityFileAccessInstrumentedTest {
    @Test fun pureV2FileAccessRequiresExactReview() = exercise(true)
    @Test fun hybridFileAccessRequiresExactReview() = exercise(false)

    private fun exercise(pure: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val policy = TransferPrivacyPolicyStore(context)
        val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val previous = policy.mode(scope)
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "full-access").toFile()
        try {
            assertTrue(policy.setMode(scope, TransferLockMode.NEVER, true))
            val bytes = ByteArray(67_123) { it.toByte() }
            val file = File(root, "verified.bin").apply { writeBytes(bytes) }
            val torrent = TorrentBuilder().path(file).pieceSize(16_384)
                .apply { if (pure) flags(TorrentBuilder.V2_ONLY) }.generate().entry().bencode()
            val owner = TorrentMetainfoReader.inspectV2(torrent).identity
            val full = requireNotNull(owner.v2)
            val wrong = owner.copy(v2 = full.dropLast(1) + if (full.last() == '0') "1" else "0")
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = File(root, "state"))
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                val added = engine.addStoppedChecked(torrent, root, owner) as LocalAddResult.AddedStopped
                engine.setVerifiedStarted(owner, added.status.nativeReviewToken, true)
                val key = owner.legacyLocator()
                val deadline = System.nanoTime() + 30_000_000_000L
                while (engine.status(key)?.state != LocalTransferState.SEEDING) {
                    if (System.nanoTime() >= deadline) fail("No verified seed")
                    Thread.sleep(100)
                }
                val local = EnvironmentSnapshots.LOCAL
                val expected = UnifiedTransferObservations.fromLocal(local, requireNotNull(engine.exactStatus(owner)))
                val review = requireNotNull(LocalFileInspection.review(engine, key))
                val row = review.files.single()
                assertTrue(review.matchesOwner(expected))
                assertFalse(review.matchesOwner(null))
                assertFalse(review.matchesOwner(expected.copy(key = UnifiedTransferKey.of(local, key))))
                assertFalse(review.matchesOwner(expected.copy(key = UnifiedTransferKey.verified(local, wrong))))
                assertFalse(review.matchesOwner(expected.copy(localRegistration = "changed")))
                assertFalse(review.matchesOwner(expected.copy(reportedSaveFolder = root.parent)))
                val stale = review.copy(verifiedV2Identity = wrong)
                assertFalse(review.sameOwner(stale))
                assertTrue(LocalFileInspection.inspect(engine, stale, row) is LocalFileInspection.Outcome.Refused)
                assertNull(LocalPayloadAccess.prepare(context, engine, stale, row) { false })
                val inspected = LocalFileInspection.inspect(engine, review, row) as LocalFileInspection.Outcome.Observed
                assertEquals(MessageDigest.getInstance("SHA-256").digest(bytes).toHexString(), inspected.sha256)
                val prepared = requireNotNull(LocalPayloadAccess.prepare(context, engine, review, row) { false })
                val uri = requireNotNull(LocalPayloadAccess.issue(context, prepared))
                try {
                    assertFalse(uri.toString().contains(key))
                    val received = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                    assertArrayEquals(bytes, received)
                } finally { LocalPayloadAccess.revoke(context, uri) }
            }
        } finally {
            policy.setMode(scope, previous, true)
            root.deleteRecursively()
        }
    }


    @Test fun previewGrantsOnlyOneIncompleteFileAndChecksBytesForAnotherUid() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val recipient = InstrumentationRegistry.getInstrumentation().context.packageName
        val policy = TransferPrivacyPolicyStore(context)
        val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val previous = policy.mode(scope)
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "full-preview").toFile()
        try {
            assertTrue(policy.setMode(scope, TransferLockMode.NEVER, true))
            val bytes = kotlin.random.Random(921).nextBytes(2 * 1024 * 1024)
            val file = File(root, "partial.bin").apply { writeBytes(bytes) }
            val torrent = TorrentBuilder().path(file).pieceSize(65_536)
                .flags(TorrentBuilder.V2_ONLY).generate().entry().bencode()
            val owner = TorrentMetainfoReader.inspectV2(torrent).identity
            // A missing final piece keeps the job incomplete without a network peer.
            file.writeBytes(bytes.copyOf().apply { this[lastIndex]++ })
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = File(root, "state"))
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                val added = engine.addStoppedChecked(torrent, root, owner) as LocalAddResult.AddedStopped
                val key = owner.legacyLocator()
                engine.setVerifiedStarted(owner, added.status.nativeReviewToken, true)
                val deadline = System.nanoTime() + 30_000_000_000L
                while (engine.status(key)?.state != LocalTransferState.DOWNLOADING || engine.hasVerifiedPiece(key, 0) != true) {
                    if (System.nanoTime() >= deadline) fail("Missing partial registration")
                    Thread.sleep(100)
                }
                val row = requireNotNull(engine.files(key)).single()
                assertTrue(row.doneBytes in 1L until row.sizeBytes)
                val prepared = requireNotNull(LocalPreviewAccess.prepare(context, engine, key, row))
                val uri = requireNotNull(LocalPreviewAccess.issue(context, prepared))
                assertNull(LocalPreviewAccess.issue(context, prepared))
                try {
                    assertEquals("refused", externalRead(context, uri, recipient, "preview-private"))
                    context.grantUriPermission(recipient, uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    val expected = MessageDigest.getInstance("SHA-256").digest(bytes.copyOfRange(8193, 8225)).toHexString()
                    assertEquals(expected, externalRead(context, uri, recipient, "preview-granted"))
                    LocalPreviewAccess.revoke(context, uri)
                    assertEquals("refused", externalRead(context, uri, recipient, "preview-revoked"))
                } finally { LocalPreviewAccess.revoke(context, uri) }
            }
        } finally {
            policy.setMode(scope, previous, true)
            root.deleteRecursively()
        }
    }
}
