package io.github.gamesbyian.chunks

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.model.UniversalAddCoordinator
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class SharedTorrentDocumentInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var fixture: OwnedFixtureDocumentsTree
    private var priorOwner: OwnedFixtureDocumentsTree? = null
    private val goodBytes: ByteArray get() =
        ("d8:announce14:http://ignored4:info" +
        "d6:lengthi5e4:name8:test.txt12:piece lengthi16384e6:pieces20:" +
        "01234567890123456789ee").toByteArray(Charsets.UTF_8)

    @Before fun setUp() {
        fixture = OwnedFixtureDocumentsTree(context, "shared-torrent-")
    }

    @After fun tearDown() {
        val failures = mutableListOf<Throwable>()
        runCatching { if (::fixture.isInitialized) fixture.close() }.exceptionOrNull()?.let(failures::add)
        runCatching {
            priorOwner?.use { sibling ->
                val retained = context.contentResolver.openInputStream(sibling.childDocument("prior.torrent"))
                    ?.use { it.readBytes() }
                assertArrayEquals("Retire only the document fixture that this test owns", goodBytes, retained)
            }
        }.exceptionOrNull()?.let(failures::add)
        MultipleFailureException.assertEmpty(failures)
    }

    private fun document(bytes: ByteArray): Uri {
        val uri = requireNotNull(DocumentsContract.createDocument(
            context.contentResolver, fixture.root, "application/x-bittorrent", "sample.torrent"))
        context.contentResolver.openOutputStream(uri, "wt").use {
            requireNotNull(it).write(bytes)
        }
        return uri
    }

    @Test fun documentFixtureReadsExactBytesFromItsOwnProcess() = runBlocking<Unit> {
        val authority = FixtureDocumentsProvider.authority(context)
        val provider = requireNotNull(context.packageManager.resolveContentProvider(authority, 0))
        assertEquals("${context.packageName}:documents_fixture", provider.processName)
        assertEquals(context.applicationInfo.uid, provider.applicationInfo.uid)
        val previous = OwnedFixtureDocumentsTree(context, "prior-shared-torrent-")
        priorOwner = previous
        File(previous.directory, "prior.torrent").writeBytes(goodBytes)
        assertArrayEquals(goodBytes,
            SharedTorrentDocument.read(context.contentResolver, document(goodBytes)).bytes)
    }

    @Test fun androidShareChoosesExactlyOneSourceWhenTorrentAndTextBothExist() {
        val uri = document(goodBytes)
        val magnet = "magnet:?xt=urn:btih:" + "b".repeat(40) + "&dn=Shared"
        val both = Intent(Intent.ACTION_SEND).apply {
            type = "application/x-bittorrent"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TEXT, magnet)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chosen = ExternalAddSource.fromIntent(both)
        assertTrue("An explicit content document must outrank incidental shared text",
            chosen is ExternalAddSource.TorrentDocument)
        assertEquals(uri, (chosen as ExternalAddSource.TorrentDocument).uri)
        val onlyMagnet = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, magnet)
        }
        assertEquals(ExternalAddSource.Magnet(magnet),
            ExternalAddSource.fromIntent(onlyMagnet))
        assertNull(ExternalAddSource.fromIntent(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "not a torrent")
        }))
    }

    @Test fun androidViewsAndSharesAcceptOnlyExplicitTorrentContent() {
        val good = document(goodBytes)
        assertEquals(good, SharedTorrentDocument.fromIntent(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(good, "application/x-bittorrent")
            }))
        assertEquals(good, SharedTorrentDocument.fromIntent(
            Intent(Intent.ACTION_SEND).apply {
                type = "application/x-bittorrent"
                putExtra(Intent.EXTRA_STREAM, good)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }))
        assertEquals(good, SharedTorrentDocument.fromIntent(
            Intent(Intent.ACTION_SEND).apply {
                type = "application/x-torrent"
                clipData = android.content.ClipData.newUri(context.contentResolver, "torrent", good)
            }))
        assertNull(SharedTorrentDocument.fromIntent(
            Intent(Intent.ACTION_VIEW).apply { setDataAndType(good, "application/pdf") }))
        assertNull(SharedTorrentDocument.fromIntent(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse("file:///sdcard/Download/sample.torrent"),
                    "application/x-bittorrent")
            }))
        assertNull(SharedTorrentDocument.fromIntent(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse("https://example.test/sample.torrent"),
                    "application/x-bittorrent")
            }))
        assertNull(SharedTorrentDocument.fromIntent(
            Intent(Intent.ACTION_SEND_MULTIPLE).apply { type = "application/x-bittorrent" }))
    }

    @Test fun genericBinaryOpaqueContentUriIsOnlyAnUnsubmittedSource() = runBlocking<Unit> {
        // A provider's document ID need not contain its display name.
        val opaque = Uri.parse("content://example.documents/document/734829")
        assertFalse(opaque.lastPathSegment.orEmpty().endsWith(".torrent"))
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(opaque, "application/octet-stream")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        assertEquals(opaque, SharedTorrentDocument.fromIntent(view))
        assertEquals(ExternalAddSource.TorrentDocument(opaque),
            ExternalAddSource.fromIntent(view))
        assertEquals(opaque, SharedTorrentDocument.fromIntent(Intent(Intent.ACTION_SEND).apply {
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_STREAM, opaque)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }))
        // Generic MIME cannot authorize raw paths or an unrelated explicit type.
        assertNull(SharedTorrentDocument.fromIntent(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(opaque, "image/png")
        }))
        assertNull(SharedTorrentDocument.fromIntent(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse("file:///sdcard/fake.torrent"), "application/octet-stream")
        }))
        assertNull(SharedTorrentDocument.fromIntent(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(opaque, "text/plain")
        }))
        // Valid content still passes the exact bounded metainfo parser; a
        // generic binary's declared type never authorizes an Add.
        val valid = document(goodBytes)
        assertArrayEquals(goodBytes,
            SharedTorrentDocument.read(context.contentResolver, valid).bytes)
        val invalid = document("not bencoded metainfo".toByteArray())
        try {
            SharedTorrentDocument.read(context.contentResolver, invalid)
            fail("Generic content must not pass the strict torrent parser")
        } catch (_: RuntimeException) { }
    }

    @Test fun genericBinaryOpaqueViewIsRegisteredInAndroidChooser() {
        val opaque = Uri.parse("content://opaque.example.documents/document/842720")
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(opaque, "application/octet-stream")
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        val matches = context.packageManager.queryIntentActivities(
            intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
        assertTrue("Chunks must be an Open with target even for opaque content IDs",
            matches.any { it.activityInfo.packageName == context.packageName &&
                it.activityInfo.name.endsWith(".MainActivity") })
    }

    @Test fun malformedStreamExtraCannotCrashOrSubstituteAClipDocumentOrMagnet() {
        val valid = document(goodBytes)
        val magnet = "magnet:?xt=urn:btih:" + "b".repeat(40)
        // Both the typed Parcelable cast and the fail-closed source gate
        // matter: modern Android may throw for a bad type or return null.
        for (wrong in listOf<Any>("content://fixture.documents/other.torrent", 42)) {
            val shared = Intent(Intent.ACTION_SEND).apply {
                type = "application/x-bittorrent"
                when (wrong) {
                    is String -> putExtra(Intent.EXTRA_STREAM, wrong)
                    is Int -> putExtra(Intent.EXTRA_STREAM, wrong)
                }
                clipData = android.content.ClipData.newUri(
                    context.contentResolver, "valid alternate document", valid)
                putExtra(Intent.EXTRA_TEXT, magnet)
            }
            assertNull("Invalid explicit EXTRA_STREAM may not choose a different ClipData URI",
                SharedTorrentDocument.fromIntent(shared))
            assertNull("Invalid document must not silently fall through to magnet",
                ExternalAddSource.fromIntent(shared))
        }
        // A correctly typed EXTRA_STREAM retains its original exact URI
        // identity even with an incidental magnet string present.
        assertEquals(ExternalAddSource.TorrentDocument(valid),
            ExternalAddSource.fromIntent(Intent(Intent.ACTION_SEND).apply {
                type = "application/x-bittorrent"
                putExtra(Intent.EXTRA_STREAM, valid)
                putExtra(Intent.EXTRA_TEXT, magnet)
            }))
    }

    @Test fun conflictingOrMultipleSharedUrisNeverPickAnArbitraryTorrent() {
        val first = document(goodBytes)
        val second = Uri.parse("content://fixture.documents/download/other.torrent")
        val matching = android.content.ClipData.newUri(
            context.contentResolver, "torrent", first)
        assertEquals(first, SharedTorrentDocument.fromIntent(
            Intent(Intent.ACTION_SEND).apply {
                type = "application/x-bittorrent"
                putExtra(Intent.EXTRA_STREAM, first)
                clipData = matching
            }))
        // EXTRA_STREAM alone and one valid ClipData URI remain supported.
        assertEquals(first, SharedTorrentDocument.fromIntent(
            Intent(Intent.ACTION_SEND).apply {
                type = "application/x-bittorrent"
                putExtra(Intent.EXTRA_STREAM, first)
            }))
        assertNull(SharedTorrentDocument.fromIntent(
            Intent(Intent.ACTION_SEND).apply {
                type = "application/x-bittorrent"
                putExtra(Intent.EXTRA_STREAM, first)
                clipData = android.content.ClipData.newUri(
                    context.contentResolver, "different torrent", second)
            }))
        val multiple = android.content.ClipData.newUri(
            context.contentResolver, "first torrent", first).apply {
            addItem(android.content.ClipData.Item(second))
        }
        assertNull(SharedTorrentDocument.fromIntent(
            Intent(Intent.ACTION_SEND).apply {
                type = "application/x-bittorrent"
                putExtra(Intent.EXTRA_STREAM, first)
                clipData = multiple
            }))
        assertNull(SharedTorrentDocument.fromIntent(
            Intent(Intent.ACTION_SEND).apply {
                type = "application/x-bittorrent"
                clipData = multiple
            }))
    }

    @Test fun invalidDocumentSharesCannotSilentlyBecomeIncidentalMagnetDrafts() {
        val first = document(goodBytes)
        val second = Uri.parse("content://fixture.documents/download/another.torrent")
        val magnet = "magnet:?xt=urn:btih:" + "b".repeat(40)
        val conflicting = Intent(Intent.ACTION_SEND).apply {
            type = "application/x-bittorrent"
            putExtra(Intent.EXTRA_STREAM, first)
            clipData = android.content.ClipData.newUri(
                context.contentResolver, "other torrent", second)
            putExtra(Intent.EXTRA_TEXT, magnet)
        }
        assertNull("Conflicting documents must not fall through to shared text",
            ExternalAddSource.fromIntent(conflicting))

        val multiple = android.content.ClipData.newUri(
            context.contentResolver, "first torrent", first).apply {
            addItem(android.content.ClipData.Item(second))
        }
        assertNull(ExternalAddSource.fromIntent(Intent(Intent.ACTION_SEND).apply {
            type = "application/x-bittorrent"
            clipData = multiple
            putExtra(Intent.EXTRA_TEXT, magnet)
        }))

        assertNull("An explicitly shared document with the wrong MIME is refused",
            ExternalAddSource.fromIntent(Intent(Intent.ACTION_SEND).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_STREAM, first)
                putExtra(Intent.EXTRA_TEXT, magnet)
            }))

        // A genuine text share must still work when Android also supplies
        // text-only ClipData; there is no competing document URI.
        assertEquals(ExternalAddSource.Magnet(magnet),
            ExternalAddSource.fromIntent(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                clipData = android.content.ClipData.newPlainText("magnet", magnet)
                putExtra(Intent.EXTRA_TEXT, magnet)
            }))
    }

    @Test fun explicitLocalV2DocumentRegistersOnceAndRestoresTheSameStoppedIdentity() = runBlocking {
        val bytes = ByteArray(35_000) { (it % 241).toByte() }
        val entry = TorrentMetainfoBuilder.Entry(listOf("episode.bin"), bytes.size.toLong()) { bytes.inputStream() }
        val created = TorrentMetainfoBuilder.buildForShare(
            TorrentMetainfoBuilder.Request("episode.bin", listOf(entry)), v2Only = true)
        val uri = document(created.torrent)
        val shared = ExternalAddSource.TorrentDocument(uri)
        assertTrue(runCatching { shared.review(context.contentResolver) }.isFailure)
        val review = shared.review(context.contentResolver, localSelected = true)
        assertEquals(uri, review.originalDocument)
        assertEquals(null, review.preview.infoHashV1)
        assertEquals(created.infoHashV2, review.preview.expectedHash)
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "local-v2-").toFile()
        try {
            val folder = File(root, "place").apply { check(mkdir()) }
            val place = LocalDownloadPlace(LocalPlaceKind.APP_STORAGE, folder, "Local", "Test fixture")
            val intent = LocalUniversalAddAdapter.torrentIntent(review, place, "", false, false)
            val session = LocalAddAttemptSession()
            assertTrue(LocalUniversalAddAdapter.review(session.coordinator, intent, true, false).accepted)
            assertTrue(session.coordinator.authorizeByUser())
            val ticket = requireNotNull(session.coordinator.beginSubmission(1000))
            session.bindPlace(ticket, place)
            val identity = requireNotNull(ticket.intent.source.reviewedIdentity)
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = File(root, "resume"))
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                val frozen = requireNotNull(ticket.intent.source.metainfoForSubmission())
                val result = LocalAddExecution.torrent(engine, frozen, folder, false, { null }, false,
                    reviewedFileIdentity = identity)
                assertTrue(result.added is LocalAddResult.AddedStopped)
                session.noteNativeResult(ticket, result.added, place)
                val rows = requireNotNull(engine.completePolicyInventory())
                val evidence = requireNotNull(session.observationFor(ticket, rows, 1001))
                assertEquals(UniversalAddCoordinator.Readback.VERIFIED, session.coordinator.reconcileExactSession(ticket, evidence))
                assertNull(session.coordinator.beginSubmission(1002))
                val row = requireNotNull(engine.exactStatus(identity))
                val changed = row.copy(nativeReviewToken = "different-registration")
                assertEquals(io.github.gamesbyian.chunks.engine.LocalCommandOutcome.REFUSED,
                    engine.recheckRegistration(changed).outcome)
                assertEquals(io.github.gamesbyian.chunks.engine.LocalCommandOutcome.VERIFIED,
                    engine.recheckRegistration(row).outcome)
                val observed = io.github.gamesbyian.chunks.model.UnifiedTransferObservations.fromLocal(
                    io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL, requireNotNull(engine.exactStatus(identity)))
                assertNull(engine.reviewV2Files(observed.copy(localRegistration = changed.nativeReviewToken)))
                assertNull(engine.reviewV2Files(observed.copy(reportedSaveFolder = root.absolutePath)))
                val inventory = requireNotNull(engine.reviewV2Files(observed))
                val file = inventory.files.single()
                assertEquals(io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome.STALE_REVIEW,
                    engine.setFilePriority(row.infoHash, file, 7, registration = changed))
                assertEquals(io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome.VERIFIED,
                    engine.setFilePriority(row.infoHash, file, 7, registration = row))
                assertEquals(7, engine.reviewV2Files(observed)?.files?.single()?.priority)
                assertEquals(identity, session.coordinator.receiptIdentity)
            }
            LocalTorrentEngine(config).use { restored ->
                restored.start()
                val row = requireNotNull(restored.exactStatus(identity))
                assertTrue(row.stopped)
                assertEquals(identity, row.verifiedV2Identity)
                assertEquals(1, restored.list().size)
            }
            LocalTorrentEngine(config).use { reopened ->
                reopened.start()
                val port = EngineLocalDetailsPort(reopened)
                val reviewed = requireNotNull(port.exactV2Status(identity))
                assertFalse(port.removeVerifiedKeepingData(reviewed.copy(nativeReviewToken = "replaced")))
                assertEquals(reviewed.nativeReviewToken, port.exactV2Status(identity)?.nativeReviewToken)
                val canary = File(folder, "keep.txt").apply { writeText("kept") }
                assertTrue(port.removeVerifiedKeepingData(reviewed))
                assertEquals("kept", canary.readText())
            }
            LocalTorrentEngine(config).use { empty ->
                empty.start()
                assertNull(empty.exactStatus(identity))
                assertTrue(empty.list().isEmpty())
            }
            assertArrayEquals(created.torrent, SharedTorrentDocument.readPickedLocal(context.contentResolver, uri).bytes)
        } finally { assertTrue(root.deleteRecursively()) }
    }

    @Test fun grantedDocumentUsesExistingStrictV1MetainfoParserOnly() = runBlocking<Unit> {
        val uri = document(goodBytes)
        val result = SharedTorrentDocument.read(context.contentResolver, uri)
        assertArrayEquals(goodBytes, result.bytes)
        assertEquals("test.txt", result.preview.name)
        assertEquals(5L, result.preview.sizeBytes)
        assertEquals(TorrentMetainfoReader.preview(goodBytes).infoHashV1,
            result.preview.infoHashV1)
    }

    @Test fun sharedMetainfoStreamParserRefusesProvidersThatMakeNoProgress() {
        val zeros = object : java.io.InputStream() {
            var reads = 0
            override fun read(): Int = -1
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                reads++
                return 0
            }
        }
        try {
            SharedTorrentDocument.readStream(zeros)
            fail("Zero-byte read loop must be bounded, including in remote Add picker")
        } catch (e: java.io.IOException) {
            assertTrue(e.message.orEmpty().contains("no torrent bytes"))
        }
        assertEquals(17, zeros.reads)

        // Both VIEW/SEND and remote picker use the same strict v1 parser.
        val reviewed = SharedTorrentDocument.readStream(
            java.io.ByteArrayInputStream(goodBytes))
        assertArrayEquals(goodBytes, reviewed.bytes)
        assertEquals(TorrentMetainfoReader.preview(goodBytes).infoHashV1,
            reviewed.preview.infoHashV1)
    }

    @Test fun invalidAndOversizedContentCannotProduceReviewedTorrent() = runBlocking<Unit> {
        val bad = document("not bencoded torrent".toByteArray())
        try {
            SharedTorrentDocument.read(context.contentResolver, bad)
            fail("Invalid metainfo must be rejected before local Add review")
        } catch (_: RuntimeException) { }
        val huge = document(ByteArray(TorrentMetainfoReader.MAX_BYTES + 1) { 0x41 })
        try {
            SharedTorrentDocument.read(context.contentResolver, huge)
            fail("Oversize external torrent must fail without engine access")
        } catch (_: java.io.IOException) { }
        try {
            SharedTorrentDocument.read(context.contentResolver,
                Uri.parse("file:///sdcard/Download/file.torrent"))
            fail("Direct file paths must not be accepted from external intents")
        } catch (_: IllegalArgumentException) { }
    }
}
