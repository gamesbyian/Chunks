package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.RarVolumeStructure
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.provider.MediaStore
import android.util.Log
import androidx.activity.ComponentActivity
import android.system.Os
import android.system.OsConstants
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isNotEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.model.SevenZipVolumeReview
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.external.IsolatedArchiveRosterTestService
import io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournal
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Properties
import java.util.Random
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException
import org.libtorrent4j.TorrentBuilder

@RunWith(AndroidJUnit4::class)
class LocalArchiveInventoryInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun newNativeRegistrationAtTheSameHashAndPathCannotUseThePreviousApproval() {
        val settings = LocalArchiveAutomaticSettings(context)
        val unrelatedHash = "a".repeat(40)
        val unrelatedPath = File(context.cacheDir, "archive-consent-control-${UUID.randomUUID()}").absolutePath
        val unrelatedToken = "unrelated-archive-consent"
        var primary: Throwable? = null
        try {
            assertTrue(settings.setApproved(unrelatedHash, unrelatedPath, unrelatedToken, true))
            val interruption = IllegalStateException("Injected after the initial native archive registration")
            try {
                verifyRegistrationReplacement(interruption)
                fail("The forced interruption must reach the archive consent owner")
            } catch (failure: IllegalStateException) {
                if (failure !== interruption) throw failure
                MultipleFailureException.assertEmpty(failure.suppressed.toList())
            }
            assertTrue(settings.approved(unrelatedHash, unrelatedPath, unrelatedToken))
            verifyRegistrationReplacement()
            assertTrue(settings.approved(unrelatedHash, unrelatedPath, unrelatedToken))
            val ownerFailure = IllegalStateException("Injected interrupted publication")
            val preferenceFailure = IllegalStateException("Injected preference restoration failure")
            retireArchiveFixture(ownerFailure,
                { throw preferenceFailure },
                { revokeArchiveFixtureApproval(settings, unrelatedHash, unrelatedPath, unrelatedToken) }
            )
            assertSame(preferenceFailure, ownerFailure.suppressed.single())
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            try {
                assertTrue(settings.setApproved(unrelatedHash, unrelatedPath, unrelatedToken, false))
                assertFalse(settings.approved(unrelatedHash, unrelatedPath, unrelatedToken))
            } catch (cleanup: Throwable) {
                primary?.addSuppressed(cleanup) ?: throw cleanup
            }
        }
    }

    private fun verifyRegistrationReplacement(interruptAfterRegistration: IllegalStateException? = null) {
        val settings = LocalArchiveAutomaticSettings(context)
        val prior = settings.read()
        val owned = mutableListOf<LocalTransferStatus>()
        val directory = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "archive-consent").toFile()
        var restoreTiming = false
        var primary: Throwable? = null
        try {
            val bytes = ByteArray(16_385) { (it % 231).toByte() }
            val input = File(directory, "local-archive-approval.bin").apply { writeBytes(bytes) }
            val metainfo = TorrentBuilder().path(input).pieceSize(16_384).flags(TorrentBuilder.V1_ONLY)
                .generate().entry().bencode()
            val journal = OwnedMediaStorePublicationJournal.journalRoot(context)
            val before = journal.toFile().list().orEmpty().toSet()
            LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
                engine.start()
                val first = (engine.addStoppedChecked(metainfo, directory) as LocalAddResult.AddedStopped).status
                if (interruptAfterRegistration == null) {
                    restoreTiming = true
                    assertTrue(settings.save(LocalArchiveAutomaticSettings.Values(true, true)))
                }
                owned.add(first)
                assertTrue(settings.setApproved(first.infoHash, first.savePath, first.nativeReviewToken, true))
                if (interruptAfterRegistration != null) {
                    assertTrue(settings.approved(first.infoHash, first.savePath, first.nativeReviewToken))
                    throw interruptAfterRegistration
                }
                val approval = requireNotNull(settings.automaticApproval(first.infoHash, first.savePath, first.nativeReviewToken))
                assertTrue(settings.stillApproved(approval))
                assertTrue(engine.removeKeepingDataIfMatching(first.infoHash, first.name, first.savePath, first.nativeReviewToken))
                // Removal's dispatch receipt retires the visible job before libtorrent
                // releases its old handle. Wait for that exact owner before the single re-Add.
                Log.i("ChunksArchiveStages", "CHUNKS_SAFE_DIAG archive-replacement stage=remove-requested " +
                    "drained=${engine.retiredNativeHandleDrained(first.infoHash)}")
                compose.waitUntil(10_000) { engine.retiredNativeHandleDrained(first.infoHash) }
                Log.i("ChunksArchiveStages", "CHUNKS_SAFE_DIAG archive-replacement stage=before-add drained=true")
                val admitted = engine.addStoppedChecked(metainfo, directory)
                assertTrue("The single replacement Add after native retirement must register a stopped job",
                    admitted is LocalAddResult.AddedStopped)
                val replacement = (admitted as LocalAddResult.AddedStopped).status
                assertEquals(first.infoHash, replacement.infoHash)
                assertEquals(first.savePath, replacement.savePath)
                assertNotEquals(first.nativeReviewToken, replacement.nativeReviewToken)
                assertNull(settings.automaticApproval(replacement.infoHash, replacement.savePath, replacement.nativeReviewToken))
                assertEquals(before, journal.toFile().list().orEmpty().toSet())
                owned.add(replacement)
                assertTrue(settings.setApproved(replacement.infoHash, replacement.savePath, replacement.nativeReviewToken, true))
                assertFalse(settings.stillApproved(approval))
                assertNotNull(settings.automaticApproval(replacement.infoHash, replacement.savePath, replacement.nativeReviewToken))
                assertArrayEquals(bytes, input.readBytes())
            }
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            val failures = mutableListOf<Throwable>()
            for (owner in owned.asReversed()) {
                runCatching {
                    assertTrue(settings.setApproved(owner.infoHash, owner.savePath, owner.nativeReviewToken, false))
                    assertFalse("The archive fixture retained its exact consent registration",
                        settings.approved(owner.infoHash, owner.savePath, owner.nativeReviewToken))
                }.exceptionOrNull()?.let(failures::add)
            }
            runCatching {
                if (restoreTiming) assertTrue(settings.save(prior))
                assertEquals(prior, settings.read())
            }.exceptionOrNull()?.let(failures::add)
            runCatching {
                assertTrue(directory.deleteRecursively())
                assertFalse(directory.exists())
            }.exceptionOrNull()?.let(failures::add)
            if (primary != null) failures.forEach(primary::addSuppressed)
            else MultipleFailureException.assertEmpty(failures)
        }
    }

    private val archiveScreen = androidx.compose.runtime.mutableStateOf<(@androidx.compose.runtime.Composable () -> Unit)?>(null)

    @Test fun standaloneArchiveBackingSurvivesUnconfirmedRetirement() {
        val scratch = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "archive-scratch-").toFile()
        val bytes = byteArrayOf(3, 7, 1)
        val held = IllegalStateException("Injected unconfirmed archive retirement")
        var retained: File? = null
        var primary: Throwable? = null
        try {
            val payload = File(scratch, "fixture").apply { assertTrue(mkdir()) }
            File(payload, "sample.bin").writeBytes(bytes)
            lateinit var retired: File
            withStandaloneArchiveBacking(payload) { retired = it }
            assertFalse(retired.exists())
            val observed = runCatching {
                withStandaloneArchiveBacking(payload) { backing ->
                    retained = backing
                    throw held
                }
            }.exceptionOrNull()
            assertSame(held, observed)
            assertTrue(scratch.deleteRecursively())
            assertFalse(scratch.exists())
            assertArrayEquals(bytes, File(requireNotNull(retained), "fixture/sample.bin").readBytes())
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            // This control never registers a native job for the retained backing.
            retireArchiveFixture(primary,
                { retained?.let { assertTrue(it.deleteRecursively()) } },
                { assertTrue(scratch.deleteRecursively()) })
        }
    }

    @Test fun actualCompleteRarSetCanBeInspectedWhileOtherTorrentPiecesRemainCorrupt() {
        val recovery = archiveRecoveryFixture()
        if (InstrumentationRegistry.getArguments().getString("chunksArchiveRecoveryPhase") == "recover") {
            val fixture = requireNotNull(recovery)
            verifyColdAutomaticArchive(File(fixture, "interrupted"), interrupted = true)
            verifyColdAutomaticArchive(fixture)
            return
        }
        if (InstrumentationRegistry.getArguments().getString("chunksArchiveCorpus") == "true" ||
            InstrumentationRegistry.getArguments().getString("chunksArchiveControls") == "true") {
            compose.setContent { archiveScreen.value?.invoke() }
        }
        if (InstrumentationRegistry.getArguments().getString("chunksArchiveCorpus") == "true") {
            verifyWorkerCorpus()
            verifyLargeArchiveReadInPlace()
            verifyZipInTransfer()
            for (pure in listOf(true, false)) verifyBoundZipCleanup(pure)
            Log.i("ChunksArchiveStages", "manual_members=3 empty_encrypted_refusals=2 password_rar5_publications=3 solid_rar4=1 mixed_password_refused=1")
            Log.i("ChunksArchiveStages", "app_worker_corpus=legacy4,modern4,modern5 bytes_each=207050 missing_middle_withheld=true originals_intact=true")
        }
        val root = File(context.cacheDir, "rar-early-" + System.nanoTime()).apply { assertTrue(mkdir()) }
        val seed = File(root, "Archive fixture").apply { assertTrue(mkdir()) }
        val names = listOf("Verified.part1.rar", "Verified.part2.rar")
        val archives = names.associateWith { name ->
            InstrumentationRegistry.getInstrumentation().context.assets
                .open("rar-volume-review/$name").use { it.readBytes() }
        }
        archives.forEach { (name, bytes) -> File(seed, name).writeBytes(bytes) }
        val pieceSize = 16 * 1024
        val unrelated = ByteArray(6 * pieceSize).also { Random(741L).nextBytes(it) }
        File(seed, "Unrelated.bin").writeBytes(unrelated)
        val torrent = TorrentBuilder().flags(TorrentBuilder.V1_ONLY).path(seed).pieceSize(pieceSize).generate().entry().bencode()
        // This exact-byte reader deliberately supports pure v1; default native builder is hybrid.
        io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(torrent)
        val destination = File(root, "destination").apply { assertTrue(mkdir()) }
        val payload = File(destination, seed.name).apply { assertTrue(mkdir()) }
        archives.forEach { (name, bytes) -> File(payload, name).writeBytes(bytes) }
        // Corrupt only the middle of the unrelated file. Even if the native
        // file order changes, both of its boundary pieces remain identical.
        val corrupt = unrelated.copyOf().also {
            for (i in 2 * pieceSize until 4 * pieceSize) it[i] = (it[i].toInt() xor 0x55).toByte()
        }
        File(payload, "Unrelated.bin").writeBytes(corrupt)
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        try {
            engine.start()
            val hash = (engine.addStoppedChecked(torrent, destination) as LocalAddResult.AddedStopped).status.infoHash
            assertTrue(engine.beginStoppedVerification(hash))
            val deadline = System.nanoTime() + 30_000_000_000L
            var observed: LocalArchiveInventory.Review? = null
            while (System.nanoTime() < deadline) {
                val state = engine.status(hash)
                if (state != null && state.stopped && !state.stopsAfterCheck &&
                    state.state != LocalTransferState.CHECKING &&
                    state.progressPpm in 1 until 1_000_000) {
                    val current = LocalArchiveInventory.review(engine, hash)
                    if (current?.candidates?.singleOrNull()?.allListedComplete == true &&
                        !current.allFilesVerified) {
                        observed = current
                        break
                    }
                }
                Thread.sleep(100)
            }
            val review = requireNotNull(observed) { "No completed-volume/incomplete-torrent native witness" }
            val group = review.candidates.single()
            assertEquals(names, group.volumes.map { it.file.path.substringAfterLast('/') })
            assertEquals(2, group.listedCompleteCount)
            assertFalse(review.allFilesVerified)
            assertTrue(review.torrentProgressPpm in 1 until 1_000_000)
            assertNull(LocalFileInspection.review(engine, hash))
            assertFalse(engine.flushCompletedForLibraryRead(hash, 100))
            assertTrue(LocalArchiveInventory.canInspectHeaders(group))
            assertEquals(io.github.gamesbyian.chunks.model.RarVolumeStructure.TERMINAL_CHAIN,
                LocalArchiveInventory.inspectHeaders(engine, review, group))
            val plan = requireNotNull(engine.readArchivePiecePlan(hash, review.nativeToken, review.savePath,
                group.volumes.map { it.file })) { "Pure-v1 native piece plan unavailable" }
            assertTrue(plan.pieces.isNotEmpty())
            val snapshot = requireNotNull(LocalArchiveInventory.captureExactBytes(engine, review, group)) {
                "Pure-v1 exact source capture unavailable"
            }
            assertEquals(2, snapshot.volumeCount)
            assertEquals(archives.values.sumOf { it.size.toLong() }, snapshot.sizeBytes)
            snapshot.sources().zip(names).forEach { (source, name) ->
                assertArrayEquals(archives.getValue(name), source.read(0, source.size.toInt()))
            }
            val staging = File(root, "private-stage").apply { assertTrue(mkdir()) }
            val stageSource = LocalCompletedMediaFiles(review.savePath,
                plan.pieces.flatMap { piece -> piece.slices.map { it.file } }.distinct())
            var stagedCorruptionInjected = false
            val corruptedStage = LocalArchiveDiskStage.stage(staging, plan, stageSource::openPieceBoundary,
                cancelled = { false }) { fd, bytes, offset, length, position ->
                // Leave independently verified source bytes intact. Corrupt only a same-length disk write.
                val written = if (stagedCorruptionInjected) bytes else bytes.clone().also {
                    it[offset] = (it[offset].toInt() xor 0x40).toByte()
                    stagedCorruptionInjected = true
                }
                Os.pwrite(fd, written, offset, length, position)
            }
            corruptedStage?.close()
            assertTrue("The fault control reached the staging write", stagedCorruptionInjected)
            assertNull("Independent staged readback must refuse same-length corruption", corruptedStage)
            var cancellationChecks = 0
            val cancelledStage = LocalArchiveInventory.captureExactDiskStage(engine, review, group, staging) {
                ++cancellationChecks >= 5
            }
            cancelledStage?.close()
            assertEquals("Reached cancellation in the bounded stage", 5, cancellationChecks)
            assertNull("Revoked authority must withhold the staged volumes", cancelledStage)
            assertTrue(requireNotNull(staging.list()).isEmpty())
            requireNotNull(LocalArchiveInventory.captureExactDiskStage(engine, review, group, staging)).use { staged ->
                assertEquals(snapshot.sizeBytes, staged.sizeBytes)
                assertEquals(names.map { name ->
                    MessageDigest.getInstance("SHA-256").digest(archives.getValue(name))
                        .joinToString("") { "%02x".format(it.toInt() and 255) }
                }, staged.sha256)
                assertTrue(requireNotNull(staging.list()).isEmpty())
                assertNull(LocalArchiveInventory.captureExactDiskStage(engine, review, group, staging))
                val firstLend = requireNotNull(staged.withReadOnlyVolumes { volumes ->
                    assertNull(staged.withReadOnlyVolumes { error("overlapping consumer") })
                    assertEquals(staged.sha256, volumes.map { it.sha256 })
                    volumes.zip(names).map { (volume, name) ->
                        val fd = volume.descriptor.fileDescriptor
                        val stat = Os.fstat(fd)
                        assertEquals(volume.size, stat.st_size)
                        assertEquals(0L, stat.st_nlink)
                        assertEquals(OsConstants.O_RDONLY, Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
                            and OsConstants.O_ACCMODE)
                        val expected = archives.getValue(name)
                        val actual = ByteArray(expected.size)
                        var offset = 0
                        while (offset < actual.size) {
                            val count = Os.read(fd, actual, offset, actual.size - offset)
                            assertTrue(count > 0)
                            offset += count
                        }
                        assertArrayEquals(expected, actual)
                        assertEquals(volume.size, Os.lseek(fd, 0L, OsConstants.SEEK_CUR))
                        fd
                    }
                })
                assertTrue(firstLend.none { it.valid() })

                // A new lend starts at zero. Closing the parent inside this
                // callback revokes new loans but retains these views and the
                // staging permit until this consumer finishes.
                val closingLend = requireNotNull(staged.withReadOnlyVolumes { volumes ->
                    assertTrue(volumes.all { Os.lseek(it.descriptor.fileDescriptor, 0L, OsConstants.SEEK_CUR) == 0L })
                    verifyIsolatedRoster(volumes, names.map { archives.getValue(it) })
                    if (InstrumentationRegistry.getArguments().getString("chunksArchiveDecode") == "true") {
                        verifyIsolatedArchiveDecode(context, staging, volumes)
                    }
                    staged.close()
                    assertNull(staged.withReadOnlyVolumes { error("closed loan") })
                    assertNull(LocalArchiveInventory.captureExactDiskStage(engine, review, group, staging))
                    volumes.map { it.descriptor.fileDescriptor }.also { descriptors ->
                        assertTrue(descriptors.all { it.valid() })
                    }
                })
                assertTrue(closingLend.none { it.valid() })
                assertNull(staged.withReadOnlyVolumes { error("closed stage") })
            }
            val automatic = InstrumentationRegistry.getArguments().getString("chunksArchiveAutomatic") == "true"
            if (InstrumentationRegistry.getArguments().getString("chunksArchivePublish") == "true") {
                verifyOwnedArchivePublication(context, staging, engine, review, group, automatic = automatic)
            }
            val altered = archives.getValue(names.first()).clone().apply {
                this[100] = (this[100].toInt() xor 0x40).toByte()
            }
            val physical = File(payload, names.first())
            physical.writeBytes(altered)
            assertNull(LocalArchiveInventory.captureExactBytes(engine, review, group))
            assertNull(LocalArchiveInventory.captureExactDiskStage(engine, review, group, staging))
            assertTrue(requireNotNull(staging.list()).isEmpty())
            assertArrayEquals(altered, physical.readBytes())
            assertArrayEquals(archives.getValue(names.first()),
                snapshot.sources().first().read(0, archives.getValue(names.first()).size))
            physical.writeBytes(archives.getValue(names.first()))
            requireNotNull(LocalArchiveInventory.captureExactDiskStage(engine, review, group, staging)).close()
            assertNull(LocalArchiveInventory.captureExactBytes(engine,
                review.copy(nativeToken = "wrong"), group))
            val after = requireNotNull(engine.status(hash))
            assertTrue(after.stopped)
            assertTrue(after.progressPpm in 1 until 1_000_000)
            assertEquals(0L, after.payloadDownloadedBytes)
            assertEquals(review.nativeToken, after.nativeReviewToken)
            archives.forEach { (name, bytes) -> assertArrayEquals(bytes, File(payload, name).readBytes()) }
            assertArrayEquals(corrupt, File(payload, "Unrelated.bin").readBytes())
            if (InstrumentationRegistry.getArguments().getString("chunksArchiveDecode") == "true") {
                Log.i("ChunksArchiveStages", "decoded=1048 source_verified=true torrent_incomplete=true source_preserved=true")
            }
            if (InstrumentationRegistry.getArguments().getString("chunksArchivePublish") == "true") {
                Log.i("ChunksArchiveStages", "published=1048 deduplicated=true torrent_incomplete=true source_preserved=true")
            }
            if (InstrumentationRegistry.getArguments().getString("chunksArchiveAppWorker") == "true") {
                Log.i("ChunksArchiveStages", "app_worker=published_with_independent_death")
            }
            if (automatic) {
                verifyWholeTorrentAutomaticExtraction(torrent, root, staging)
                Log.i("ChunksArchiveStages", "automatic=both_modes_verified off_combinations_refused=true")
            }
            if (InstrumentationRegistry.getArguments().getString("chunksArchiveControls") == "true") {
                verifyAutomaticOptionsRenderAndPersist(review)
                if (recovery == null) {
                    withStandaloneArchiveBacking(payload) { scheduled ->
                        verifyAutomaticPublication(torrent, scheduled, recovery = null)
                    }
                } else {
                    assertTrue(recovery.mkdir())
                    val scheduledRoot = File(recovery, "scheduled").apply { assertTrue(mkdir()) }
                    assertTrue(payload.copyRecursively(File(scheduledRoot, seed.name)))
                    verifyAutomaticPublication(torrent, scheduledRoot, recovery)
                    val interrupted = File(recovery, "interrupted").apply { assertTrue(mkdir()) }
                    val interruptedRoot = File(interrupted, "scheduled").apply { assertTrue(mkdir()) }
                    assertTrue(payload.copyRecursively(File(interruptedRoot, seed.name)))
                    verifyAutomaticPublication(torrent, interruptedRoot, interrupted, interruptPublication = true)
                }
                Log.i("ChunksArchiveStages", "automatic_options=defaults_and_persistence_verified")
            }
        } finally {
            engine.close()
            root.deleteRecursively()
        }
    }

    private fun archiveRecoveryFixture(): File? {
        val id = InstrumentationRegistry.getArguments().getString("chunksArchiveRecoveryId") ?: return null
        require(id.matches(Regex("[0-9a-f]{16}")))
        return File(context.cacheDir, "archive-cold-$id")
    }

    private fun withStandaloneArchiveBacking(payload: File, verifyAndRetire: (File) -> Unit) {
        // Outer Activity scratch can be retired without touching the process engine's backing.
        val scheduled = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "archive-scheduled-").toFile()
        try {
            assertTrue(payload.copyRecursively(File(scheduled, payload.name)))
        } catch (failure: Throwable) {
            // No native admission was attempted. Remove any partial setup and retain the original failure.
            retireArchiveFixture(failure, { assertTrue(scheduled.deleteRecursively()) })
            throw failure
        }
        verifyAndRetire(scheduled)
        assertTrue(scheduled.deleteRecursively())
        assertFalse(scheduled.exists())
    }

    private fun retireArchiveFixture(primary: Throwable?, vararg cleanup: () -> Unit) {
        val failures = mutableListOf<Throwable>()
        cleanup.forEach { action -> runCatching(action).exceptionOrNull()?.let(failures::add) }
        if (primary != null) failures.forEach(primary::addSuppressed)
        else MultipleFailureException.assertEmpty(failures)
    }

    private fun revokeArchiveFixtureApproval(
        settings: LocalArchiveAutomaticSettings, infoHash: String, savePath: String, token: String
    ) {
        assertTrue(settings.setRule(LocalArchiveRule.Place(LocalPlaceKind.APP_STORAGE, savePath), false))
        assertTrue(settings.setApproved(infoHash, savePath, token, false))
        assertFalse(settings.approved(infoHash, savePath, token))
    }

    private fun removeArchiveFixtureJob(engine: LocalTorrentEngine, owner: LocalTransferStatus) {
        assertTrue(engine.removeKeepingDataIfMatching(owner.infoHash, owner.name, owner.savePath, owner.nativeReviewToken))
        assertNull(engine.status(owner.infoHash))
        compose.waitUntil(10_000) { engine.retiredNativeHandleDrained(owner.infoHash) }
    }

    private fun removeArchiveFixtureOutput(uri: android.net.Uri) {
        val resolver = context.contentResolver
        assertEquals(1, resolver.delete(uri, null, null))
        val columns = arrayOf(MediaStore.MediaColumns._ID)
        val cursor = if (Build.VERSION.SDK_INT < 30) {
            resolver.query(MediaStore.setIncludePending(uri), columns, null, null, null)
        } else resolver.query(uri, columns, Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }, null)
        requireNotNull(cursor).use { assertFalse(it.moveToFirst()) }
    }

    private fun verifyAutomaticPublication(
        torrent: ByteArray, root: File, recovery: File?, interruptPublication: Boolean = false
    ) {
        val settings = LocalArchiveAutomaticSettings(context)
        val initial = settings.read()
        val journals = OwnedMediaStorePublicationJournal.journalRoot(context)
        fun journalNames() = journals.toFile().list().orEmpty().toSet()
        val before = journalNames()
        fun recordedPublication(): OwnedMediaStorePublicationJournal.Evidence? {
            val addedJournals = journalNames() - before
            assertTrue(addedJournals.size <= 1)
            val name = addedJournals.singleOrNull() ?: return null
            return OwnedMediaStorePublicationJournal.parse(name.removeSuffix(".log"),
                ExclusiveFsyncJournal.readCompleteLines(journals.resolve(name)))
        }
        val sourceFiles = root.walkTopDown().filter { it.isFile }.associateWith { it.readBytes() }
        val engine = LocalEngineHolder.get(context)
        val added = (engine.addStoppedChecked(torrent, root) as LocalAddResult.AddedStopped).status
        var approvalOwner: LocalTransferStatus? = null
        var output: android.net.Uri? = null
        var operationId: String? = null
        var keepForRecovery = false
        var timingAttempted = false
        var primary: Throwable? = null
        try {
            assertTrue(engine.beginStoppedVerification(added.infoHash))
            val deadline = System.nanoTime() + 40_000_000_000L
            var observed: io.github.gamesbyian.chunks.engine.LocalTransferStatus? = null
            while (System.nanoTime() < deadline && observed == null) {
                observed = engine.status(added.infoHash)?.takeIf {
                    it.stopped && !it.stopsAfterCheck && it.state != LocalTransferState.CHECKING &&
                        it.progressPpm in 1 until 1_000_000
                }?.takeIf {
                    LocalArchiveInventory.review(engine, it.infoHash)?.candidates?.singleOrNull()?.allListedComplete == true
                }
                if (observed == null) Thread.sleep(100)
            }
            val exact = requireNotNull(observed)
            approvalOwner = exact
            assertTrue(settings.setApproved(exact.infoHash, exact.savePath, exact.nativeReviewToken, true))
            timingAttempted = true
            assertTrue(settings.save(LocalArchiveAutomaticSettings.Values(enabled = true, early = true)))
            if (!interruptPublication) {
                val approval = requireNotNull(settings.automaticApproval(exact.infoHash, exact.savePath, exact.nativeReviewToken))
                val review = requireNotNull(LocalArchiveInventory.review(engine, exact.infoHash))
                val worker = LocalRarAndroidWorker(context) { !settings.stillApproved(approval) }
                var toggledAfterDecode = false
                val revoked = LocalRarDownloadsExtraction.extractAutomatically(context, engine, review,
                    review.candidates.single(), context.cacheDir,
                    LocalRarDownloadsExtraction.Worker { legacy, inputs, stage, budget ->
                        val manifest = requireNotNull(worker.decodeAndRetire(legacy, inputs, stage, budget))
                        assertTrue(settings.save(approval.values.copy(enabled = false)))
                        assertTrue(settings.save(approval.values))
                        toggledAfterDecode = true
                        manifest
                    }) { settings.stillApproved(approval) }
                output = (revoked as? LocalRarDownloadsExtraction.Outcome.Published)?.receipt?.uri
                assertTrue("The isolated decoder retired and both preference writes succeeded", toggledAfterDecode)
                assertEquals(LocalRarDownloadsExtraction.Outcome.Refused, revoked)
                assertEquals("Revoked decoder has no publication intent", before, journalNames())
                Log.i("ChunksArchiveStages", "archive_reenabled_does_not_revive_decoder=true")
                // Publish the real output under a saved Place rule alone, without this registration's approval.
                assertTrue(settings.setApproved(exact.infoHash, exact.savePath, exact.nativeReviewToken, false))
                assertTrue(settings.setRule(LocalArchiveRule.Place(LocalPlaceKind.APP_STORAGE, exact.savePath), true))
                assertFalse(settings.approved(exact.infoHash, exact.savePath, exact.nativeReviewToken))
            }
            val phase = if (interruptPublication) OwnedMediaStorePublicationJournal.Phase.BYTES_SYNCED
                else OwnedMediaStorePublicationJournal.Phase.VERIFIED_PUBLISHED
            if (interruptPublication) {
                val review = requireNotNull(LocalArchiveInventory.review(engine, added.infoHash))
                val worker = LocalRarAndroidWorker(context) { false }
                val interrupted = LocalRarDownloadsExtraction.extractAutomatically(context, engine, review,
                    review.candidates.single(), context.cacheDir, worker) {
                    settings.approved(review.infoHash, review.savePath, review.nativeToken) && recordedPublication()?.phase != phase
                }
                val record = requireNotNull(recordedPublication())
                operationId = record.operationId
                output = android.net.Uri.parse(requireNotNull(record.rowUri))
                assertEquals(LocalRarDownloadsExtraction.Outcome.NeedsAttention(record.operationId), interrupted)
                assertEquals(phase, record.phase)
                assertEquals(OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PENDING,
                    OwnedMediaStorePublicationJournal.assess(context, record.operationId).verdict)
            }
            val binds = AtomicInteger()
            val automaticContext = if (interruptPublication) context else object : ContextWrapper(context) {
                override fun getApplicationContext(): Context = this

                override fun bindService(service: Intent, connection: ServiceConnection, flags: Int): Boolean {
                    if (service.component?.className == LocalRarWorkerService::class.java.name &&
                        binds.incrementAndGet() == 1) return false
                    return super.bindService(service, connection, flags)
                }
            }
            val publicationDeadline = System.nanoTime() + 55_000_000_000L
            while (System.nanoTime() < publicationDeadline && output == null) {
                LocalArchiveAutomaticRunner.observe(automaticContext, engine, listOf(exact)) { true }
                val record = recordedPublication()
                if (record?.phase == phase) {
                    operationId = record.operationId
                    output = android.net.Uri.parse(requireNotNull(record.rowUri))
                }
                if (output == null) Thread.sleep(100)
            }
            val uri = requireNotNull(output) { "Local archive publication never recorded the expected receipt phase" }
            if (!interruptPublication) {
                assertEquals("One refused binding followed by a fresh isolated worker", 2, binds.get())
                Log.i("ChunksArchiveStages", "archive_worker_refused_binding_then_fresh_decode=true")
            }
            val bytes = requireNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }
            assertEquals(1048, bytes.size)
            assertEquals("05abc6df769ec4637bcb82ddc1b5514d910d62502b40c1336aa15436405e2696",
                MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) })
            assertTrue(requireNotNull(engine.status(added.infoHash)).progressPpm in 1 until 1_000_000)
            sourceFiles.forEach { (file, expected) -> assertArrayEquals(expected, file.readBytes()) }
            if (recovery != null) {
                FileOutputStream(File(recovery, "source.torrent")).use { file ->
                    file.write(torrent)
                    file.fd.sync()
                }
                val receipt = Properties().apply {
                    setProperty("operation", requireNotNull(operationId))
                    setProperty("process", Process.myPid().toString())
                    setProperty("nativeToken", exact.nativeReviewToken)
                }
                FileOutputStream(File(recovery, "fixture.properties")).use { file ->
                    receipt.store(file, "Disposable archive process recovery")
                    file.fd.sync()
                }
                keepForRecovery = true
                val witness = if (interruptPublication) "pending_before_publication" else "retained_exact_fixture"
                Log.i("ChunksArchiveStages", "archive_cold_phase=$witness")
            }
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            retireArchiveFixture(primary,
                { if (!keepForRecovery && timingAttempted) {
                    assertTrue(settings.save(initial))
                    assertEquals(initial, settings.read())
                } },
                { if (!keepForRecovery) approvalOwner?.let {
                    revokeArchiveFixtureApproval(settings, it.infoHash, it.savePath, it.nativeReviewToken)
                } },
                { if (!keepForRecovery) output?.let(::removeArchiveFixtureOutput) },
                { removeArchiveFixtureJob(engine, added) }
            )
        }
    }

    private fun verifyColdAutomaticArchive(fixture: File, interrupted: Boolean = false) {
        val receipt = Properties().apply { File(fixture, "fixture.properties").inputStream().use { load(it) } }
        val key = requireNotNull(receipt.getProperty("operation"))
        require(key.matches(Regex("[0-9a-f]{32}")))
        assertNotEquals(receipt.getProperty("process"), Process.myPid().toString())
        val settings = LocalArchiveAutomaticSettings(context)
        assertEquals(LocalArchiveAutomaticSettings.Values(true, true), settings.read())
        val source = File(fixture, "scheduled")
        val engine = LocalEngineHolder.get(context)
        val added = (engine.addStoppedChecked(File(fixture, "source.torrent").readBytes(), source)
            as LocalAddResult.AddedStopped).status
        var ownedOutput: android.net.Uri? = null
        var verifiedRecovery = false
        var primary: Throwable? = null
        try {
            val journalRoot = OwnedMediaStorePublicationJournal.journalRoot(context)
            val before = journalRoot.toFile().list().orEmpty().toSet()
            val record = requireNotNull(OwnedMediaStorePublicationJournal.parse(key,
                ExclusiveFsyncJournal.readCompleteLines(journalRoot.resolve("$key.log"))))
            val output = android.net.Uri.parse(requireNotNull(record.rowUri)).also { ownedOutput = it }
            assertNotEquals(receipt.getProperty("nativeToken"), added.nativeReviewToken)
            assertFalse(settings.approved(added.infoHash, added.savePath, added.nativeReviewToken))
            assertNull(settings.automaticApproval(added.infoHash, added.savePath, added.nativeReviewToken))
            // The rule saved before the process died covers the new registration; nothing else does.
            assertEquals(!interrupted, settings.automaticApproval(added.infoHash, added.savePath, added.nativeReviewToken,
                recordIdentity = added.infoHash) != null)
            assertEquals(before, journalRoot.toFile().list().orEmpty().toSet())
            assertTrue(settings.setApproved(added.infoHash, added.savePath, added.nativeReviewToken, true))
            assertTrue(engine.beginStoppedVerification(added.infoHash))
            val deadline = System.nanoTime() + 30_000_000_000L
            var review: LocalArchiveInventory.Review? = null
            while (System.nanoTime() < deadline && review == null) {
                val status = engine.status(added.infoHash)
                if (status?.stopped == true && !status.stopsAfterCheck &&
                    status.state != LocalTransferState.CHECKING &&
                    status.progressPpm in 1 until 1_000_000) {
                    review = LocalArchiveInventory.review(engine, added.infoHash)?.takeIf {
                        !it.allFilesVerified && it.candidates.singleOrNull()?.allListedComplete == true
                    }
                }
                if (review == null) Thread.sleep(100)
            }
            val current = requireNotNull(review) { "Cold source did not regain verified archive bytes" }
            val result = LocalRarDownloadsExtraction.extractAutomatically(context, engine, current,
                current.candidates.single(), context.cacheDir,
                LocalRarDownloadsExtraction.Worker { _, _, _, _ -> throw AssertionError("Cold receipt replayed decode") }
            ) { settings.approved(current.infoHash, current.savePath, current.nativeToken) }
            if (interrupted) {
                assertEquals(LocalRarDownloadsExtraction.Outcome.NeedsAttention(key), result)
                assertEquals(OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PENDING,
                    OwnedMediaStorePublicationJournal.assess(context, key).verdict)
            } else assertEquals(LocalRarDownloadsExtraction.Outcome.PreviouslyPublished(key), result)
            assertEquals(before, journalRoot.toFile().list().orEmpty().toSet())
            val bytes = requireNotNull(context.contentResolver.openInputStream(output)).use { it.readBytes() }
            assertEquals(1048, bytes.size)
            assertEquals(record.expectedSha256,
                MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) })
            verifiedRecovery = true
            val witness = if (interrupted) "pending_preserved_no_decode" else "exact_receipt_reused_no_decode"
            Log.i("ChunksArchiveStages", "archive_cold_phase=$witness")
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            retireArchiveFixture(primary,
                { if (!interrupted) assertTrue(settings.save(LocalArchiveAutomaticSettings.Values())) },
                { revokeArchiveFixtureApproval(settings, added.infoHash, added.savePath, added.nativeReviewToken) },
                { if (verifiedRecovery) ownedOutput?.let(::removeArchiveFixtureOutput) },
                {
                    removeArchiveFixtureJob(engine, added)
                    if (verifiedRecovery) assertTrue(fixture.deleteRecursively())
                }
            )
        }
    }

    private fun verifyAutomaticOptionsRenderAndPersist(review: LocalArchiveInventory.Review) {
        val settings = LocalArchiveAutomaticSettings(context)
        val initial = settings.read()
        assertEquals(LocalArchiveAutomaticSettings.Values(), initial)
        val masterLabel = "Auto-extract archives"
        val earlyLabel = "Extract completed archives before torrent finishes"
        var timingActionAttempted = false
        var primary: Throwable? = null
        fun changeTiming(label: String) {
            timingActionAttempted = true
            LazyComposeActions.activateOnce(compose, hasText(label) and isEnabled(), timeoutMillis = 10_000)
        }
        try {
            compose.runOnIdle { archiveScreen.value = { LocalArchiveOptions() } }
            fun settled(label: String, state: ToggleableState, enabled: Boolean): Boolean {
                val enabledState = if (enabled) isEnabled() else isNotEnabled()
                val match = hasText(label) and enabledState and
                    SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, state)
                return compose.onAllNodes(match).fetchSemanticsNodes().size == 1
            }
            compose.waitUntil(10_000) {
                settled(masterLabel, ToggleableState.Off, true) && settled(earlyLabel, ToggleableState.Off, false)
            }
            val master = compose.onNodeWithText(masterLabel)
            val early = compose.onNodeWithText(earlyLabel)
            master.assertIsOff()
            early.assertIsOff().assertIsNotEnabled()
            changeTiming(masterLabel)
            compose.waitUntil(10_000) {
                settings.read().enabled && settled(masterLabel, ToggleableState.On, true) &&
                    settled(earlyLabel, ToggleableState.Off, true)
            }
            master.assertIsOn()
            changeTiming(earlyLabel)
            compose.waitUntil(10_000) {
                settings.read().early && settled(masterLabel, ToggleableState.On, true) &&
                    settled(earlyLabel, ToggleableState.On, true)
            }
            early.assertIsOn()
            changeTiming(masterLabel)
            compose.waitUntil(10_000) {
                !settings.read().enabled && settled(masterLabel, ToggleableState.Off, true) &&
                    settled(earlyLabel, ToggleableState.Off, false)
            }
            master.assertIsOff()
            early.assertIsOff().assertIsNotEnabled()
            assertEquals(LocalArchiveAutomaticSettings.Values(false, true), LocalArchiveAutomaticSettings(context).read())
            assertFalse(settings.approved(review.infoHash, review.savePath, review.nativeToken))
            assertTrue(settings.setApproved(review.infoHash, review.savePath, review.nativeToken, true))
            assertTrue(LocalArchiveAutomaticSettings(context).approved(review.infoHash, review.savePath, review.nativeToken))
            assertFalse(settings.approved(review.infoHash, review.savePath + "/other", review.nativeToken))
            assertFalse(settings.approved(review.infoHash, review.savePath, review.nativeToken + ":other"))
            assertFalse(settings.approved("remote:" + review.infoHash, review.savePath, review.nativeToken))
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            retireArchiveFixture(primary,
                { revokeArchiveFixtureApproval(settings, review.infoHash, review.savePath, review.nativeToken) },
                { if (timingActionAttempted) {
                    // LocalArchiveOptions enables its master control only after
                    // its IO write ends, including an explicit save refusal.
                    compose.waitUntil(10_000) {
                        compose.onAllNodes(hasText(masterLabel) and isEnabled())
                            .fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
                    }
                    assertTrue(settings.save(initial))
                    assertEquals(initial, settings.read())
                } },
                {
                    compose.runOnIdle { archiveScreen.value = null }
                    compose.waitForIdle()
                }
            )
        }
    }

    /** Pinned text corpus is staged only in the archive qualification test APK. */
    private fun verifyWorkerCorpus() {
        val readable = (1..3).map { "readable.part$it.rar" }
        val groups = listOf(listOf("rar3-old.rar", "rar3-old.r00", "rar3-old.r01"),
            (1..3).map { "rar3-vols.part$it.rar" }, (1..3).map { "rar5-vols.part$it.rar" })
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val passwordCases = mapOf(
            "rar4_encrypted.rar" to RarVolumeStructure.ENCRYPTED_ENTRIES,
            "rar4_solid_encrypted_filenames.rar" to RarVolumeStructure.ENCRYPTED_HEADERS,
            "rar3-comment-hpsw.rar" to RarVolumeStructure.ENCRYPTED_HEADERS,
            "rar5-hpsw.rar" to RarVolumeStructure.ENCRYPTED_HEADERS,
            "rar3-comment-psw.rar" to RarVolumeStructure.ENCRYPTED_ENTRIES,
            "rar5-psw.rar" to RarVolumeStructure.ENCRYPTED_ENTRIES,
            "rar5-psw-blake.rar" to RarVolumeStructure.ENCRYPTED_ENTRIES)
        val originals = (groups.flatten() + passwordCases.keys).associateWith { name ->
            assets.open("rar-worker-corpus/$name").use { it.readBytes() }
        }.toMutableMap()
        // Test-only copy of the pinned RAR4 text volumes. Change just the fixed-width file
        // name and its header checksum. Leave payload, original corpus and all other fields intact.
        for ((i, name) in readable.withIndex()) {
            val copy = originals.getValue(groups[1][i]).copyOf()
            assertEquals("bigfile.txt", String(copy, 57, 11, Charsets.US_ASCII))
            fun checksum() = java.util.zip.CRC32().apply { update(copy, 22, 48) }.value.toInt() and 65535
            assertEquals(checksum(), (copy[20].toInt() and 255) or ((copy[21].toInt() and 255) shl 8))
            "A, (01).srt".toByteArray(Charsets.US_ASCII).copyInto(copy, 57)
            val crc = checksum()
            copy[20] = crc.toByte()
            copy[21] = (crc ushr 8).toByte()
            originals[name] = copy
        }
        fun text(lines: Int) = buildString {
            for (i in 1..lines) append(i.toString().padStart(40)).append('\n')
        }.toByteArray(Charsets.US_ASCII)
        val expected = text(5000) + text(50)
        val members = listOf(
            LocalArchiveOutputManifest.Member("vols/bigfile.txt", 205000,
                "57613b4a0d18b31472c9abe90780dcaf834f4edf48e79008f027a99710cf3632"),
            LocalArchiveOutputManifest.Member("vols/smallfile.txt", 2050,
                "6805973b24128edda3148235c77a7f7b5a7a9be6272bc882a6e030871b2b18d1"))
        val root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "archive-corpus").toFile()
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        try {
            val seed = File(root, "Corpus").apply { assertTrue(mkdir()) }
            val stage = File(root, "stage").apply { assertTrue(mkdir()) }
            originals.forEach { (name, bytes) -> File(seed, name).writeBytes(bytes) }
            val metadata = TorrentBuilder().flags(TorrentBuilder.V1_ONLY).path(seed).pieceSize(16384)
                .generate().entry().bencode()
            engine.start()
            val hash = (engine.addStoppedChecked(metadata, root) as LocalAddResult.AddedStopped).status.infoHash
            assertTrue(engine.beginStoppedVerification(hash))
            val deadline = System.nanoTime() + 30_000_000_000L
            var verified: LocalArchiveInventory.Review? = null
            while (System.nanoTime() < deadline) {
                val state = engine.status(hash)
                if (state?.stopped == true && !state.stopsAfterCheck && state.state != LocalTransferState.CHECKING &&
                    state.progressPpm == 1_000_000) {
                    val current = LocalArchiveInventory.review(engine, hash)
                    if (current?.allFilesVerified == true) { verified = current; break }
                }
                Thread.sleep(100)
            }
            val review = requireNotNull(verified) { "No stopped native corpus readback" }
            assertEquals(4 + passwordCases.size, review.candidates.size)
            val port: LocalDetailsPort = EngineLocalDetailsPort(engine)
            val block = buildString {
                repeat(512) { append(it.toString().padStart(3, '0')).append('\n') }
            }.toByteArray(Charsets.US_ASCII)
            for ((name, expectedStatus) in passwordCases) {
                val candidate = review.candidates.single {
                    it.volumes.singleOrNull()?.file?.path?.substringAfterLast('/') == name
                }
                assertEquals(name, expectedStatus, LocalArchiveInventory.inspectHeaders(engine, review, candidate))
                if (name == "rar5-hpsw.rar") {
                    val before = OwnedMediaStorePublicationJournal.journalRoot(context).toFile().list().orEmpty().toSet()
                    compose.runOnIdle {
                        archiveScreen.value = {
                            Column(Modifier.verticalScroll(rememberScrollState())) {
                                LocalArchiveTransferActions(review, candidate, { port }, null, encrypted = true)
                            }
                        }
                    }
                    val reviewLabel = "Review files inside this archive"
                    val passwordLabel = "Archive password required"
                    compose.waitUntil(15_000) {
                        compose.onAllNodes(hasText(reviewLabel)).fetchSemanticsNodes().size == 1
                    }
                    compose.onNodeWithText(reviewLabel).assertIsNotEnabled()
                    compose.onNodeWithText(passwordLabel).assertExists()
                    compose.onNodeWithTag(ChunksSemantics.DETAILS_ARCHIVE_PASSWORD)
                        .performScrollTo().performTextReplacement("password")
                    compose.onNodeWithText(reviewLabel).performScrollTo().performClick()
                    val saveLabel = "Extract now · file 2 · stest2.txt"
                    compose.waitUntil(30_000) {
                        compose.onAllNodes(hasText(saveLabel)).fetchSemanticsNodes().size == 1
                    }
                    compose.onNodeWithText(saveLabel).assertIsNotEnabled()
                    compose.onNodeWithText("Close archive file review").performScrollTo().performClick()
                    compose.onNodeWithText(reviewLabel).assertIsNotEnabled()
                    compose.runOnIdle { archiveScreen.value = null }
                    compose.waitForIdle()
                    assertEquals(before, OwnedMediaStorePublicationJournal.journalRoot(context).toFile().list().orEmpty().toSet())
                    Log.i("ChunksArchiveStages", "manual_password_review=verified fresh_secret_required=true no_publication=true")
                }
                fun unlock(action: LocalRarDownloadsExtraction.Manual, value: String): LocalRarDownloadsExtraction.Outcome {
                    val secret = value.toByteArray(Charsets.US_ASCII)
                    val attempt = LocalRarDownloadsExtraction.Manual.Unlock(action, secret)
                    assertFalse(attempt.toString().contains(value))
                    return port.extractArchive(context, review, candidate, attempt).also {
                        assertTrue(secret.all { it.toInt() == 0 })
                    }
                }
                val inspect = LocalRarDownloadsExtraction.Manual.Inspect
                assertEquals(LocalRarDownloadsExtraction.Outcome.Refused, port.extractArchive(context, review, candidate, inspect))
                assertEquals(LocalRarDownloadsExtraction.Outcome.Refused, unlock(inspect, "incorrect"))
                if (name.startsWith("rar3-") || name == "rar4_encrypted.rar") {
                    // Empty encrypted entries cannot establish correctness. The other archive
                    // needs different passwords for b.txt and d.txt. Never offer partial output.
                    assertEquals(LocalRarDownloadsExtraction.Outcome.Refused, unlock(inspect, "password"))
                    continue
                }
                val contents = unlock(inspect, "password") as LocalRarDownloadsExtraction.Outcome.Contents
                val solid = name == "rar4_solid_encrypted_filenames.rar"
                val paths = if (solid) listOf("a.txt", "b.txt", "c.txt", "d.txt") else listOf("stest1.txt", "stest2.txt")
                assertEquals(paths, contents.files.map { it.member.path })
                val choice = contents.files.last()
                val save = LocalRarDownloadsExtraction.Manual.Save(choice)
                assertEquals(LocalRarDownloadsExtraction.Outcome.Refused, unlock(save, "incorrect"))
                val receipt = (unlock(save, "password") as LocalRarDownloadsExtraction.Outcome.Published).receipt
                try {
                    assertEquals(choice.operationId, receipt.operationId)
                    val expectedFile = if (solid) "This is from d.txt".toByteArray(Charsets.US_ASCII) else block
                    assertArrayEquals(expectedFile, requireNotNull(context.contentResolver.openInputStream(receipt.uri)).use { it.readBytes() })
                    assertArrayEquals(originals.getValue(name), File(seed, name).readBytes())
                } finally {
                    assertEquals(1, context.contentResolver.delete(receipt.uri, null, null))
                }
            }
            var prior: LocalRarMember? = null
            for ((index, names) in groups.withIndex()) {
                val group = review.candidates.single { it.volumes.map { v -> v.file.path.substringAfterLast('/') } == names }
                val worker = LocalRarAndroidWorker(context) { false }
                requireNotNull(LocalArchiveInventory.captureExactDiskStage(engine, review, group, stage)).use { inputs ->
                    for (missing in listOf(true, false)) {
                        requireNotNull(inputs.withReadOnlyVolumes { all ->
                            val roster = if (missing) listOf(all.first(), all.last()) else all
                            var attempted = false
                            val result = LocalArchiveOutputStage.withVerifiedOutput(stage, expected.size.toLong(), { false },
                                decodeAndRetire = { output, budget ->
                                    attempted = true
                                    worker.decodeAndRetire(index == 0, roster, output, budget)
                                }) { manifest, bytes ->
                                assertFalse("Incomplete volume set reached the consumer", missing)
                                assertEquals(members, manifest.members)
                                assertArrayEquals(expected, bytes.readBytes())
                                true
                            }
                            assertTrue("Decoder handoff was not reached", attempted)
                            if (missing) assertNull(result) else assertEquals(true, result)
                            true
                        })
                        originals.forEach { (name, bytes) -> assertArrayEquals(bytes, File(seed, name).readBytes()) }
                    }
                }
                val inspected = port.extractArchive(context, review, group, LocalRarDownloadsExtraction.Manual.Inspect)
                    as LocalRarDownloadsExtraction.Outcome.Contents
                assertEquals(members, inspected.files.map { it.member })
                val selected = inspected.files[index % 2]
                val request = LocalRarDownloadsExtraction.Manual.Save(selected)
                prior?.let {
                    // Same decoded files, different volume bytes. A choice cannot cross groups.
                    assertEquals(LocalRarDownloadsExtraction.Outcome.Refused,
                        port.extractArchive(context, review, group, LocalRarDownloadsExtraction.Manual.Save(it)))
                }
                prior = selected
                val saved = port.extractArchive(context, review, group, request)
                    as LocalRarDownloadsExtraction.Outcome.Published
                try {
                    assertEquals(selected.operationId, saved.receipt.operationId)
                    val data = requireNotNull(context.contentResolver.openInputStream(saved.receipt.uri)).use { it.readBytes() }
                    assertArrayEquals(if (index % 2 == 0) text(5000) else text(50), data)
                    assertEquals(LocalRarDownloadsExtraction.Outcome.PreviouslyPublished(selected.operationId),
                        port.extractArchive(context, review, group, request))
                    originals.forEach { (name, bytes) -> assertArrayEquals(bytes, File(seed, name).readBytes()) }
                } finally {
                    assertEquals(1, context.contentResolver.delete(saved.receipt.uri, null, null))
                }
                assertTrue(requireNotNull(stage.list()).isEmpty())
            }
            val renamed = review.candidates.single {
                it.volumes.map { volume -> volume.file.path.substringAfterLast('/') } == readable
            }
            compose.runOnIdle {
                archiveScreen.value = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        LocalArchiveTransferActions(review, renamed, { port }, null, encrypted = false)
                    }
                }
            }
            compose.waitUntil(15_000) {
                compose.onAllNodes(hasText("Review files inside this archive")).fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithText("Review files inside this archive").performScrollTo().performClick()
            val proposed = "Extract now · file 1 · A_ (01).srt"
            compose.waitUntil(30_000) { compose.onAllNodes(hasText(proposed)).fetchSemanticsNodes().size == 1 }
            compose.onNodeWithText("Save as A_ (01).srt with a unique suffix. Commas become underscores in Downloads.").assertExists()
            compose.onNodeWithText("Close archive file review").performScrollTo().performClick()
            compose.runOnIdle { archiveScreen.value = null }
            compose.waitForIdle()
            val inspected = port.extractArchive(context, review, renamed, LocalRarDownloadsExtraction.Manual.Inspect)
                as LocalRarDownloadsExtraction.Outcome.Contents
            val choice = inspected.files.first()
            assertEquals(members.first().copy(path = "vols/A, (01).srt"), choice.member)
            assertEquals("A_ (01).srt", choice.requestedName)
            val saved = port.extractArchive(context, review, renamed, LocalRarDownloadsExtraction.Manual.Save(choice))
                as LocalRarDownloadsExtraction.Outcome.Published
            try {
                assertEquals(choice.operationId, saved.receipt.operationId)
                assertTrue(saved.receipt.publishedName.startsWith("A_ (01)-"))
                assertTrue(saved.receipt.publishedName.endsWith(".srt"))
                requireNotNull(context.contentResolver.openInputStream(saved.receipt.uri)).use {
                    assertArrayEquals(text(5000), it.readBytes())
                }
                originals.forEach { (name, bytes) -> assertArrayEquals(bytes, File(seed, name).readBytes()) }
            } finally {
                assertEquals(1, context.contentResolver.delete(saved.receipt.uri, null, null))
            }
            assertTrue(requireNotNull(stage.list()).isEmpty())
            assertTrue(requireNotNull(engine.status(hash)).stopped)
        } finally {
            try { engine.close() } finally { root.deleteRecursively() }
        }
    }

    private fun verifyMultiFileAutomaticRar(
        engine: LocalTorrentEngine, port: LocalDetailsPort, review: LocalArchiveInventory.Review,
        candidate: io.github.gamesbyian.chunks.model.RarVolumeCandidates.Candidate,
        members: List<RarStoreVolumeFixture.Generated>, published: MutableList<android.net.Uri>
    ) {
        assertTrue(candidate.volumes.size >= 2)
        val settings = LocalArchiveAutomaticSettings(context)
        val initial = settings.read()
        assertTrue(settings.save(LocalArchiveAutomaticSettings.Values(enabled = true, early = false)))
        try {
            fun automatic(worker: LocalRarDownloadsExtraction.Worker) = LocalRarDownloadsExtraction
                .extractAutomatically(context, engine, review, candidate, context.cacheDir, worker) { true }
            assertEquals(LocalRarDownloadsExtraction.Outcome.PublishedAll(2, 0, false),
                automatic(LocalRarAndroidWorker(context) { false }))
            val inspected = port.extractArchive(context, review, candidate, LocalRarDownloadsExtraction.Manual.Inspect)
                as LocalRarDownloadsExtraction.Outcome.Contents
            assertEquals(listOf("Multi.mkv", "Multi.en.srt", "Notes/readme.txt"), inspected.files.map { it.member.path })
            for ((index, choice) in inspected.files.withIndex().take(2)) {
                val evidence = requireNotNull(OwnedMediaStorePublicationJournal.readEvidence(context, choice.operationId))
                val uri = android.net.Uri.parse(requireNotNull(evidence.rowUri)).also { published += it }
                val sha = MessageDigest.getInstance("SHA-256")
                requireNotNull(context.contentResolver.openInputStream(uri)).use { sha.update(it.readBytes()) }
                assertEquals(members[index].sha256, sha.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
            }
            assertNull(OwnedMediaStorePublicationJournal.readEvidence(context, inspected.files[2].operationId))
            // A completed automatic subset is not decoded again, and is never a whole-group record.
            assertEquals(LocalRarDownloadsExtraction.Outcome.PublishedAll(0, 2, false),
                automatic { _, _, _, _ -> throw AssertionError("Completed automatic subset decoded again") })
            assertTrue(LocalArchiveSourceCleanup.check(context, engine, review, candidate)
                is LocalArchiveSourceCleanup.Check.NotEligible)
            // Saving the rest by hand reuses both receipts and completes the group for cleanup.
            assertEquals(LocalRarDownloadsExtraction.Outcome.PublishedAll(1, 2, true), port.extractArchive(context,
                review, candidate, LocalRarDownloadsExtraction.Manual.SaveAll(inspected.files)))
            published += android.net.Uri.parse(requireNotNull(OwnedMediaStorePublicationJournal
                .readEvidence(context, inspected.files[2].operationId)?.rowUri))
            assertTrue(LocalArchiveSourceCleanup.check(context, engine, review, candidate)
                is LocalArchiveSourceCleanup.Check.Eligible)
            Log.i("ChunksArchiveStages", "rar_automatic_multi saved=2 skipped_nested=1 no_redecode=true cleanup_after_rest=true")
        } finally {
            assertTrue(settings.save(initial))
        }
    }

    /** Over the private-copy budget: the real worker decodes volumes pinned in place. */
    private fun verifyLargeArchiveReadInPlace() {
        val root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "archive-large").toFile()
        // Cleanup eligibility requires a durable default layout and a stopped priority review.
        val stateDir = File(root, "engine-state").apply { assertTrue(mkdir()) }
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = stateDir))
        val published = mutableListOf<android.net.Uri>()
        try {
            val payload = File(root, "Large release").apply { assertTrue(mkdir()) }
            val size = 136L * 1024 * 1024 + 4099
            val subtitles = 70_001L
            val members = RarStoreVolumeFixture.writeRar5(payload, "Large Show",
                listOf("Large Show.mkv" to size, "Subs/Large Show.en.srt" to subtitles), 3 * 1024 * 1024, 2026)
            val generated = members.first()
            assertTrue(generated.volumes.size > 32)
            // A small single-video group in the same torrent keeps the private-copy path.
            val clip = RarStoreVolumeFixture.writeRar5(payload, "Clip", "Clip.mkv", 600_003L, 250_000, 77)
            // A multi-file group: automatic extraction saves its two top-level typed files only.
            val multi = RarStoreVolumeFixture.writeRar5(payload, "Multi", listOf("Multi.mkv" to 500_009L,
                "Multi.en.srt" to 9_001L, "Notes/readme.txt" to 4_003L), 200_000, 91)
            fun digest(file: File) = MessageDigest.getInstance("SHA-256").let { sha ->
                file.inputStream().use { input ->
                    val buffer = ByteArray(1 shl 20)
                    while (true) { val n = input.read(buffer); if (n < 0) break; sha.update(buffer, 0, n) }
                }
                sha.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            }
            val originals = (generated.volumes + clip.volumes + multi.first().volumes).associate { it.name to digest(it) }
            val metadata = TorrentBuilder().flags(TorrentBuilder.V1_ONLY).path(payload).pieceSize(1 shl 20)
                .generate().entry().bencode()
            engine.start()
            val hash = (engine.addStoppedChecked(metadata, root) as LocalAddResult.AddedStopped).status.infoHash
            assertTrue(engine.beginStoppedVerification(hash))
            val deadline = System.nanoTime() + 120_000_000_000L
            var verified: LocalArchiveInventory.Review? = null
            while (System.nanoTime() < deadline) {
                val state = engine.status(hash)
                if (state?.stopped == true && !state.stopsAfterCheck && state.state != LocalTransferState.CHECKING &&
                    state.progressPpm == 1_000_000) {
                    val current = LocalArchiveInventory.review(engine, hash)
                    if (current?.allFilesVerified == true) { verified = current; break }
                }
                Thread.sleep(200)
            }
            val review = requireNotNull(verified) { "No stopped native readback of the large archive" }
            assertTrue("Archive fixture checkpoint", engine.saveResumeDataFor(hash))
            org.junit.Assert.assertNotNull("Archive fixture stopped layout", engine.readStoppedFilePriorities(hash))
            val group = review.candidates.single { it.stem == "Large Show" }
            assertEquals(generated.volumes.size, group.volumes.size)
            val small = review.candidates.single { it.stem == "Clip" }
            assertTrue(LocalArchiveInventory.canStageExactBytes(small))
            // The whole-group operation automatic extraction and cleanup share publishes a flat video.
            val clipped = LocalRarDownloadsExtraction.extract(context, engine, review, small, context.cacheDir,
                LocalRarAndroidWorker(context) { false }) { true } as LocalRarDownloadsExtraction.Outcome.Published
            published += clipped.receipt.uri
            assertTrue(clipped.receipt.publishedName.startsWith("Clip-") && clipped.receipt.publishedName.endsWith(".mkv"))
            assertEquals(clip.sha256, MessageDigest.getInstance("SHA-256").let { sha ->
                requireNotNull(context.contentResolver.openInputStream(clipped.receipt.uri)).use { sha.update(it.readBytes()) }
                sha.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            })
            assertTrue(LocalArchiveSourceCleanup.check(context, engine, review, small) is LocalArchiveSourceCleanup.Check.Eligible)
            assertFalse(LocalArchiveInventory.canStageExactBytes(group))
            assertTrue(LocalArchiveInventory.canPinExactBytes(group))
            val port: LocalDetailsPort = EngineLocalDetailsPort(engine)
            verifyMultiFileAutomaticRar(engine, port, review, review.candidates.single { it.stem == "Multi" },
                multi, published)
            val inspected = port.extractArchive(context, review, group, LocalRarDownloadsExtraction.Manual.Inspect)
                as LocalRarDownloadsExtraction.Outcome.Contents
            assertEquals(listOf(LocalArchiveOutputManifest.Member("Large Show.mkv", size, generated.sha256),
                LocalArchiveOutputManifest.Member("Subs/Large Show.en.srt", subtitles, members.last().sha256)),
                inspected.files.map { it.member })
            assertTrue(LocalArchiveSourceCleanup.check(context, engine, review, group) is LocalArchiveSourceCleanup.Check.NotEligible)
            val all = LocalRarDownloadsExtraction.Manual.SaveAll(inspected.files)
            assertEquals(LocalRarDownloadsExtraction.Outcome.PublishedAll(2, 0, true),
                port.extractArchive(context, review, group, all))
            val receipts = inspected.files.map { choice ->
                val evidence = requireNotNull(OwnedMediaStorePublicationJournal.readEvidence(context, choice.operationId))
                assertEquals(OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED,
                    OwnedMediaStorePublicationJournal.assess(context, choice.operationId).verdict)
                android.net.Uri.parse(requireNotNull(evidence.rowUri)).also { published += it } to evidence
            }
            for ((index, receipt) in receipts.withIndex()) {
                val readback = MessageDigest.getInstance("SHA-256")
                var length = 0L
                requireNotNull(context.contentResolver.openInputStream(receipt.first)).use { input ->
                    val buffer = ByteArray(1 shl 20)
                    while (true) { val n = input.read(buffer); if (n < 0) break; readback.update(buffer, 0, n); length += n }
                }
                assertEquals(members[index].size, length)
                assertEquals(members[index].sha256, readback.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
            }
            assertEquals(LocalRarDownloadsExtraction.Outcome.PublishedAll(0, 2, true),
                port.extractArchive(context, review, group, all))
            val eligible = LocalArchiveSourceCleanup.check(context, engine, review, group)
                as LocalArchiveSourceCleanup.Check.Eligible
            assertEquals("2 extracted files", eligible.outputName)
            assertEquals(size + subtitles, eligible.outputBytes)
            (generated.volumes + clip.volumes + multi.first().volumes)
                .forEach { assertEquals(originals.getValue(it.name), digest(it)) }
            Log.i("ChunksArchiveStages", "large_in_place volumes=${group.volumes.size} bytes=$size " +
                "published_verified=true deduplicated=true originals_intact=true")
            Log.i("ChunksArchiveStages", "extract_all members=2 cleanup_eligible=true")
            Log.i("ChunksArchiveStages", "automatic_flat_video published_verified=true cleanup_eligible=true")
        } finally {
            try {
                published.forEach { assertEquals(1, context.contentResolver.delete(it, null, null)) }
            } finally {
                try { engine.close() } finally { root.deleteRecursively() }
            }
        }
    }

    private fun writeZip(target: File, members: List<Triple<String, Long, Boolean>>, seed: Long): List<String> {
        fun fill(random: java.util.Random, size: Long, each: (ByteArray, Int) -> Unit) {
            val buffer = ByteArray(1 shl 20)
            var left = size
            while (left > 0) {
                val n = minOf(left, buffer.size.toLong()).toInt()
                random.nextBytes(buffer)
                each(buffer, n)
                left -= n
            }
        }
        val digests = mutableListOf<String>()
        java.util.zip.ZipOutputStream(target.outputStream().buffered(1 shl 20)).use { zip ->
            for ((index, member) in members.withIndex()) {
                val (name, size, stored) = member
                val crc = java.util.zip.CRC32()
                val sha = MessageDigest.getInstance("SHA-256")
                fill(java.util.Random(seed + index), size) { b, n -> crc.update(b, 0, n); sha.update(b, 0, n) }
                digests += sha.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                zip.putNextEntry(java.util.zip.ZipEntry(name).apply {
                    if (stored) { method = java.util.zip.ZipEntry.STORED; this.size = size; compressedSize = size; this.crc = crc.value }
                })
                fill(java.util.Random(seed + index), size) { b, n -> zip.write(b, 0, n) }
                zip.closeEntry()
            }
        }
        return digests
    }

    /** A complete ZIP inside a real Local torrent, pinned in place, reviewed and saved member by member. */
    private fun verifyBoundZipCleanup(pure: Boolean) {
        val root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "zip-bound").toFile()
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = File(root, "state").apply { check(mkdir()) })
        val published = mutableListOf<android.net.Uri>()
        try {
            val folder = File(root, "release").apply { check(mkdir()) }
            val zip = File(folder, "archive.zip")
            val inside = "Show-${UUID.randomUUID()}.mkv"
            val digest = writeZip(zip, listOf(Triple(inside, 50001L, false)), 28).single()
            val original = zip.readBytesDigest()
            val other = File(folder, "keep.txt").apply { writeText("independent") }
            val metadata = TorrentBuilder().path(folder).pieceSize(16384).apply {
                if (pure) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val identity = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(metadata).identity
            assertEquals(pure, identity.v1 == null)
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                val added = (engine.addStoppedChecked(metadata, root, identity) as LocalAddResult.AddedStopped).status
                assertEquals(io.github.gamesbyian.chunks.engine.LocalCommandOutcome.VERIFIED,
                    engine.recheckRegistration(added).outcome)
                assertTrue(engine.saveResumeDataFor(added.infoHash))
                val port = EngineLocalDetailsPort(engine)
                val review = requireNotNull(port.zipReview(added.infoHash))
                assertEquals(identity, review.full)
                val file = review.zips.single()
                val checked = port.inspectZip(context, review, file) { true } as LocalZipTransferExtraction.Inspection.Verified
                assertEquals(LocalZipTransferExtraction.Outcome.Saved(1, 0, 0, 1, wholeArchive = true),
                    port.saveZipMembers(context, review, checked, setOf(inside)) { true })
                val key = LocalZipTransferExtraction.operationId(context, review, checked, checked.members.single())
                published += android.net.Uri.parse(requireNotNull(OwnedMediaStorePublicationJournal.readEvidence(context, key)?.rowUri))
                fun refused(r: LocalZipTransferExtraction.Review) {
                    assertTrue(port.checkZipCleanup(context, r, file) { false } is LocalArchiveSourceCleanup.Check.NotEligible)
                }
                refused(review.copy(full = null))
                refused(review.copy(token = "expired"))
                val approval = port.checkZipCleanup(context, review, file) { false } as LocalArchiveSourceCleanup.Check.Eligible
                assertTrue(port.removeArchiveVolumes(context, approval) { true } is LocalArchiveSourceCleanup.Removal.Refused)
                val moved = File(root, "old")
                check(folder.renameTo(moved) && folder.mkdir())
                for (entry in requireNotNull(moved.listFiles())) check(entry.renameTo(File(folder, entry.name)))
                assertTrue(port.removeArchiveVolumes(context, approval) { false } is LocalArchiveSourceCleanup.Removal.Refused)
                assertEquals(original, zip.readBytesDigest())
                assertTrue(requireNotNull(engine.files(added.infoHash)).single { it.index == file.index }.wanted)
                val fresh = port.checkZipCleanup(context, review, file) { false } as LocalArchiveSourceCleanup.Check.Eligible
                assertTrue(port.removeArchiveVolumes(context, fresh) { false } is LocalArchiveSourceCleanup.Removal.Removed)
                assertFalse(zip.exists())
                assertEquals("independent", other.readText())
                assertEquals(OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED,
                    OwnedMediaStorePublicationJournal.assess(context, key).verdict)
                assertEquals(digest, requireNotNull(OwnedMediaStorePublicationJournal.readEvidence(context, key)).expectedSha256)
            }
            LocalTorrentEngine(config).use { cold ->
                cold.start()
                val status = requireNotNull(cold.exactStatus(identity))
                assertTrue(status.stopped)
                val files = requireNotNull(cold.files(status.infoHash))
                assertFalse(files.single { it.path.endsWith(".zip") }.wanted)
                assertTrue(files.single { it.path.endsWith(".txt") }.wanted)
                assertFalse(zip.exists())
                assertEquals("independent", other.readText())
            }
        } finally {
            published.forEach { context.contentResolver.delete(it, null, null) }
            root.deleteRecursively()
        }
    }

    private fun verifyZipInTransfer() {
        val root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "archive-zip").toFile()
        // Cleanup eligibility requires a durable default layout and a stopped priority review.
        val stateDir = File(root, "engine-state").apply { assertTrue(mkdir()) }
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = stateDir))
        val published = mutableListOf<android.net.Uri>()
        try {
            val payload = File(root, "Zip release").apply { assertTrue(mkdir()) }
            val video = 132L * 1024 * 1024 + 517
            val big = File(payload, "Big.zip")
            val digests = writeZip(big, listOf(Triple("Season/Big Show.mkv", video, true),
                Triple("Notes, v1.txt", 300_001L, false), Triple("tool.exe", 4_096L, false)), 2027)
            val bad = File(payload, "Bad.zip")
            writeZip(bad, listOf(Triple("Bad.mkv", 200_000L, true)), 9)
            java.io.RandomAccessFile(bad, "rw").use { file -> file.seek(1_000); val b = file.read(); file.seek(1_000); file.write(b xor 1) }
            writeZip(File(payload, "Evil.zip"), listOf(Triple("../evil.txt", 1_000L, true)), 5)
            writeZip(File(payload, "Auto.zip"), listOf(Triple("Auto clip.mkv", 400_003L, true),
                Triple("Folder/Inner.srt", 2_001L, false), Triple("Comma, name.txt", 3_001L, false)), 21)
            val pack = File(payload, "Pack.zip")
            val packDigests = writeZip(pack, listOf(Triple("Pack/Episode.mkv", 3_000_001L, false),
                Triple("Pack/Episode.en.srt", 40_003L, false)), 11)
            val originals = payload.listFiles()!!.associate { it.name to it.readBytesDigest() }
            val metadata = TorrentBuilder().flags(TorrentBuilder.V1_ONLY).path(payload).pieceSize(1 shl 20)
                .generate().entry().bencode()
            engine.start()
            val hash = (engine.addStoppedChecked(metadata, root) as LocalAddResult.AddedStopped).status.infoHash
            assertTrue(engine.beginStoppedVerification(hash))
            val deadline = System.nanoTime() + 120_000_000_000L
            var review: LocalZipTransferExtraction.Review? = null
            while (System.nanoTime() < deadline) {
                val state = engine.status(hash)
                if (state?.stopped == true && !state.stopsAfterCheck && state.state != LocalTransferState.CHECKING &&
                    state.progressPpm == 1_000_000) {
                    review = LocalZipTransferExtraction.review(engine, hash)?.takeIf { r -> r.zips.all { LocalZipTransferExtraction.complete(it) } }
                    if (review != null) break
                }
                Thread.sleep(200)
            }
            val reviewed = requireNotNull(review) { "No stopped native readback of the ZIP transfer" }
            assertTrue("Archive fixture checkpoint", engine.saveResumeDataFor(hash))
            org.junit.Assert.assertNotNull("Archive fixture stopped layout", engine.readStoppedFilePriorities(hash))
            assertEquals(setOf("Zip release/Big.zip", "Zip release/Bad.zip", "Zip release/Evil.zip", "Zip release/Pack.zip",
                "Zip release/Auto.zip"),
                reviewed.zips.map { it.path }.toSet())
            val port: LocalDetailsPort = EngineLocalDetailsPort(engine)
            fun zip(name: String) = reviewed.zips.single { it.path.endsWith("/$name") }
            assertTrue(port.inspectZip(context, reviewed, zip("Bad.zip")) { true } is LocalZipTransferExtraction.Inspection.Refused)
            assertTrue(port.inspectZip(context, reviewed, zip("Evil.zip")) { true } is LocalZipTransferExtraction.Inspection.Refused)
            assertTrue(port.inspectZip(context, reviewed, zip("Big.zip")) { false } is LocalZipTransferExtraction.Inspection.Refused)
            val verified = port.inspectZip(context, reviewed, zip("Big.zip")) { true } as LocalZipTransferExtraction.Inspection.Verified
            assertEquals(listOf("Season/Big Show.mkv", "Notes, v1.txt", "tool.exe"), verified.members.map { it.path })
            assertEquals(digests, verified.members.map { it.sha256 })
            assertEquals(listOf(true, true, false), verified.members.map { it.supported })
            assertEquals("Notes_ v1.txt", verified.members[1].requestedName)
            val chosen = verified.members.filter { it.supported }.map { it.path }.toSet()
            assertTrue(port.saveZipMembers(context, reviewed, verified, setOf("tool.exe")) { true } is LocalZipTransferExtraction.Outcome.Refused)
            assertEquals(LocalZipTransferExtraction.Outcome.Saved(2, 0, 0, 2), port.saveZipMembers(context, reviewed, verified, chosen) { true })
            for (member in verified.members.take(2)) {
                val key = LocalZipTransferExtraction.operationId(context, reviewed, verified, member)
                assertEquals(OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED,
                    OwnedMediaStorePublicationJournal.assess(context, key).verdict)
                val uri = android.net.Uri.parse(requireNotNull(OwnedMediaStorePublicationJournal.readEvidence(context, key)?.rowUri))
                published += uri
                val readback = MessageDigest.getInstance("SHA-256")
                var length = 0L
                requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                    val buffer = ByteArray(1 shl 20)
                    while (true) { val n = input.read(buffer); if (n < 0) break; readback.update(buffer, 0, n); length += n }
                }
                assertEquals(member.size, length)
                assertEquals(member.sha256, readback.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
            }
            assertEquals(LocalZipTransferExtraction.Outcome.Saved(0, 2, 0, 2), port.saveZipMembers(context, reviewed, verified, chosen) { true })
            payload.listFiles()!!.forEach { assertEquals(originals.getValue(it.name), it.readBytesDigest()) }
            // Automatic extraction saves only top-level supported files under their exact names, once.
            // Before cleanup: deleting a neighbour can leave a shared boundary piece unverifiable.
            val after = requireNotNull(LocalZipTransferExtraction.review(engine, hash))
            val autoZip = after.zips.single { it.path.endsWith("/Auto.zip") }
            assertEquals(LocalZipTransferExtraction.Outcome.Saved(1, 0, 0, 1),
                LocalZipTransferExtraction.extractAutomatically(context, engine, after, autoZip) { true })
            val auto = port.inspectZip(context, after, autoZip) { true } as LocalZipTransferExtraction.Inspection.Verified
            val autoKey = LocalZipTransferExtraction.operationId(context, after, auto, auto.members.first())
            published += android.net.Uri.parse(requireNotNull(OwnedMediaStorePublicationJournal.readEvidence(context, autoKey)?.rowUri))
            assertEquals(OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED, OwnedMediaStorePublicationJournal.assess(context, autoKey).verdict)
            auto.members.drop(1).forEach { member ->
                assertFalse(java.nio.file.Files.exists(OwnedMediaStorePublicationJournal.journalRoot(context)
                    .resolve(LocalZipTransferExtraction.operationId(context, after, auto, member) + ".log")))
            }
            assertEquals(LocalZipTransferExtraction.Outcome.Saved(0, 1, 0, 1),
                LocalZipTransferExtraction.extractAutomatically(context, engine, after, autoZip) { true })
            // An unsupported member keeps the whole ZIP from cleanup; a fully saved ZIP becomes eligible.
            assertTrue(port.checkZipCleanup(context, reviewed, zip("Big.zip")) { false } is LocalArchiveSourceCleanup.Check.NotEligible)
            assertTrue(port.checkZipCleanup(context, reviewed, zip("Pack.zip")) { false } is LocalArchiveSourceCleanup.Check.NotEligible)
            val packed = port.inspectZip(context, reviewed, zip("Pack.zip")) { true } as LocalZipTransferExtraction.Inspection.Verified
            assertEquals(packDigests, packed.members.map { it.sha256 })
            assertEquals(LocalZipTransferExtraction.Outcome.Saved(2, 0, 0, 2, wholeArchive = true),
                port.saveZipMembers(context, reviewed, packed, packed.members.map { it.path }.toSet()) { true })
            packed.members.forEach { member ->
                val key = LocalZipTransferExtraction.operationId(context, reviewed, packed, member)
                published += android.net.Uri.parse(requireNotNull(OwnedMediaStorePublicationJournal.readEvidence(context, key)?.rowUri))
            }
            val eligible = port.checkZipCleanup(context, reviewed, zip("Pack.zip")) { false } as LocalArchiveSourceCleanup.Check.Eligible
            assertEquals("2 extracted files", eligible.outputName)
            assertEquals(3_000_001L + 40_003L, eligible.outputBytes)
            assertEquals(pack.length(), eligible.bytes)
            val removed = port.removeArchiveVolumes(context, eligible) { false } as LocalArchiveSourceCleanup.Removal.Removed
            assertEquals(1, removed.files)
            assertFalse(pack.exists())
            assertEquals(0, engine.readFilePriorities(hash, 16)!!.single { it.path.endsWith("/Pack.zip") }.priority)
            payload.listFiles()!!.forEach { assertEquals(originals.getValue(it.name), it.readBytesDigest()) }
            Log.i("ChunksArchiveStages", "zip_automatic exact_top_level=1 nested_and_renamed_skipped=2 deduplicated=true")
            Log.i("ChunksArchiveStages", "zip_cleanup unsupported_member_ineligible=true extract_all_eligible=true removed=1 others_intact=true")
            Log.i("ChunksArchiveStages", "local_zip pinned=true bytes=${big.length()} saved_verified=2 deduplicated=true " +
                "crc_refused=true unsafe_refused=true originals_intact=true")
        } finally {
            try {
                // Never mask the original failure; remove only this case's own rows.
                published.forEach { runCatching { context.contentResolver.delete(it, null, null) } }
            } finally {
                try { engine.close() } finally { root.deleteRecursively() }
            }
        }
    }

    /** One 7z in [parts] volumes of [partBytes]: a stored member and an LZMA2 member, built on device. */
    private fun writeSevenZip(dir: File, stem: String, members: List<Triple<String, Long, Boolean>>, partBytes: Long,
                              seed: Long): Pair<List<File>, List<String>> {
        // 7-Zip's own layout: one stored folder per file and per-file CRCs in SubStreamsInfo (the
        // Commons writer keeps CRCs at folder level only, which the worker's member policy refuses).
        val whole = File(dir, "$stem.whole")
        val digests = mutableListOf<String>()
        val crcs = mutableListOf<Long>()
        java.io.RandomAccessFile(whole, "rw").use { out ->
            out.setLength(0)
            out.write(ByteArray(32))
            for ((index, member) in members.withIndex()) {
                val (_, size, random) = member
                val sha = MessageDigest.getInstance("SHA-256")
                val crc = java.util.zip.CRC32()
                val source = java.util.Random(seed + index)
                val buffer = ByteArray(1 shl 20)
                var left = size
                while (left > 0) {
                    val n = minOf(left, buffer.size.toLong()).toInt()
                    if (random) source.nextBytes(buffer) else for (i in 0 until n) buffer[i] = ('a' + source.nextInt(6)).code.toByte()
                    out.write(buffer, 0, n)
                    sha.update(buffer, 0, n)
                    crc.update(buffer, 0, n)
                    left -= n
                }
                digests += sha.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                crcs += crc.value
            }
            fun java.io.ByteArrayOutputStream.number(value: Long) {
                var first = 0
                var mask = 0x80
                var i = 0
                while (i < 8) {
                    if (value < (1L shl (7 * (i + 1)))) { first = first or (value ushr (8 * i)).toInt(); break }
                    first = first or mask
                    mask = mask ushr 1
                    i++
                }
                write(first)
                var rest = value
                repeat(i) { write((rest and 0xff).toInt()); rest = rest ushr 8 }
            }
            fun java.io.ByteArrayOutputStream.little(value: Long, bytes: Int) {
                var rest = value
                repeat(bytes) { write((rest and 0xff).toInt()); rest = rest ushr 8 }
            }
            val header = java.io.ByteArrayOutputStream()
            with(header) {
                write(0x01); write(0x04)
                write(0x06); number(0); number(members.size.toLong()); write(0x09)
                members.forEach { number(it.second) }; write(0x00)
                write(0x07); write(0x0B); number(members.size.toLong()); write(0)
                repeat(members.size) { number(1); write(0x01); write(0x00) }
                write(0x0C); members.forEach { number(it.second) }; write(0x00)
                write(0x08); write(0x0A); write(1); crcs.forEach { little(it, 4) }; write(0x00)
                write(0x00)
                val names = java.io.ByteArrayOutputStream().apply {
                    write(0)
                    members.forEach { m -> m.first.forEach { c -> write(c.code and 0xff); write(c.code ushr 8) }; write(0); write(0) }
                }
                write(0x05); number(members.size.toLong())
                write(0x11); number(names.size().toLong()); write(names.toByteArray()); write(0x00)
                write(0x00)
            }
            val headerBytes = header.toByteArray()
            val offset = out.filePointer - 32
            out.write(headerBytes)
            val start = java.io.ByteArrayOutputStream().apply {
                little(offset, 8); little(headerBytes.size.toLong(), 8)
                little(java.util.zip.CRC32().apply { update(headerBytes) }.value, 4)
            }.toByteArray()
            val signature = java.io.ByteArrayOutputStream().apply {
                write(byteArrayOf('7'.code.toByte(), 'z'.code.toByte(), 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C, 0, 4))
                little(java.util.zip.CRC32().apply { update(start) }.value, 4)
                write(start)
            }.toByteArray()
            out.seek(0)
            out.write(signature)
        }
        val parts = mutableListOf<File>()
        whole.inputStream().buffered(1 shl 20).use { input ->
            val buffer = ByteArray(1 shl 20)
            var number = 1
            while (true) {
                val part = File(dir, "$stem.7z.%03d".format(number))
                var written = 0L
                part.outputStream().use { output ->
                    while (written < partBytes) {
                        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), partBytes - written).toInt())
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        written += n
                    }
                }
                if (written == 0L) { assertTrue(part.delete()); break }
                parts += part
                number++
                if (written < partBytes) break
            }
        }
        assertTrue(whole.delete())
        return parts to digests
    }

    /** A split 7z over the private-copy budget: verified in place, decoded by the isolated worker, saved. */
    private fun verifyLargeSevenZip() {
        val root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "archive-7z").toFile()
        val stateDir = File(root, "engine-state").apply { assertTrue(mkdir()) }
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = stateDir))
        val published = mutableListOf<android.net.Uri>()
        try {
            val payload = File(root, "Seven release").apply { assertTrue(mkdir()) }
            val video = 132L * 1024 * 1024 + 3
            val (parts, digests) = writeSevenZip(payload, "Show", listOf(Triple("Show/Episode 1.mkv", video, true),
                Triple("Show/Subs/Episode 1, en.srt", 90_001L, false)), 5L * 1024 * 1024, 4242)
            assertTrue(parts.size > SevenZipVolumeReview.MAX_VOLUMES)
            val (broken, _) = writeSevenZip(payload, "Broken", listOf(Triple("Broken.mkv", 300_000L, true)), 1L shl 30, 7)
            val brokenFile = File(payload, "Broken.7z").also { assertTrue(broken.single().renameTo(it)) }
            val (autoParts, autoDigests) = writeSevenZip(payload, "Auto", listOf(Triple("Clip.mkv", 1_000_000L, true),
                Triple("Notes/Clip.srt", 5_000L, false), Triple("Read, me.txt", 4_000L, false)), 600_000L, 99)
            assertEquals(2, autoParts.size)
            java.io.RandomAccessFile(brokenFile, "rw").use { file -> file.seek(5_000); val b = file.read(); file.seek(5_000); file.write(b xor 1) }
            val originals = payload.listFiles()!!.associate { it.name to it.readBytesDigest() }
            val metadata = TorrentBuilder().flags(TorrentBuilder.V1_ONLY).path(payload).pieceSize(1 shl 20)
                .generate().entry().bencode()
            engine.start()
            val hash = (engine.addStoppedChecked(metadata, root) as LocalAddResult.AddedStopped).status.infoHash
            assertTrue(engine.beginStoppedVerification(hash))
            val deadline = System.nanoTime() + 120_000_000_000L
            var review: LocalSevenZipInventory.Review? = null
            while (System.nanoTime() < deadline) {
                val state = engine.status(hash)
                if (state?.stopped == true && !state.stopsAfterCheck && state.state != LocalTransferState.CHECKING &&
                    state.progressPpm == 1_000_000) {
                    review = LocalSevenZipInventory.review(engine, hash)?.takeIf { r -> r.groups.all { it.canExtract } }
                    if (review != null) break
                }
                Thread.sleep(200)
            }
            val reviewed = requireNotNull(review) { "No stopped native readback of the 7z transfer" }
            Log.i("ChunksArchiveStages", "sevenzip_progress reviewed")
            assertTrue("Archive fixture checkpoint", engine.saveResumeDataFor(hash))
            val group = reviewed.groups.single { it.files.size == parts.size }
            assertTrue(group.canExtract && !group.canInspect)
            val port: LocalDetailsPort = EngineLocalDetailsPort(engine)
            val corrupt = reviewed.groups.single { it.files.size == 1 }
            assertEquals(null, port.verifySevenZipContents(context, reviewed, corrupt, CharArray(0)) { true })
            Log.i("ChunksArchiveStages", "sevenzip_progress corrupt_refused")
            val members = requireNotNull(port.verifySevenZipContents(context, reviewed, group, CharArray(0)) { true })
            assertEquals(listOf("Show/Episode 1.mkv", "Show/Subs/Episode 1, en.srt"), members.map { it.path })
            assertEquals(digests, members.map { it.sha256 })
            Log.i("ChunksArchiveStages", "sevenzip_progress verified")
            fun cleanup() = port.checkSevenZipCleanup(context, reviewed, group) { false }
            assertTrue(cleanup() is LocalArchiveSourceCleanup.Check.NotEligible)
            for (member in members.take(1)) {
                // Not eligible until every file of the archive is saved and verified.
                assertTrue(cleanup() is LocalArchiveSourceCleanup.Check.NotEligible)
                val saved = port.publishSevenZipMember(context, reviewed, group, member, CharArray(0)) { true }
                    .let { it as? LocalSevenZipDownloadsPublication.Outcome.Published ?: throw AssertionError("$it") }
                published += saved.receipt.uri
                val stem = LocalSevenZipDownloadsPublication.requestedName(member.path).substringBeforeLast('.')
                assertTrue(saved.receipt.publishedName, saved.receipt.publishedName.startsWith(stem))
                val readback = MessageDigest.getInstance("SHA-256")
                var length = 0L
                requireNotNull(context.contentResolver.openInputStream(saved.receipt.uri)).use { input ->
                    val buffer = ByteArray(1 shl 20)
                    while (true) { val n = input.read(buffer); if (n < 0) break; readback.update(buffer, 0, n); length += n }
                }
                assertEquals(member.size, length)
                assertEquals(member.sha256, readback.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
            }
            assertTrue(cleanup() is LocalArchiveSourceCleanup.Check.NotEligible)
            // Save all: one decode saves the rest, reuses the first receipt and records the whole set.
            assertEquals(LocalSevenZipDownloadsPublication.AllOutcome(members.size - 1, 1),
                port.publishSevenZipAll(context, reviewed, group, members, CharArray(0)) { true })
            for (member in members.drop(1)) {
                val receipt = port.publishSevenZipMember(context, reviewed, group, member, CharArray(0)) { true }
                    .let { it as? LocalSevenZipDownloadsPublication.Outcome.PreviouslyPublished ?: throw AssertionError("$it") }
                val uri = android.net.Uri.parse(requireNotNull(OwnedMediaStorePublicationJournal
                    .readEvidence(context, receipt.operationId)?.rowUri)).also { published += it }
                assertEquals(member.sha256, requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                    val sha = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(1 shl 20)
                    while (true) { val n = input.read(buffer); if (n < 0) break; sha.update(buffer, 0, n) }
                    sha.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                })
            }
            assertEquals(LocalSevenZipDownloadsPublication.AllOutcome(0, members.size),
                port.publishSevenZipAll(context, reviewed, group, members, CharArray(0)) { true })
            assertTrue(port.publishSevenZipMember(context, reviewed, group, members.first(), CharArray(0)) { true }
                is LocalSevenZipDownloadsPublication.Outcome.PreviouslyPublished)
            payload.listFiles()!!.forEach { assertEquals(originals.getValue(it.name), it.readBytesDigest()) }
            // Approved automatic extraction saves only the top-level file that keeps its exact name, once.
            val autoGroup = reviewed.groups.single { it.files.first().path.endsWith("/Auto.7z.001") }
            assertEquals(LocalSevenZipDownloadsPublication.AllOutcome(1, 0),
                LocalSevenZipDownloadsPublication.extractAutomatically(context, engine, reviewed, autoGroup) { true })
            val autoMember = requireNotNull(port.verifySevenZipContents(context, reviewed, autoGroup, CharArray(0)) { true })
                .single { it.path == "Clip.mkv" }
            val autoReceipt = port.publishSevenZipMember(context, reviewed, autoGroup, autoMember, CharArray(0)) { true }
                .let { it as? LocalSevenZipDownloadsPublication.Outcome.PreviouslyPublished ?: throw AssertionError("$it") }
            val automaticUri = android.net.Uri.parse(requireNotNull(OwnedMediaStorePublicationJournal
                .readEvidence(context, autoReceipt.operationId)?.rowUri)).also { published += it }
            assertEquals(autoDigests.first(), requireNotNull(context.contentResolver.openInputStream(automaticUri)).use { input ->
                val sha = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(1 shl 16)
                while (true) { val n = input.read(buffer); if (n < 0) break; sha.update(buffer, 0, n) }
                sha.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            })
            assertEquals(LocalSevenZipDownloadsPublication.AllOutcome(0, 1),
                LocalSevenZipDownloadsPublication.extractAutomatically(context, engine, reviewed, autoGroup) { true })
            Log.i("ChunksArchiveStages", "sevenzip_progress saved")
            val partBytes = parts.sumOf { it.length() }
            val eligible = cleanup().let { it as? LocalArchiveSourceCleanup.Check.Eligible ?: throw AssertionError("$it") }
            assertEquals("2 extracted files", eligible.outputName)
            assertEquals(members.sumOf { it.size }, eligible.outputBytes)
            assertEquals(partBytes, eligible.bytes)
            assertTrue(port.checkSevenZipCleanup(context, reviewed, corrupt) { false } is LocalArchiveSourceCleanup.Check.NotEligible)
            val removed = port.removeArchiveVolumes(context, eligible) { false }.let {
                it as? LocalArchiveSourceCleanup.Removal.Removed ?: throw AssertionError("$it")
            }
            assertEquals(parts.size, removed.files)
            assertTrue(parts.none { it.exists() })
            assertTrue(engine.readFilePriorities(hash, 64)!!.filter { it.path.contains("/Show.7z.") }.all { it.priority == 0 })
            assertEquals(originals.getValue("Broken.7z"), brokenFile.readBytesDigest())
            published.forEach { uri ->
                requireNotNull(context.contentResolver.openInputStream(uri)).use { it.read() }
            }
            Log.i("ChunksArchiveStages", "large_7z volumes=${parts.size} bytes=$partBytes " +
                "members=2 saved_verified=2 deduplicated=true corrupt_refused=true originals_intact=true")
            Log.i("ChunksArchiveStages", "sevenzip_automatic exact_top_level=1 nested_and_renamed_skipped=2 deduplicated=true")
            Log.i("ChunksArchiveStages", "sevenzip_save_all one_decode=true reused_receipt=1 no_decode_when_saved=true")
            Log.i("ChunksArchiveStages", "sevenzip_cleanup partial_ineligible=true removed=${removed.files} others_intact=true")
        } finally {
            try {
                published.forEach { runCatching { context.contentResolver.delete(it, null, null) } }
            } finally {
                try { engine.close() } finally { root.deleteRecursively() }
            }
        }
    }

    private fun File.readBytesDigest(): String = MessageDigest.getInstance("SHA-256").let { sha ->
        inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) { val n = input.read(buffer); if (n < 0) break; sha.update(buffer, 0, n) }
        }
        sha.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun verifyWholeTorrentAutomaticExtraction(torrent: ByteArray, completeRoot: File, stage: File) {
        val complete = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        try {
            complete.start()
            val hash = (complete.addStoppedChecked(torrent, completeRoot) as LocalAddResult.AddedStopped).status.infoHash
            assertTrue(complete.beginStoppedVerification(hash))
            val deadline = System.nanoTime() + 30_000_000_000L
            while (System.nanoTime() < deadline) {
                val status = complete.status(hash)
                if (status?.stopped == true && !status.stopsAfterCheck &&
                    status.state != LocalTransferState.CHECKING && status.progressPpm == 1_000_000) {
                    val review = LocalArchiveInventory.review(complete, hash)
                    if (review?.allFilesVerified == true && review.torrentProgressPpm == 1_000_000) {
                        verifyOwnedArchivePublication(context, stage, complete, review, review.candidates.single(),
                            automatic = true, wholeTorrent = true)
                        return
                    }
                }
                Thread.sleep(100)
            }
            error("Whole-torrent verification did not complete")
        } finally {
            complete.close()
        }
    }

    private fun verifyIsolatedRoster(volumes: List<LocalArchiveDiskStage.ReadOnlyVolume>, expected: List<ByteArray>) {
        val instruments = InstrumentationRegistry.getInstrumentation().context
        val ready = ArrayBlockingQueue<IBinder>(1)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) { ready.offer(service) }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        val request = Intent().setClassName(instruments.packageName, IsolatedArchiveRosterTestService::class.java.name)
        assertTrue(context.bindService(request, connection, Context.BIND_AUTO_CREATE))
        try {
            val worker = requireNotNull(ready.poll(12, TimeUnit.SECONDS)) { "Isolated roster service did not bind" }
            val input = Parcel.obtain()
            val output = Parcel.obtain()
            try {
                input.writeInterfaceToken(IsolatedArchiveRosterTestService.INTERFACE)
                volumes.forEach { it.descriptor.writeToParcel(input, 0) }
                assertTrue(worker.transact(IsolatedArchiveRosterTestService.CHECK, input, output, 0))
                output.readException()
                val workerUid = output.readInt()
                val workerPid = output.readInt()
                assertTrue(workerUid > 0 && workerUid != Process.myUid())
                assertTrue(workerPid > 0 && workerPid != Process.myPid())
                for (bytes in expected)
                    assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(bytes), output.createByteArray())
                assertEquals(0, output.dataAvail())
            } finally {
                input.recycle()
                output.recycle()
            }
        } finally {
            context.unbindService(connection)
        }
    }

    /** Its own instrument call and deadline in the app stages: a 27-volume set through the isolated worker. */
    @Test fun largeSplitSevenZipIsSavedAutomatedAndCleanedUpExactly() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("chunksArchiveSevenZip") == "true")
        verifyLargeSevenZip()
    }

    @Test fun canonicalDetailsInspectsNativeVerifiedVolumeHeadersAndKeepsFilenameGaps() {
        val root = File(context.cacheDir, "rar-inventory-" + System.nanoTime()).apply { assertTrue(mkdir()) }
        val folder = File(root, "Source").apply { assertTrue(mkdir()) }
        // These name-only byte fixtures are independently verified by libtorrent.
        // Keep them alongside a real compressed set to distinguish the observations.
        val contents = listOf("Extra.rar", "Extra.r00", "Film.part01.rar", "Film.part03.rar", "Unrelated.bin")
            .mapIndexed { index, name ->
                val size = if (name == "Extra.rar") 8 * 1024 * 1024 + 1 else 32_768
                File(folder, name) to ByteArray(size).also { Random(100L + index).nextBytes(it) }
            }.toMap() + listOf("Verified.part1.rar", "Verified.part2.rar").associate { name ->
                File(folder, name) to InstrumentationRegistry.getInstrumentation().context.assets
                    .open("rar-volume-review/$name").use { it.readBytes() }
            }
        contents.forEach { (file, bytes) -> file.writeBytes(bytes) }
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        try {
            engine.start()
            val torrent = TorrentBuilder().flags(TorrentBuilder.V1_ONLY).path(folder).pieceSize(16 * 1024).generate().entry().bencode()
            io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(torrent)
            val hash = (engine.addStopped(torrent, root) as LocalAddResult.AddedStopped).status.infoHash
            engine.resume(hash)
            val deadline = System.nanoTime() + 30_000_000_000L
            while (engine.status(hash)?.state != LocalTransferState.SEEDING) {
                if (System.nanoTime() >= deadline) fail("Native RAR inventory fixture did not seed")
                Thread.sleep(100)
            }
            val review = requireNotNull(LocalArchiveInventory.review(engine, hash))
            assertEquals(3, review.candidates.size)
            assertEquals(1_000_000, review.torrentProgressPpm)
            assertTrue(review.allFilesVerified)
            assertEquals(2, review.candidates.first().listedCompleteCount)
            assertEquals(1, review.candidates[1].missingCount)
            assertEquals(2, review.candidates[1].firstMissing)
            assertNull(LocalArchiveInventory.review(engine, "0".repeat(40)))

            val fence = LocalMutationFence.revision
            compose.waitUntil(5_000) {
                LocalDetailsRuns.running.isEmpty() &&
                    fence.acceptObservation(fence.snapshot(), emptyList<Any>())
            }
            val port: LocalDetailsPort = EngineLocalDetailsPort(engine)
            compose.setContent {
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        LocalDetailsOperations(hash, current = true, stale = false,
                            copyOwner = DetailCopyOwner(review.nativeToken) {
                                engine.status(hash)?.nativeReviewToken == review.nativeToken
                            }, engine = { port })
                    }
                }
            }
            compose.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_FILES).performScrollTo().performClick()
            compose.onNodeWithText("Review RAR archive volumes…").performScrollTo().performClick()
            val namesOnly = "All listed volumes report verified pieces; durable disk bytes, the final volume and archive integrity are unknown."
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasText(namesOnly)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(namesOnly).assertExists()
            compose.onNodeWithText("Filename candidates and native hash-verified piece counts.", substring = true).assertExists()
            compose.onNodeWithText("Recheck exact archive source bytes").performScrollTo().performClick()
            val large = review.candidates.first()
            assertFalse(LocalArchiveInventory.canReviewExactBytes(large))
            val largeTotal = large.volumes.sumOf { it.file.sizeBytes }
            val largeChecked = "At last review: $largeTotal archive bytes matched torrent piece hashes. Decoded integrity is unknown."
            compose.waitUntil(30_000) {
                compose.onAllNodes(hasText(largeChecked)).fetchSemanticsNodes().isNotEmpty()
            }
            val inspect = "Inspect this group’s volume headers"
            compose.onNodeWithText(inspect).performScrollTo().performClick()
            compose.waitUntil(30_000) {
                compose.onAllNodes(hasText("Volume headers could not be confirmed from the verified files."))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Next group").performScrollTo().performClick()
            compose.onNodeWithText("Missing volume number 2 (1 gap in listed numbering).").assertExists()
            compose.onNodeWithText(namesOnly).assertDoesNotExist()
            compose.onNodeWithText(inspect).assertDoesNotExist()
            compose.onNodeWithText("Next group").performScrollTo().performClick()
            compose.onNodeWithText(inspect).performScrollTo().performClick()
            compose.waitUntil(30_000) {
                compose.onAllNodes(hasText("Volume headers agree on order and a final volume. Archive identity and integrity are unknown."))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            try {
                compose.waitUntil(15_000) { compose.activity.hasWindowFocus() }
            } catch (timeout: ComposeTimeoutException) {
                runCatching {
                    val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
                    compose.recordClipboardCheckpoint(compose.activity, device, "archive", "before-copy")
                }
                throw timeout
            }
            compose.onNodeWithText("Copy displayed RAR volume names").performScrollTo().performClick()
            compose.waitUntil(10_000) {
                clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "Verified.part1.rar\nVerified.part2.rar"
            }
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            assertEquals(listOf(hash), engine.completeIdentityInventory())
            compose.onNodeWithText("Recheck exact archive source bytes").performScrollTo().performClick()
            val total = review.candidates.last().volumes.sumOf { it.file.sizeBytes }
            val checked = "At last review: $total archive bytes matched torrent piece hashes. Decoded integrity is unknown."
            compose.waitUntil(30_000) {
                compose.onAllNodes(hasText(checked)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(checked).assertExists()
            compose.onNodeWithText("Review verified piece map…").performScrollTo().performClick()
            val mapStatus = "At last review: "
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasText(mapStatus, substring = true)).fetchSemanticsNodes()
                    .any { node -> node.config.toString().contains("pieces verified.") }
            }
            val map = requireNotNull(engine.readVerifiedPieceMap(hash, review.nativeToken, review.savePath))
            compose.onNodeWithText("At last review: " + map.totalPieces + " of " +
                map.totalPieces + " pieces verified.").assertExists()
            assertEquals(LocalTransferState.SEEDING, engine.status(hash)?.state)
            contents.forEach { (file, bytes) -> assertArrayEquals(bytes, file.readBytes()) }
        } finally {
            engine.close()
            root.deleteRecursively()
        }
    }
}
