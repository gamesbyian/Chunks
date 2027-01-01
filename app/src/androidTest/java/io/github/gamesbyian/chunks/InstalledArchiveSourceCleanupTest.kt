package io.github.gamesbyian.chunks

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalExclusiveRename
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

/**
 * O054 on Android: after a RAR group of a stopped, seeded Local transfer is extracted through the
 * real owned-Downloads publication (a stand-in decoder writes one known member), "Delete archive
 * after extraction" finds that exact verified publication from freshly hashed volumes, deletes
 * only the volumes, keeps the transfer's other file and the extracted file, and the volumes stay
 * skipped after a cold engine reopen. A group without a verified extraction is not eligible.
 */
@RunWith(AndroidJUnit4::class)
class InstalledArchiveSourceCleanupTest {
    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    /** The receipt keeps only code locations, so each refusal fails on its own line. */
    private fun expectEligible(check: LocalArchiveSourceCleanup.Check): LocalArchiveSourceCleanup.Check.Eligible {
        if (check is LocalArchiveSourceCleanup.Check.Eligible) return check
        val reason = (check as LocalArchiveSourceCleanup.Check.NotEligible).reason
        when {
            "Stop the transfer" in reason -> fail(reason)
            "No verified extraction" in reason -> fail(reason)
            "receipt could not be read" in reason -> fail(reason)
            "changed" in reason -> fail(reason)
            "cannot be found" in reason -> fail(reason)
            "linked elsewhere" in reason -> fail(reason)
            "complete file" in reason -> fail(reason)
            "could not be read" in reason -> fail(reason)
            "Only a complete" in reason -> fail(reason)
            "cannot be confirmed" in reason -> fail(reason)
            else -> fail(reason)
        }
        throw AssertionError(reason)
    }

    @Test fun verifiedExtractionAllowsDeletingOnlyItsExactVolumesAndTheyStaySkipped() = journey(hybrid = false, single = false)

    @Test fun oneVolumeOfAHybridTransferIsCheckedAndDeletedUnderItsFullIdentity() = journey(hybrid = true, single = true)

    /** The app stops after the skip, with one volume already gone; the rest is finished after reopening. */
    @Test fun anInterruptedDeletionIsCheckedAgainAndFinishedAfterReopening() =
        journey(hybrid = false, single = false, interrupted = true)

    /** The same volumes and owner in Downloads/Chunks Downloads, through Android's shared-storage layer. */
    @Test fun aHybridTransferInSharedDownloadsDeletesOnlyItsOwnExtractedVolumes() =
        journey(hybrid = true, single = false, shared = true)

    private fun journey(hybrid: Boolean, single: Boolean, interrupted: Boolean = false, shared: Boolean = false) {
        val names = if (single) listOf("release.rar") else listOf("release.part1.rar", "release.part2.rar")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val home = if (!shared) context.filesDir else LocalDownloadPlaces.choices(context)
            .single { it.place.kind == LocalPlaceKind.PUBLIC_DOWNLOADS }
            .also { assertEquals("shared Downloads is writable here", null, it.failure) }.place.root.apply { mkdirs() }
        val place = Files.createTempDirectory(home.toPath(), "archive-cleanup-").toFile()
        val state = Files.createTempDirectory(context.cacheDir.toPath(), "archive-cleanup-state-").toFile()
        val source = File(context.cacheDir, "archive-cleanup-source-${System.nanoTime()}/Release")
        source.mkdirs()
        val part1 = Random(541).nextBytes(64 * 1024 + 17)
        val part2 = Random(542).nextBytes(40 * 1024 + 5)
        val sample = Random(543).nextBytes(120 * 1024 + 9)
        val parts = listOf(part1, part2).take(names.size)
        names.zip(parts).forEach { (name, bytes) -> File(source, name).writeBytes(bytes) }
        File(source, "release.sample.bin").writeBytes(sample)
        val definition = TorrentBuilder().path(source).pieceSize(16 * 1024)
            .apply { if (!hybrid) flags(TorrentBuilder.V1_ONLY) }.generate().entry().bencode()
        source.copyRecursively(File(place, "Release"))
        val member = "release-notes-${System.nanoTime()}.txt"
        val extracted = "Extracted notes for O054\n".toByteArray()
        fun engine() = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = state)).also { it.start() }
        fun wait(timeoutMs: Long, condition: () -> Boolean) {
            val end = System.currentTimeMillis() + timeoutMs
            while (!condition()) {
                assertTrue("timed out", System.currentTimeMillis() < end)
                Thread.sleep(100)
            }
        }
        var opened: LocalTorrentEngine? = engine()
        var reopened: LocalTorrentEngine? = null
        var output: android.net.Uri? = null
        try {
            val device = requireNotNull(opened)
            val identity = if (hybrid) io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(definition).identity else null
            val added = ((if (identity == null) device.addStoppedChecked(definition, place)
                else device.addStoppedChecked(definition, place, identity)) as LocalAddResult.AddedStopped).status
            val hash = added.infoHash
            assertEquals(LocalCommandOutcome.VERIFIED, device.setRegisteredStarted(added, true).outcome)
            wait(30_000) { device.status(hash)?.state == LocalTransferState.SEEDING }
            assertEquals(LocalCommandOutcome.VERIFIED, device.setRegisteredStarted(added, false).outcome)
            wait(10_000) { device.readStoppedFilePriorities(hash, identity) != null }
            val review = requireNotNull(LocalArchiveInventory.review(device, hash))
            assertEquals(identity, review.full)
            val group = review.candidates.single()

            // Before any extraction the group is not eligible.
            val before = LocalArchiveSourceCleanup.check(context, device, review, group)
            assertTrue("$before", before is LocalArchiveSourceCleanup.Check.NotEligible)

            val worker = LocalRarDownloadsExtraction.Worker { _, inputs, stage, _ ->
                assertEquals(parts.map { it.size.toLong() }, inputs.map { it.size })
                FileOutputStream(stage.fileDescriptor).use { it.write(extracted) }
                "${extracted.size}:$member:${sha256(extracted)}\n"
            }
            val published = LocalRarDownloadsExtraction.extract(context, device, review, group, context.cacheDir, worker) { true }
            output = (published as? LocalRarDownloadsExtraction.Outcome.Published)?.receipt?.uri
            assertTrue("$published", published is LocalRarDownloadsExtraction.Outcome.Published)

            // Each precondition of the check on its own line in the receipt.
            assertTrue("still stopped", device.status(hash)?.stopped == true)
            assertTrue("priority review offered", device.readStoppedFilePriorities(hash, identity) != null)
            for (volume in group.volumes) {
                val path = File(review.savePath).toPath().resolve(volume.file.path)
                val seen = LocalExclusiveRename.observe(path)
                assertTrue("present ${volume.file.path}", Files.exists(path, LinkOption.NOFOLLOW_LINKS))
                assertTrue("observed ${volume.file.path}", seen != null)
                assertEquals("links ${volume.file.path}", 1, seen!!.links)
                assertEquals("size ${volume.file.path}", volume.file.sizeBytes, seen.identity.backing.size)
            }
            val eligible = expectEligible(LocalArchiveSourceCleanup.check(context, device, review, group))
            // The check names the exact Downloads file that was published: the member's name
            // made unique by the publication, as its receipt and journal recorded it.
            val receipt = (published as LocalRarDownloadsExtraction.Outcome.Published).receipt
            assertEquals(receipt.publishedName, eligible.outputName)
            assertTrue(eligible.outputName, eligible.outputName.startsWith(member.substringBeforeLast('.') + "-") &&
                eligible.outputName.endsWith(".txt"))
            assertEquals(receipt.operationId, eligible.operationId)
            assertEquals(extracted.size.toLong(), eligible.outputBytes)
            assertEquals(names.map { "Release/$it" }, eligible.volumes.map { it.path })
            assertEquals(parts.map(::sha256), eligible.volumes.map { it.sha256 })

            if (interrupted) {
                val stopped = requireNotNull(device.readStoppedFilePriorities(hash, identity))
                val intent = LocalArchiveCleanupIntents.Record(LocalArchiveCleanupIntents.newId(),
                    io.github.gamesbyian.chunks.model.TorrentIdentity(hash, null), stopped.place, eligible.operationId,
                    eligible.volumes.map {
                        LocalArchiveCleanupIntents.Volume(it.index, it.path, it.identity.backing.size, it.sha256)
                    })
                assertTrue(LocalArchiveCleanupIntents.write(LocalArchiveCleanupIntents.root(context), intent))
                val archive = eligible.volumes.map { it.index }.toSet()
                assertEquals(io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome.VERIFIED,
                    device.applyStoppedFilePriorities(stopped, stopped.files.associate {
                        it.index to if (it.index in archive) 0 else it.priority
                    }))
                assertTrue(File(place, "Release/${names.first()}").delete())
                device.close()
                opened = null
                val resumed = engine().also { reopened = it }
                // With a volume gone the engine checks the files again on opening, and answers for none of them until then.
                wait(30_000) { resumed.status(hash)?.state in
                    setOf(LocalTransferState.DOWNLOADING, LocalTransferState.FINISHED, LocalTransferState.SEEDING) }
                val origin = LocalArchiveCleanupIntents.interrupted(LocalArchiveCleanupIntents.root(context), resumed, hash).single()
                assertEquals(intent, origin.record)
                val rest = expectEligible(LocalArchiveSourceCleanup.checkInterrupted(context, resumed, origin))
                assertEquals(listOf("Release/${names.last()}"), rest.volumes.map { it.path })
                assertEquals(LocalArchiveSourceCleanup.Removal.Removed(1, parts.last().size.toLong()),
                    LocalArchiveSourceCleanup.remove(context, resumed, rest))
                names.forEach { assertFalse(File(place, "Release/$it").exists()) }
                assertArrayEquals(sample, File(place, "Release/release.sample.bin").readBytes())
                assertTrue(LocalArchiveCleanupIntents.interrupted(LocalArchiveCleanupIntents.root(context), resumed, hash).isEmpty())
                return
            }

            val removed = LocalArchiveSourceCleanup.remove(context, device, eligible)
            assertEquals(LocalArchiveSourceCleanup.Removal.Removed(names.size, parts.sumOf { it.size.toLong() }), removed)
            assertTrue("a finished deletion leaves nothing to finish",
                LocalArchiveCleanupIntents.interrupted(LocalArchiveCleanupIntents.root(context), device, hash).isEmpty())
            names.forEach { assertFalse(File(place, "Release/$it").exists()) }
            assertArrayEquals("the transfer's other file is kept", sample, File(place, "Release/release.sample.bin").readBytes())
            assertArrayEquals("the extracted file is kept", extracted,
                context.contentResolver.openInputStream(requireNotNull(output))!!.use { it.readBytes() })
            assertTrue(device.status(hash)!!.stopped)

            device.close()
            opened = null
            val again = engine().also { reopened = it }
            assertTrue(again.restoreProblems.toString(), again.restoreProblems.isEmpty())
            assertEquals(names.map { 0 }, again.readFilePriorities(hash, 16)!!
                .filter { it.path.endsWith(".rar") }.map { it.priority })
            assertEquals(LocalCommandOutcome.VERIFIED,
                again.setRegisteredStarted(requireNotNull(if (identity == null) again.exactStatus(hash) else again.exactStatus(identity)), true).outcome)
            Thread.sleep(1_000)
            names.forEach { assertFalse("a deleted volume is never recreated", File(place, "Release/$it").exists()) }
            assertArrayEquals(sample, File(place, "Release/release.sample.bin").readBytes())
        } finally {
            opened?.close()
            reopened?.close()
            // Remove only this test's own extracted Downloads row.
            output?.let { runCatching { context.contentResolver.delete(it, null, null) } }
            place.deleteRecursively()
            state.deleteRecursively()
            source.parentFile?.deleteRecursively()
        }
    }
}
