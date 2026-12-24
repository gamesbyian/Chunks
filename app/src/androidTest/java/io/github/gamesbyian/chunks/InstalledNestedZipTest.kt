package io.github.gamesbyian.chunks

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.LocalZipTransferExtraction.Inspection
import io.github.gamesbyian.chunks.LocalZipTransferExtraction.Outcome
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

/**
 * O052/O053 on Android: files inside ZIPs inside a seeded Local transfer's ZIP are reviewed through private unnamed
 * copies, saved to Downloads with their own receipts, extracted automatically only when that is asked for, and count
 * towards "Delete archive after extraction".
 */
@RunWith(AndroidJUnit4::class)
class InstalledNestedZipTest {
    private fun zip(vararg files: Pair<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { out ->
            files.forEach { (name, data) -> out.putNextEntry(ZipEntry(name)); out.write(data); out.closeEntry() }
        }
    }.toByteArray()

    @Test fun filesInsideInnerZipsAreSavedAutomatedAndCountTowardsCleanup() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val place = Files.createTempDirectory(context.filesDir.toPath(), "nested-zip-").toFile()
        val state = Files.createTempDirectory(context.cacheDir.toPath(), "nested-zip-state-").toFile()
        val payload = File(place, "Pack").apply { assertTrue(mkdir()) }
        val video = Random(71).nextBytes(400_003)
        val subtitle = Random(72).nextBytes(9_001)
        val notes = Random(73).nextBytes(20_011)
        val inner = zip("Clip.mkv" to video, "deep.zip" to zip("Clip.srt" to subtitle))
        val outer = File(payload, "Outer.zip").apply { writeBytes(zip("inner.zip" to inner, "Notes.txt" to notes)) }
        val original = outer.readBytes()
        val definition = TorrentBuilder().path(payload).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val published = mutableListOf<android.net.Uri>()
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = state))
        try {
            engine.start()
            fun wait(condition: () -> Boolean) {
                val end = System.currentTimeMillis() + 30_000
                while (!condition()) { assertTrue("timed out", System.currentTimeMillis() < end); Thread.sleep(100) }
            }
            val added = (engine.addStoppedChecked(definition, place) as LocalAddResult.AddedStopped).status
            val hash = added.infoHash
            assertEquals(LocalCommandOutcome.VERIFIED, engine.setRegisteredStarted(added, true).outcome)
            wait { engine.status(hash)?.state == LocalTransferState.SEEDING }
            assertEquals(LocalCommandOutcome.VERIFIED, engine.setRegisteredStarted(added, false).outcome)
            wait { engine.readStoppedFilePriorities(hash) != null }
            val port: LocalDetailsPort = EngineLocalDetailsPort(engine)
            val review = requireNotNull(LocalZipTransferExtraction.review(engine, hash))
            val file = review.zips.single()
            val verified = port.inspectZip(context, review, file) { true } as Inspection.Verified
            assertEquals(listOf("inner.zip", "inner.zip › Clip.mkv", "inner.zip › deep.zip", "inner.zip › deep.zip › Clip.srt", "Notes.txt"),
                verified.members.map { it.shownPath })
            fun member(shown: String) = verified.members.single { it.shownPath == shown }
            fun key(shown: String) = LocalZipTransferExtraction.operationId(context, review, verified, member(shown))
            fun recorded(shown: String) = Files.exists(OwnedMediaStorePublicationJournal.journalRoot(context).resolve(key(shown) + ".log"))
            fun saved(shown: String): ByteArray {
                assertEquals(OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED,
                    OwnedMediaStorePublicationJournal.assess(context, key(shown)).verdict)
                val uri = android.net.Uri.parse(requireNotNull(OwnedMediaStorePublicationJournal.readEvidence(context, key(shown))?.rowUri))
                if (uri !in published) published += uri
                return requireNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }
            }

            val deep = "inner.zip › deep.zip › Clip.srt"
            assertEquals(Outcome.Saved(1, 0, 0, 1), port.saveZipMembers(context, review, verified, setOf(member(deep).key)) { true })
            assertArrayEquals(subtitle, saved(deep))
            assertFalse("only the chosen file is saved", recorded("inner.zip › Clip.mkv"))
            assertTrue("a file is still unsaved",
                port.checkZipCleanup(context, review, file) { false } is LocalArchiveSourceCleanup.Check.NotEligible)

            // Automatic extraction leaves inner ZIPs as files unless opening them was chosen.
            // With the subtitle saved earlier, every file of the ZIP is now in Downloads.
            assertEquals(Outcome.Saved(2, 1, 0, 3, wholeArchive = true),
                LocalZipTransferExtraction.extractAutomatically(context, engine, review, file, nested = true) { true })
            assertArrayEquals(video, saved("inner.zip › Clip.mkv"))
            assertArrayEquals(notes, saved("Notes.txt"))
            assertFalse("an opened ZIP is not saved as well", recorded("inner.zip") || recorded("inner.zip › deep.zip"))
            assertEquals(Outcome.Saved(1, 1, 0, 2, wholeArchive = true),
                LocalZipTransferExtraction.extractAutomatically(context, engine, review, file) { true })
            assertArrayEquals(inner, saved("inner.zip"))

            assertArrayEquals("the source ZIP is untouched", original, outer.readBytes())
            val eligible = port.checkZipCleanup(context, review, file) { false }
            assertTrue("$eligible", eligible is LocalArchiveSourceCleanup.Check.Eligible)
        } finally {
            engine.close()
            // Remove only this test's own extracted Downloads rows.
            published.forEach { runCatching { context.contentResolver.delete(it, null, null) } }
            place.deleteRecursively()
            state.deleteRecursively()
        }
    }

    /** RAR and 7z sets inside the ZIP go through the app's own isolated workers. RAR needs a build that packages its worker. */
    @Test fun filesInsideRarAndSevenZipSetsInAZipAreSavedAndCountTowardsCleanup() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val place = Files.createTempDirectory(context.filesDir.toPath(), "set-zip-").toFile()
        val state = Files.createTempDirectory(context.cacheDir.toPath(), "set-zip-state-").toFile()
        val payload = File(place, "Pack").apply { assertTrue(mkdir()) }
        // Made by 7-Zip 23.01 from these two files; Commons Compress omits the file checksums the worker requires.
        // The larger one does not compress, or the ZIP's expansion limit would keep the set closed.
        var noise = 7
        val video = ByteArray(20_011) { noise = noise * 1_103_515_245 + 12_345; (noise ushr 24).toByte() }
        val subtitle = ByteArray(7_001) { (it % 251).toByte() }
        val seven = InstrumentationRegistry.getInstrumentation().context.assets.open("chunks/sevenzip/two-files.b64")
            .bufferedReader().use { android.util.Base64.decode(it.readText(), android.util.Base64.DEFAULT) }
        val half = seven.size / 2 + 1
        val rar = LocalRarAndroidWorker.packaged(context)
        val volumes = RarStoreVolumeFixture.writeRar5(Files.createTempDirectory(state.toPath(), "rar").toFile(), "Film",
            listOf("Rar.mkv" to 90_001L, "Rar.srt" to 5_003L), 40_000, 83L).first().volumes
        assertTrue(volumes.size > 1)
        val first = volumes.first().name
        val entries = listOf("Show.7z.001" to seven.copyOf(half), "Show.7z.002" to seven.copyOfRange(half, seven.size)) +
            if (rar) volumes.map { it.name to it.readBytes() } else emptyList()
        val outer = File(payload, "Sets.zip").apply { writeBytes(zip(*entries.toTypedArray())) }
        val original = outer.readBytes()
        val definition = TorrentBuilder().path(payload).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val published = mutableListOf<android.net.Uri>()
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = File(state, "engine").apply { mkdir() }))
        try {
            engine.start()
            fun wait(condition: () -> Boolean) {
                val end = System.currentTimeMillis() + 30_000
                while (!condition()) { assertTrue("timed out", System.currentTimeMillis() < end); Thread.sleep(100) }
            }
            val added = (engine.addStoppedChecked(definition, place) as LocalAddResult.AddedStopped).status
            val hash = added.infoHash
            assertEquals(LocalCommandOutcome.VERIFIED, engine.setRegisteredStarted(added, true).outcome)
            wait { engine.status(hash)?.state == LocalTransferState.SEEDING }
            assertEquals(LocalCommandOutcome.VERIFIED, engine.setRegisteredStarted(added, false).outcome)
            wait { engine.readStoppedFilePriorities(hash) != null }
            val port: LocalDetailsPort = EngineLocalDetailsPort(engine)
            val review = requireNotNull(LocalZipTransferExtraction.review(engine, hash))
            val file = review.zips.single()
            val verified = port.inspectZip(context, review, file) { true } as Inspection.Verified
            val inside = listOf("Show.7z.001 › Seven.mkv", "Show.7z.001 › Seven.srt") +
                if (rar) listOf("$first › Rar.mkv", "$first › Rar.srt") else emptyList()
            assertEquals("${verified.members.mapNotNull { it.inner }}", inside,
                verified.members.filter { it.archives.isNotEmpty() }.map { it.shownPath })
            fun member(shown: String) = verified.members.single { it.shownPath == shown }
            fun key(shown: String) = LocalZipTransferExtraction.operationId(context, review, verified, member(shown))
            fun saved(shown: String): ByteArray {
                assertEquals(OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED,
                    OwnedMediaStorePublicationJournal.assess(context, key(shown)).verdict)
                val uri = android.net.Uri.parse(requireNotNull(OwnedMediaStorePublicationJournal.readEvidence(context, key(shown))?.rowUri))
                if (uri !in published) published += uri
                return requireNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }
            }

            // The second file alone: the first is decoded and passed over, not saved.
            assertEquals(Outcome.Saved(1, 0, 0, 1),
                port.saveZipMembers(context, review, verified, setOf(member("Show.7z.001 › Seven.srt").key)) { true })
            assertArrayEquals(subtitle, saved("Show.7z.001 › Seven.srt"))
            assertFalse("only the chosen file is saved", Files.exists(
                OwnedMediaStorePublicationJournal.journalRoot(context).resolve(key("Show.7z.001 › Seven.mkv") + ".log")))
            assertTrue("a file is still unsaved",
                port.checkZipCleanup(context, review, file) { false } is LocalArchiveSourceCleanup.Check.NotEligible)

            // Opening ZIPs inside ZIPs never implies opening these: nothing here qualifies as it stands but RAR volumes.
            if (!rar) assertEquals(null,
                LocalZipTransferExtraction.extractAutomatically(context, engine, review, file, nested = true) { true })
            assertEquals(Outcome.Saved(inside.size - 1, 1, 0, inside.size, wholeArchive = true),
                LocalZipTransferExtraction.extractAutomatically(context, engine, review, file, sets = true) { true })
            assertArrayEquals(video, saved("Show.7z.001 › Seven.mkv"))
            if (rar) for (name in listOf("Rar.mkv", "Rar.srt")) assertEquals(member("$first › $name").size,
                saved("$first › $name").size.toLong())
            // Everything is recorded, so nothing is saved twice.
            assertEquals(Outcome.Saved(0, inside.size, 0, inside.size, wholeArchive = true),
                port.saveZipMembers(context, review, verified, inside.map { member(it).key }.toSet()) { true })

            assertArrayEquals("the source ZIP is untouched", original, outer.readBytes())
            val eligible = port.checkZipCleanup(context, review, file) { false }
            assertTrue("$eligible", eligible is LocalArchiveSourceCleanup.Check.Eligible)
            android.util.Log.i("ChunksArchiveStages", "zip_inner_sets sevenzip=true rar=$rar saved=${inside.size} cleanup_eligible=true")
        } finally {
            engine.close()
            // Remove only this test's own extracted Downloads rows.
            published.forEach { runCatching { context.contentResolver.delete(it, null, null) } }
            place.deleteRecursively()
            state.deleteRecursively()
        }
    }
}
