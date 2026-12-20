package io.github.gamesbyian.chunks.engine

import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

class LocalVerifiedDeletionInstrumentedTest {
    @get:Rule val temp = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)

    @Test fun onlyTheReviewedSingleFileIsRemovedAfterFullNativeAndDiskChecks() {
        val place = temp.newFolder("payload").canonicalFile
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"))
        val content = ByteArray(32_769) { (it % 251).toByte() }
        val payload = File(place, "payload.bin").apply { writeBytes(content) }
        val canary = File(place, "foreign.bin").apply { writeText("untouched") }
        val bytes = TorrentBuilder().path(payload).pieceSize(16_384).flags(TorrentBuilder.V2_ONLY)
            .generate().entry().bencode()
        val owner = TorrentMetainfoReader.inspectV2(bytes).identity
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            val added = engine.addStoppedChecked(bytes, place, owner) as LocalAddResult.AddedStopped
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckStopped(added.status.infoHash).outcome)
            val row = requireNotNull(engine.exactStatus(owner))
            val approval = requireNotNull(engine.reviewVerifiedDeletion(row))
            assertEquals(owner, approval.identity)
            assertEquals(payload.absolutePath, approval.scope.files.single().path)
            assertEquals(content.size.toLong(), approval.scope.bytes)
            assertEquals(LocalDeleteDataDispatch.REFUSED, engine.removeWithDataIfMatching(
                row.infoHash, row.name, row.savePath, row.nativeReviewToken).dispatch)
            val digest = requireNotNull(owner.v2)
            val collision = owner.copy(v2 = digest.dropLast(1) + if (digest.last() == '0') '1' else '0')
            fun refused(review: LocalTransferStatus = row) {
                assertEquals(LocalDeleteDataDispatch.REFUSED, engine.removeVerifiedPayload(review, approval).dispatch)
                assertTrue(payload.exists())
                assertNotNull(engine.exactStatus(owner))
            }
            refused(row.copy(verifiedV2Identity = collision))
            refused(row.copy(nativeReviewToken = "stale"))
            val link = File(place, "shared")
            // Some app-private mounts refuse link(2) even within a directory.
            // Only creation can take this branch. Never swallow a failed refusal.
            val linked = try {
                Files.createLink(link.toPath(), payload.toPath())
                true
            } catch (error: java.nio.file.FileSystemException) {
                assertTrue(error is java.nio.file.AccessDeniedException ||
                    error.reason in setOf("Operation not permitted", "Permission denied", "Function not implemented",
                        "Operation not supported"))
                assertTrue(Files.notExists(link.toPath()))
                false
            }
            if (linked) {
                assertTrue(Files.isSameFile(link.toPath(), payload.toPath()))
                refused()
                Files.delete(link.toPath())
            }
            // Mandatory second backing change, even where the OS prohibits hard links.
            Files.move(payload.toPath(), link.toPath())
            Files.createSymbolicLink(payload.toPath(), link.toPath())
            refused()
            assertTrue(Files.isSymbolicLink(payload.toPath()))
            assertArrayEquals(content, link.readBytes())
            Files.delete(payload.toPath())
            Files.move(link.toPath(), payload.toPath())
            val part = File(place, ".${owner.legacyLocator()}.parts").apply { writeText("reserved") }
            refused()
            assertEquals("reserved", part.readText())
            Files.delete(part.toPath())
            val edited = content.clone().apply { this[lastIndex]++ }
            payload.writeBytes(edited)
            refused()
            assertArrayEquals(edited, payload.readBytes())
            val original = File(place, "retained")
            Files.move(payload.toPath(), original.toPath())
            payload.writeBytes(content)
            refused()
            val fresh = requireNotNull(engine.reviewVerifiedDeletion(row))
            val receipt = engine.removeVerifiedPayload(row, fresh)
            assertEquals(LocalDeleteDataDispatch.REQUESTED, receipt.dispatch)
            val deadline = System.nanoTime() + 15_000_000_000L
            while (receipt.payloadReadback() == LocalDeleteDataReadback.UNAVAILABLE && System.nanoTime() < deadline)
                Thread.sleep(50)
            assertEquals(LocalDeleteDataReadback.ABSENT, receipt.payloadReadback())
            assertEquals(1 to 0, engine.nativeDeletionAlertCounts())
            assertFalse(payload.exists())
            assertArrayEquals(edited, original.readBytes())
            assertEquals("untouched", canary.readText())
            assertEquals(LocalDeleteDataDispatch.REFUSED, engine.removeVerifiedPayload(row, fresh).dispatch)
        }
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            assertNull(engine.exactStatus(owner))
            assertFalse(payload.exists())
            assertEquals("untouched", canary.readText())
        }
    }

    @Test fun verifyEveryMemberAgainBeforeDeletingAnEntirePureV2Set() {
        val place = temp.newFolder("group").canonicalFile
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"))
        val folder = File(place, "folder").apply { check(mkdir()) }
        val a = File(folder, "a.bin").apply { writeBytes(kotlin.random.Random(55).nextBytes(32769)) }
        val b = File(folder, "nested/b.bin").apply { check(parentFile!!.mkdir()) }
        val bytes = kotlin.random.Random(72).nextBytes(49155)
        b.writeBytes(bytes)
        val meta = TorrentBuilder().path(folder).pieceSize(16384).flags(TorrentBuilder.V2_ONLY)
            .generate().entry().bencode()
        val owner = TorrentMetainfoReader.inspectV2(meta).identity
        val canary = File(place, "b.bin").apply { writeText("outside") }
        val retained = File(place, "retained")
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            val added = engine.addStoppedChecked(meta, place, owner) as LocalAddResult.AddedStopped
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckStopped(added.status.infoHash).outcome)
            val row = requireNotNull(engine.exactStatus(owner))
            val approval = requireNotNull(engine.reviewVerifiedDeletion(row))
            assertEquals(listOf(a.path, b.path), approval.scope.files.map { it.path })
            assertEquals(a.length() + b.length(), approval.scope.bytes)
            fun refuse() {
                assertEquals(LocalDeleteDataDispatch.REFUSED, engine.removeVerifiedPayload(row, approval).dispatch)
                assertTrue(a.exists() && b.exists())
                assertNotNull(engine.exactStatus(owner))
            }
            b.writeBytes(bytes.clone().apply { this[lastIndex]++ })
            assertNull(engine.reviewVerifiedDeletion(row))
            refuse()
            b.writeBytes(bytes)
            assertEquals(approval, engine.reviewVerifiedDeletion(row))
            Files.move(b.toPath(), retained.toPath())
            b.writeBytes(bytes)
            refuse()
            val fresh = requireNotNull(engine.reviewVerifiedDeletion(row))
            val receipt = engine.removeVerifiedPayload(row, fresh)
            assertEquals(LocalDeleteDataDispatch.REQUESTED, receipt.dispatch)
            val end = System.nanoTime() + 15_000_000_000L
            while (receipt.payloadReadback() == LocalDeleteDataReadback.UNAVAILABLE && System.nanoTime() < end)
                Thread.sleep(50)
            assertEquals(LocalDeleteDataReadback.ABSENT, receipt.payloadReadback())
            assertEquals(1 to 0, engine.nativeDeletionAlertCounts())
            assertEquals(LocalDeleteDataDispatch.REFUSED, engine.removeVerifiedPayload(row, fresh).dispatch)
        }
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            assertNull(engine.exactStatus(owner))
            assertFalse(a.exists())
            assertFalse(b.exists())
            assertArrayEquals(bytes, retained.readBytes())
            assertEquals("outside", canary.readText())
        }
    }
}
