package io.github.gamesbyian.chunks

import android.content.ContentValues
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.Random
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

/** Real in-process native completed torrent -> Compose -> new owned Downloads file. */
@RunWith(AndroidJUnit4::class)
class LocalSingleLibraryMediaStoreCopyInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver get() = context.contentResolver


    @Test fun pinnedLibraryReadRefusesSwappedFifoPromptlyAndLeavesForeignBytesUntouched() {
        val root = File(context.cacheDir, "library-fifo-${System.nanoTime()}").apply {
            assertTrue("Disposable FIFO fixture must be private", mkdir())
        }
        try {
            // Model the actual race: the first pathname survey sees a
            // regular file, then another actor renames it and plants a FIFO
            // at the same leaf BEFORE the descriptor open.
            val source = File(root, "source.bin").apply { writeBytes("source".toByteArray()) }
            assertTrue(source.isFile)
            val retired = File(root, "retired-source.bin")
            assertTrue("Original regular bytes must be kept", source.renameTo(retired))
            android.system.Os.mkfifo(source.absolutePath, 0x180) // 0600
            val completion = java.util.concurrent.CountDownLatch(1)
            val outcome = AtomicReference<Throwable?>()
            // This must fail on Android itself in a bounded deadline. An
            // O_RDONLY FIFO open without O_NONBLOCK would hang waiting for a
            // writer forever. Keep any accidentally hung regression thread a
            // daemon so the assertion can fail instead of blocking CI cleanup.
            Thread {
                try {
                    val fd = LocalSingleLibraryMediaStoreCopy.openPinnedRegularSource(source)
                    android.system.Os.close(fd)
                    outcome.set(AssertionError("A FIFO must never become a library copy source"))
                } catch (failure: Throwable) {
                    outcome.set(failure)
                } finally {
                    completion.countDown()
                }
            }.apply { isDaemon = true; start() }
            assertTrue("Library copy blocked on an attacker-substituted FIFO",
                completion.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("Non-regular library source must refuse before reading",
                outcome.get() is java.io.IOException)
            assertArrayEquals("Original source bytes stay intact after FIFO swap",
                "source".toByteArray(), retired.readBytes())

            val foreign = File(root, "foreign.bin").apply {
                writeBytes("other user's unchanged file".toByteArray())
            }
            val original = foreign.readBytes()
            val link = File(root, "source-link.bin")
            android.system.Os.symlink(foreign.absolutePath, link.absolutePath)
            assertNotNull("O_NOFOLLOW must also refuse symlinked sources",
                runCatching {
                    val descriptor = LocalSingleLibraryMediaStoreCopy.openPinnedRegularSource(link)
                    android.system.Os.close(descriptor)
                }.exceptionOrNull())
            assertArrayEquals("Read-only refusal must not change the foreign canary",
                original, foreign.readBytes())
        } finally {
            // Never delete other directories or public Downloads objects.
            root.deleteRecursively()
        }
    }

    @Test fun seedingSingleFileCopiesThroughUiWhileOriginalAndExistingCanaryStayUntouched() {
        val root = File(context.filesDir, "single-library-export-test")
        assertTrue("Disposable fixture root must be fresh", root.mkdir())
        var engine: LocalTorrentEngine? = null
        var canary: android.net.Uri? = null
        var copyUri: android.net.Uri? = null
        try {
            val source = File(root, "Source").apply { assertTrue(mkdir()) }
            val original = MediaStoreFixturePayload(9 * 1024 * 1024 + 123, 7471)
            val file = File(source, "notes.bin").also(original::writeTo)
            val torrent = TorrentBuilder().path(source).pieceSize(16 * 1024)
                .generate().entry().bencode()
            val local = LocalTorrentEngine(
                LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).also {
                    it.start(); engine = it
                }
            val added = (local.addStopped(torrent, root) as LocalAddResult.AddedStopped).status
            local.resume(added.infoHash)
            val deadline = System.nanoTime() + 30_000_000_000L
            while (local.status(added.infoHash)?.state != LocalTransferState.SEEDING) {
                if (System.nanoTime() > deadline) fail("Native fixture never entered verified seeding")
                Thread.sleep(100)
            }
            val status = requireNotNull(local.status(added.infoHash))
            val sourceSelection = requireNotNull(LocalLibraryCopySource.of(local, status))
            assertEquals(1, sourceSelection.files.size)
            assertEquals("notes.bin", sourceSelection.files.single().outputPath)

            val downloads = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            canary = requireNotNull(resolver.insert(downloads, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "notes.bin")
                put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/Chunks Exports/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }))
            val foreign = "unrelated existing library bytes".toByteArray()
            requireNotNull(resolver.openOutputStream(canary, "w")).use { it.write(foreign) }
            assertEquals(1, resolver.update(canary, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null))

            assertTrue(status.nativeReviewToken.isNotBlank())
            val stale = LocalSingleLibraryMediaStoreCopy.copyNew(context, local, added.infoHash,
                expectedNativeReviewToken = status.nativeReviewToken + "-stale")
            assertEquals(LocalSingleLibraryMediaStoreCopy.State.BLOCKED, stale.state)
            assertNull(stale.publishedUri)
            val result = AtomicReference<LocalSingleLibraryMediaStoreCopy.Result?>()
            compose.setContent {
                MaterialTheme {
                    LocalLibraryCopyPanel(status, engineProvider = { local }, onResult = { result.set(it) })
                }
            }
            compose.onNodeWithText("Copy single file to Downloads").performClick()
            compose.waitUntil(90_000) { result.get() != null }
            val response = requireNotNull(result.get())
            assertEquals(response.message, LocalSingleLibraryMediaStoreCopy.State.COPIED, response.state)
            copyUri = requireNotNull(response.publishedUri)
            compose.onNodeWithText("A distinct verified Downloads copy was created", substring = true).assertExists()
            assertNotEquals(canary, copyUri)
            original.assertMatches(requireNotNull(resolver.openInputStream(copyUri)))
            assertArrayEquals(foreign, requireNotNull(resolver.openInputStream(canary)).use { it.readBytes() })
            original.assertMatches(file.inputStream())
            assertEquals(LocalTransferState.SEEDING, local.status(added.infoHash)?.state)
        } finally {
            // Test-owned, exact returned MediaStore IDs only.
            copyUri?.let { assertEquals(1, resolver.delete(it, null, null)) }
            canary?.let { assertEquals(1, resolver.delete(it, null, null)) }
            engine?.close()
            root.deleteRecursively()
        }
    }

    /**
     * The native transfer remains complete, but an external actor replaces
     * its source filename AFTER Chunks pins an original FD. A second path
     * open would observe the replacement. The production adapter must refuse
     * before any new MediaStore insert, without deleting either source file.
     */
    @Test fun pathnameSwapDuringPinnedLibraryReadRefusesBeforeDestinationCreation() {
        val root = File(context.filesDir, "single-library-swap-test")
        assertTrue("Disposable source-swap fixture must be fresh", root.mkdir())
        var engine: LocalTorrentEngine? = null
        try {
            val sourceDir = File(root, "Source").apply { assertTrue(mkdir()) }
            val original = ByteArray(221_000).also { Random(9101).nextBytes(it) }
            val replacement = ByteArray(221_000).also { Random(9102).nextBytes(it) }
            val sourceFile = File(sourceDir, "replace-race.bin").apply { writeBytes(original) }
            val retired = File(sourceDir, "retired-original.bin")
            val torrent = TorrentBuilder().path(sourceDir).pieceSize(16 * 1024)
                .generate().entry().bencode()
            val local = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
            engine = local
            local.start()
            val added = (local.addStopped(torrent, root) as LocalAddResult.AddedStopped).status
            local.resume(added.infoHash)
            val deadline = System.nanoTime() + 30_000_000_000L
            while (local.status(added.infoHash)?.state != LocalTransferState.SEEDING) {
                if (System.nanoTime() > deadline) fail("Race fixture never reached verified seeding")
                Thread.sleep(100)
            }
            val wanted = requireNotNull(LocalLibraryCopySource.of(
                local, requireNotNull(local.status(added.infoHash))))
            assertEquals(1, wanted.files.size)
            assertEquals(sourceFile.canonicalPath, wanted.files.single().source.canonicalPath)

            // Include pending rows: a writer that inserted but never published
            // must still be detected, not hidden by MediaStore's ordinary query.
            fun candidateRows(): Int {
                val uri = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val cols = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
                val cursor = if (android.os.Build.VERSION.SDK_INT == 29) {
                    resolver.query(MediaStore.setIncludePending(uri), cols, null, null, null)
                } else {
                    val args = android.os.Bundle().apply {
                        putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                    }
                    resolver.query(uri, cols, args, null)
                }
                return requireNotNull(cursor).use { rows ->
                    var found = 0
                    while (rows.moveToNext()) {
                        if (rows.getString(0)?.startsWith("replace-race") == true &&
                            rows.getString(1)?.trimEnd('/') ==
                                (Environment.DIRECTORY_DOWNLOADS + "/Chunks Exports").trimEnd('/') &&
                            rows.getString(2) == context.packageName) found++
                    }
                    found
                }
            }
            val rowsBefore = candidateRows()

            var callbacks = 0
            val result = LocalSingleLibraryMediaStoreCopy.copyNew(context, local, added.infoHash) {
                callbacks++
                if (callbacks == 3) {
                    // The callback executes inside the FIRST pinned-FD pread
                    // pass, after original fstat/lstat identity checks.
                    assertTrue("Original source rename must be possible",
                        sourceFile.renameTo(retired))
                    sourceFile.writeBytes(replacement)
                }
                false
            }
            assertTrue("The fixture must actually replace the source during a pinned read",
                callbacks >= 3)
            assertEquals("A swapped filename must be refused before an insert",
                LocalSingleLibraryMediaStoreCopy.State.BLOCKED, result.state)
            assertNull("No destination row may be returned for a rejected source",
                result.publishedUri)
            assertEquals("No published OR pending Downloads row may be inserted on source swap",
                rowsBefore, candidateRows())
            assertArrayEquals("Original native seeding bytes must remain untouched",
                original, retired.readBytes())
            assertArrayEquals("The planted replacement must not be cleaned up or overwritten",
                replacement, sourceFile.readBytes())
        } finally {
            engine?.close()
            // Test-private fixture only, never a user's torrent download root.
            root.deleteRecursively()
        }
    }

    private val batchKind = io.github.gamesbyian.chunks.storage.OwnedMediaStoreZipBatchJournal.Kind.LIBRARY
    private fun batchWarnings() =
        io.github.gamesbyian.chunks.storage.OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(context, batchKind)

    private fun ownRows(marker: String, includePending: Boolean): Set<android.net.Uri> {
        val downloads = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val cols = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.OWNER_PACKAGE_NAME, MediaStore.MediaColumns.IS_PENDING)
        val cursor = if (android.os.Build.VERSION.SDK_INT == 29) {
            resolver.query(MediaStore.setIncludePending(downloads), cols, null, null, null)
        } else {
            val args = android.os.Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }
            resolver.query(downloads, cols, args, null)
        }
        return requireNotNull(cursor).use { rows ->
            buildSet {
                while (rows.moveToNext()) {
                    if (rows.getString(1)?.contains(marker) == true &&
                        rows.getString(2) == context.packageName &&
                        (includePending || rows.getInt(3) == 0)) {
                        add(android.content.ContentUris.withAppendedId(downloads, rows.getLong(0)))
                    }
                }
            }
        }
    }

    /** What Android keeps for this fixture's own rows: extension, type, pending state and size. No names. */
    private fun rowStates(marker: String): List<String> = ownRows(marker, includePending = true).map { uri ->
        val columns = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.SIZE)
        requireNotNull(resolver.query(uri, columns, null, null, null)).use { row ->
            if (!row.moveToFirst()) "gone" else row.getString(0).substringAfterLast('.') +
                " type=${row.getString(1)} pending=${row.getInt(2)} size=${row.getLong(3)}"
        }
    }

    private fun withCompletedBatch(
        marker: String,
        paths: List<String>,
        payloadSize: (String) -> Int = { 51_000 + it.length },
        verifiedPureV2: Boolean? = null,
        block: (LocalTorrentEngine, io.github.gamesbyian.chunks.engine.LocalTransferStatus,
            File, Map<String, MediaStoreFixturePayload>) -> Unit
    ) {
        val root = File(context.filesDir, marker).apply { assertTrue(mkdir()) }
        var engine: LocalTorrentEngine? = null
        try {
            val source = File(root, "Source").apply { assertTrue(mkdir()) }
            // Android 10 indexes a video it cannot parse with size 0, which stays an uncertain copy by design.
            val video by lazy { InstrumentationRegistry.getInstrumentation().context.assets.open("tracks.mkv").use { it.readBytes() } }
            val payload = paths.associateWith { name -> MediaStoreFixturePayload(payloadSize(name), name.hashCode().toLong(),
                if (name.endsWith(".mkv")) video else null) }
            payload.forEach { (name, bytes) ->
                val file = File(source, name)
                file.parentFile?.mkdirs()
                bytes.writeTo(file)
            }
            val torrent = TorrentBuilder().path(source).pieceSize(16 * 1024).apply {
                if (verifiedPureV2 == true) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val local = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
                stateDirectory = verifiedPureV2?.let { File(root, "state") }))
            engine = local
            local.start()
            val result = if (verifiedPureV2 == null) local.addStopped(torrent, root) else {
                val identity = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(torrent).identity
                assertEquals(verifiedPureV2, identity.v1 == null)
                local.addStoppedChecked(torrent, root, identity)
            }
            val added = (result as LocalAddResult.AddedStopped).status
            local.resume(added.infoHash)
            val deadline = System.nanoTime() + 30_000_000_000L
            while (local.status(added.infoHash)?.state != LocalTransferState.SEEDING) {
                if (System.nanoTime() > deadline) fail("Native batch fixture did not enter verified seeding")
                Thread.sleep(100)
            }
            val status = requireNotNull(local.status(added.infoHash))
            block(local, status, source, payload)
            payload.forEach { (name, bytes) -> bytes.assertMatches(File(source, name).inputStream()) }
            assertEquals(LocalTransferState.SEEDING, local.status(status.infoHash)?.state)
        } finally {
            engine?.close()
            root.deleteRecursively() // private test fixture only
        }
    }

    @Test fun reviewedPlexBatchPreservesSeedingAndPairsSubtitle() {
        val marker = "plex" + java.lang.Long.toHexString(System.nanoTime())
        val stem = "$marker.Show.1x05.720p.HDTV"
        val names = listOf("$stem.mkv", "$stem.srt", "$stem.eng.forced.srt")
        assertNull(LocalMultiLibraryMediaStoreCopy.plexTargets(marker, names + "$stem.en.extra.srt"))
        val withEnglish = names + "$stem.en.srt"
        assertNull(LocalMultiLibraryMediaStoreCopy.plexTargets(marker, withEnglish, withEnglish + "$stem.en.mkv"))
        assertNull(LocalMultiLibraryMediaStoreCopy.plexTargets(marker, withEnglish, withEnglish + "${stem.uppercase()}.EN.MP4"))
        assertNull(LocalMultiLibraryMediaStoreCopy.plexTargets("Season 02", names))
        // The builder makes a hybrid. Register its full identity as the app does: Plex pairing
        // refuses a roster whose native identity is unresolved.
        withCompletedBatch(marker, names, verifiedPureV2 = false) { engine, status, _, payload ->
            val before = ownRows(marker, includePending = true)
            val review = requireNotNull(LocalMultiLibraryMediaStoreCopy.review(
                engine, status.infoHash, status.nativeReviewToken)).copy(plex = true)
            val denied = LocalMultiLibraryMediaStoreCopy.copyReviewed(context, engine, review, setOf(names.first())) { false }
            assertEquals(LocalMultiLibraryMediaStoreCopy.State.BLOCKED, denied.state)
            assertEquals(before, ownRows(marker, includePending = true))
            val result = AtomicReference<LocalMultiLibraryMediaStoreCopy.Result?>()
            compose.setContent {
                MaterialTheme {
                    LocalLibraryCopyPanel(status, engineProvider = { engine }, onBatchResult = { result.set(it) })
                }
            }
            compose.onNodeWithText("Copy multiple files to Downloads").performClick()
            awaitReview(names.size)
            compose.onNodeWithText("Use Plex names", substring = true).performClick()
            compose.onNodeWithText("Copy as $marker.Show.s01e05.720p.HDTV.srt", substring = true).assertExists()
            compose.onNodeWithText("Copy selected (3)").performClick()
            compose.waitUntil(90_000) { result.get() != null }
            val response = requireNotNull(result.get())
            try {
                assertEquals("${response.message} ${rowStates(marker)}", LocalMultiLibraryMediaStoreCopy.State.COPIED, response.state)
                assertEquals(names.toSet(), response.published.map { it.originalName }.toSet())
                val common = response.published.map { it.publishedName.substringBeforeLast('.').removeSuffix(".eng.forced") }.distinct().single()
                assertTrue(common.startsWith("$marker.Show.s01e05.720p.HDTV-"))
                assertEquals("$common.eng.forced.srt", response.published.single {
                    it.originalName.endsWith(".eng.forced.srt")
                }.publishedName)
                response.published.forEach { row ->
                    assertEquals(row.originalName.substringAfterLast('.'), row.publishedName.substringAfterLast('.'))
                    payload.getValue(row.originalName).assertMatches(requireNotNull(resolver.openInputStream(row.uri)))
                }
            } finally {
                response.published.forEach { assertEquals(1, resolver.delete(it.uri, null, null)) }
            }
        }
    }

    @Test fun seedingFlatBatchCopiesThroughUiAndPreservesOriginalsAndExistingCanary() {
        val marker = "librarybatch" + java.lang.Long.toHexString(System.nanoTime())
        val names = listOf("a" + marker + ".bin", "b" + marker + ".txt")
        // Each member exceeds the old 8 MiB limit and together exceed the old 16 MiB batch limit.
        withCompletedBatch(marker, names, payloadSize = { 9 * 1024 * 1024 + it.length }) { engine, status, _, payload ->
            val downloads = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val canary = requireNotNull(resolver.insert(downloads, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, names.first())
                put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Chunks Exports/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }))
            val foreign = "existing user's bytes".toByteArray()
            val result = AtomicReference<LocalMultiLibraryMediaStoreCopy.Result?>()
            try {
                requireNotNull(resolver.openOutputStream(canary, "w")).use { it.write(foreign) }
                assertEquals(1, resolver.update(canary, ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }, null, null))
                val before = ownRows(marker, includePending = true)
                val warningsBefore = batchWarnings()
                assertTrue(status.nativeReviewToken.isNotBlank())
                val stale = LocalMultiLibraryMediaStoreCopy.copyNew(context, engine, status.infoHash,
                    expectedNativeReviewToken = status.nativeReviewToken + "-stale")
                assertEquals(LocalMultiLibraryMediaStoreCopy.State.BLOCKED, stale.state)
                assertEquals(before, ownRows(marker, includePending = true))
                assertEquals(warningsBefore, batchWarnings())
                val wrongMode = AtomicReference<LocalSingleLibraryMediaStoreCopy.Result?>()
                compose.setContent {
                    MaterialTheme {
                        LocalLibraryCopyPanel(status, engineProvider = { engine },
                            onBatchResult = { result.set(it) }, onResult = { wrongMode.set(it) })
                    }
                }
                compose.onNodeWithText("Copy single file to Downloads").performClick()
                compose.waitUntil(90_000) { wrongMode.get() != null }
                assertEquals(LocalSingleLibraryMediaStoreCopy.State.BLOCKED, wrongMode.get()?.state)
                assertEquals(before, ownRows(marker, includePending = true))
                compose.onNodeWithText("Copy multiple files to Downloads").performClick()
                awaitReview()
                assertEquals(before, ownRows(marker, includePending = true))
                compose.onNodeWithText("Copy selected (2)").performClick()
                compose.waitUntil(90_000) { result.get() != null }
                val response = requireNotNull(result.get())
                assertEquals(response.message, LocalMultiLibraryMediaStoreCopy.State.COPIED, response.state)
                assertEquals(0, response.remaining)
                assertEquals(names.toSet(), response.published.map { it.originalName }.toSet())
                assertEquals(2, response.published.map { it.uri }.distinct().size)
                response.published.forEach { row ->
                    assertNotEquals(canary, row.uri)
                    payload.getValue(row.originalName).assertMatches(requireNotNull(resolver.openInputStream(row.uri)))
                }
                assertEquals(before + response.published.map { it.uri }, ownRows(marker, includePending = true))
                assertArrayEquals(foreign, requireNotNull(resolver.openInputStream(canary)).use { it.readBytes() })
                assertEquals(warningsBefore, batchWarnings())
                compose.onNodeWithText("Created 2 distinct verified Downloads copies", substring = true).assertExists()
            } finally {
                result.get()?.published.orEmpty().forEach { assertEquals(1, resolver.delete(it.uri, null, null)) }
                assertEquals(1, resolver.delete(canary, null, null))
            }
        }
    }

    private fun awaitReview(count: Int = 2) {
        compose.waitUntil(30_000) {
            compose.onAllNodesWithText("Copy selected ($count)").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun reviewCanCancelOrSkipWithoutCreatingAnySkippedRows() {
        val marker = "libraryskip" + java.lang.Long.toHexString(System.nanoTime())
        val names = listOf("a$marker.bin", "b$marker.txt")
        withCompletedBatch(marker, names) { engine, status, _, payload ->
            val before = ownRows(marker, includePending = true)
            val warnings = batchWarnings()
            val review = requireNotNull(LocalMultiLibraryMediaStoreCopy.review(engine, status.infoHash, status.nativeReviewToken))
            val stale = review.copy(source = LocalLibraryCopySource(review.source.sourceRoot, review.source.files.reversed()))
            for ((candidate, skipped) in listOf(stale to setOf(names.last()), review to names.toSet(), review to setOf("unknown"))) {
                val refused = LocalMultiLibraryMediaStoreCopy.copyReviewed(context, engine, candidate, skipped) { false }
                assertEquals(LocalMultiLibraryMediaStoreCopy.State.BLOCKED, refused.state)
            }
            val result = AtomicReference<LocalMultiLibraryMediaStoreCopy.Result?>()
            try {
                compose.setContent {
                    MaterialTheme { LocalLibraryCopyPanel(status, engineProvider = { engine }, onBatchResult = result::set) }
                }
                compose.onNodeWithText("Copy multiple files to Downloads").performClick()
                awaitReview()
                names.forEach { compose.onNodeWithText(it).performClick() }
                compose.onNodeWithText("Copy selected (0)").assertIsNotEnabled()
                compose.onNodeWithText("Cancel").performClick()
                assertNull(result.get())
                compose.onNodeWithText("Copy multiple files to Downloads").performClick()
                awaitReview()
                compose.onNodeWithText(names.last()).performClick()
                assertEquals(before, ownRows(marker, includePending = true))
                compose.onNodeWithText("Copy selected (1)").performClick()
                compose.waitUntil(90_000) { result.get() != null }
                val response = requireNotNull(result.get())
                assertEquals(response.message, LocalMultiLibraryMediaStoreCopy.State.COPIED, response.state)
                assertEquals(listOf(names.last()), response.skipped)
                assertEquals(0, response.remaining)
                val row = response.published.single()
                assertEquals(names.first(), row.originalName)
                assertEquals(before + row.uri, ownRows(marker, includePending = true))
                payload.getValue(names.first()).assertMatches(requireNotNull(resolver.openInputStream(row.uri)))
                assertEquals(warnings, batchWarnings())
            } finally {
                result.get()?.published.orEmpty().forEach { assertEquals(1, resolver.delete(it.uri, null, null)) }
            }
        }
    }

    @Test fun cancelledFlatBatchKeepsFirstVerifiedCopyAndReportsUnpublishedRemainder() {
        val marker = "librarycancel" + java.lang.Long.toHexString(System.nanoTime())
        val names = listOf("a" + marker + ".bin", "b" + marker + ".json")
        withCompletedBatch(marker, names) { engine, status, _, payload ->
            val before = ownRows(marker, includePending = true)
            val warningsBefore = batchWarnings().size
            // Cancel only after the real provider has published a new row;
            // don't rely on the number of preflight/pinned-read callbacks.
            val result = LocalMultiLibraryMediaStoreCopy.copyNew(context, engine, status.infoHash) {
                (ownRows(marker, includePending = false) - before).isNotEmpty()
            }
            try {
                assertEquals(result.message, LocalMultiLibraryMediaStoreCopy.State.PARTIAL, result.state)
                assertEquals(1, result.remaining)
                val row = result.published.single()
                assertEquals(before + row.uri, ownRows(marker, includePending = true))
                payload.getValue(row.originalName).assertMatches(requireNotNull(resolver.openInputStream(row.uri)))
                val warnings = batchWarnings()
                assertEquals(warningsBefore + 1, warnings.size)
                assertTrue(warnings.any { it.contains("library copy batch was stopped after 1 of 2") })
            } finally {
                result.published.forEach { assertEquals(1, resolver.delete(it.uri, null, null)) }
            }
        }
    }

    @Test fun boundV2AndHybridSkipStillRequireEverySelectedPieceBeforeAnyPublication() {
        for (pure in listOf(true, false)) {
            val marker = "boundcopy" + java.lang.Long.toHexString(System.nanoTime())
            val names = listOf("a$marker.bin", "b$marker.txt")
            withCompletedBatch(marker, names, verifiedPureV2 = pure) { engine, status, source, payload ->
                val before = ownRows(marker, includePending = true)
                val review = requireNotNull(LocalMultiLibraryMediaStoreCopy.review(engine, status.infoHash, status.nativeReviewToken))
                assertEquals(requireNotNull(status.verifiedV2Identity), review.source.proof?.identity)
                val selected = File(source, names.last())
                val original = selected.readBytes()
                val skip = setOf(names.first())
                try {
                    selected.writeBytes(original.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() })
                    val blocked = LocalMultiLibraryMediaStoreCopy.copyReviewed(context, engine, review, skip) { false }
                    assertEquals(LocalMultiLibraryMediaStoreCopy.State.BLOCKED, blocked.state)
                    assertEquals(before, ownRows(marker, includePending = true))
                } finally { selected.writeBytes(original) }
                val fresh = requireNotNull(LocalMultiLibraryMediaStoreCopy.review(engine, status.infoHash, status.nativeReviewToken))
                val result = LocalMultiLibraryMediaStoreCopy.copyReviewed(context, engine, fresh, skip) { false }
                try {
                    assertEquals(result.message, LocalMultiLibraryMediaStoreCopy.State.COPIED, result.state)
                    val row = result.published.single()
                    assertEquals(names.last(), row.originalName)
                    assertEquals(before + row.uri, ownRows(marker, includePending = true))
                    payload.getValue(row.originalName).assertMatches(requireNotNull(resolver.openInputStream(row.uri)))
                } finally {
                    result.published.forEach { assertEquals(1, resolver.delete(it.uri, null, null)) }
                }
            }
        }
    }

    @Test fun reviewedBep52SubfoldersPublishOnlyDistinctLeavesAfterExplicitConsent() {
        val marker = "nestedcopy" + java.lang.Long.toHexString(System.nanoTime())
        val paths = listOf("season 1/a$marker.bin", "season 2/extras/b$marker.txt")
        withCompletedBatch(marker, paths, verifiedPureV2 = true) { engine, status, _, payload ->
            val before = ownRows(marker, includePending = true)
            val result = AtomicReference<LocalMultiLibraryMediaStoreCopy.Result?>()
            // A legacy or non-reviewed caller may not silently discard hierarchy.
            val denied = LocalMultiLibraryMediaStoreCopy.copyNew(context, engine, status.infoHash)
            assertEquals(LocalMultiLibraryMediaStoreCopy.State.BLOCKED, denied.state)
            try {
                compose.setContent {
                    MaterialTheme {
                        LocalLibraryCopyPanel(status, engineProvider = { engine }, onBatchResult = { result.set(it) })
                    }
                }
                compose.onNodeWithText("Copy multiple files to Downloads").performClick()
                awaitReview()
                paths.forEach { compose.onNodeWithText(it, substring = true).assertExists() }
                assertEquals(before, ownRows(marker, includePending = true))
                compose.onNodeWithText("Copy selected (2)").performClick()
                compose.waitUntil(90_000) { result.get() != null }
                val done = requireNotNull(result.get())
                assertEquals(done.message, LocalMultiLibraryMediaStoreCopy.State.COPIED, done.state)
                assertEquals(paths.toSet(), done.published.map { it.originalName }.toSet())
                assertEquals(2, done.published.map { it.uri }.distinct().size)
                done.published.forEach { row ->
                    assertFalse('/' in row.publishedName)
                    payload.getValue(row.originalName).assertMatches(requireNotNull(resolver.openInputStream(row.uri)))
                }
                assertEquals(before + done.published.map { it.uri }, ownRows(marker, includePending = true))
            } finally {
                result.get()?.published.orEmpty().forEach { assertEquals(1, resolver.delete(it.uri, null, null)) }
            }
        }
        val collision = "same" + marker
        withCompletedBatch(collision, listOf("A/$collision.bin", "B/$collision.bin"),
            verifiedPureV2 = false) { engine, status, _, _ ->
            val before = ownRows(collision, includePending = true)
            val review = requireNotNull(LocalMultiLibraryMediaStoreCopy.review(engine, status.infoHash,
                status.nativeReviewToken, flatten = true))
            assertEquals(setOf("A - $collision.bin", "B - $collision.bin"), review.names.values.toSet())
            assertEquals(before, ownRows(collision, includePending = true))
        }
    }

    @Test fun nestedOrUnsupportedBatchRefusesBeforeAnyProviderRowOrBatchIntent() {
        val marker = "libraryrefused" + java.lang.Long.toHexString(System.nanoTime())
        withCompletedBatch(marker, listOf("a" + marker + ".bin", "nested/b" + marker + ".txt")) {
                engine, status, _, _ ->
            val before = ownRows(marker, includePending = true)
            val warningsBefore = batchWarnings()
            val result = LocalMultiLibraryMediaStoreCopy.copyNew(context, engine, status.infoHash)
            assertEquals(result.message, LocalMultiLibraryMediaStoreCopy.State.BLOCKED, result.state)
            assertTrue(result.published.isEmpty())
            assertEquals(before, ownRows(marker, includePending = true))
            assertEquals(warningsBefore, batchWarnings())
        }
    }
}

internal class MediaStoreFixturePayload(private val size: Int, private val seed: Long, private val exact: ByteArray? = null) {
    private fun forEachChunk(consume: (ByteArray, Int) -> Unit) {
        if (exact != null) {
            for (from in exact.indices step DEFAULT_BUFFER_SIZE) {
                val part = exact.copyOfRange(from, minOf(from + DEFAULT_BUFFER_SIZE, exact.size))
                consume(part.copyOf(DEFAULT_BUFFER_SIZE), part.size)
            }
            return
        }
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        val random = Random(seed)
        var remaining = size
        while (remaining > 0) {
            val count = minOf(remaining, buffer.size)
            random.nextBytes(buffer)
            if (count < buffer.size) buffer.fill(0, count)
            consume(buffer, count)
            remaining -= count
        }
    }

    fun writeTo(output: OutputStream) =
        forEachChunk { bytes, count -> output.write(bytes, 0, count) }

    fun writeTo(file: File) = file.outputStream().use(::writeTo)

    fun assertMatches(stream: InputStream) = DataInputStream(stream).use { input ->
        val actual = ByteArray(DEFAULT_BUFFER_SIZE)
        forEachChunk { expected, count ->
            input.readFully(actual, 0, count)
            if (count < actual.size) actual.fill(0, count)
            assertArrayEquals(expected, actual)
        }
        assertEquals("The copy must end after the exact payload", -1, input.read())
    }
}
