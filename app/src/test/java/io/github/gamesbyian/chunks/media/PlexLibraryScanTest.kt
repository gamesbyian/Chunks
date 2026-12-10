package io.github.gamesbyian.chunks.media

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.CompletionHandoffKind
import io.github.gamesbyian.chunks.LocalCompletionNotices
import io.github.gamesbyian.chunks.LocalCompletionObservation
import io.github.gamesbyian.chunks.LocalCompletionWatches
import io.github.gamesbyian.chunks.discovery.ServiceHttp
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import java.io.IOException
import java.net.URI
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlexLibraryScanTest {
    @get:Rule val temporary = TemporaryFolder()
    private val address = "https://plex-fixture.example"
    private val token = "private-test-token"

    @Test fun savedMachineMismatchAndRevocationCannotReadTheReplacementLibraryRoster() = runBlocking {
        val fixture = PlexFixture()
        val scanner = PlexLibraryScan(MediaManagerImport.Receipts(), fixture)
        assertEquals("plex-test-123", scanner.read(address, token, "plex-test-123")?.serverId)
        fixture.reads.clear()
        fixture.serverId = "replacement-plex-machine"
        assertNull(scanner.read(address, token, "plex-test-123"))
        assertEquals(listOf("/identity"), fixture.reads)
        fixture.reads.clear()
        fixture.serverId = "plex-test-123"
        var authorized = true
        fixture.afterIdentity = { authorized = false }
        assertNull(scanner.read(address, token, "plex-test-123") { authorized })
        assertEquals(listOf("/identity"), fixture.reads)
        assertTrue(fixture.writes.isEmpty())
    }

    @Test fun scanIsExplicitAndASeparateExactLibraryReadVerifiesNewScannerState() = runBlocking {
        val fixture = PlexFixture()
        val directory = temporary.newFolder()
        val scanner = PlexLibraryScan(MediaManagerImport.Receipts(directory), fixture)
        val server = requireNotNull(scanner.read(address, token))
        val library = server.libraries.single()
        assertTrue(fixture.writes.isEmpty())
        assertEquals(PlexLibraryScan.RequestStatus.NOT_SENT, scanner.request(server, library, token) { false })
        assertEquals(PlexLibraryScan.RequestStatus.ACKNOWLEDGED, scanner.request(server, library, token) { true })
        assertEquals(listOf("/library/sections/4/refresh"), fixture.writes)
        val reopened = PlexLibraryScan(MediaManagerImport.Receipts(directory), fixture)
        assertEquals(PlexLibraryScan.ScanStatus.WAITING_FOR_SCAN, reopened.check(server, library, token))
        fixture.scanning = true
        assertEquals(PlexLibraryScan.ScanStatus.SCAN_RUNNING, reopened.check(server, library, token))
        fixture.scanning = false
        fixture.scannedAt = requireNotNull(fixture.scannedAt) + 1
        assertEquals(PlexLibraryScan.ScanStatus.NEW_SCAN_REPORTED, reopened.check(server, library, token))
        assertEquals(1, fixture.writes.size)
        val newReview = requireNotNull(reopened.read(address, token))
        assertEquals(PlexLibraryScan.RequestStatus.ACKNOWLEDGED, reopened.request(newReview, newReview.libraries.single(), token) { true })
        assertEquals(2, fixture.writes.size)
    }

    @Test fun aServerWithOnlyRefreshingStillSupportsOneScanAndDurableStateReadback() = runBlocking {
        val fixture = PlexFixture().apply { scannedAt = null }
        val directory = temporary.newFolder()
        val scanner = PlexLibraryScan(MediaManagerImport.Receipts(directory), fixture)
        val server = requireNotNull(scanner.read(address, token))
        val library = server.libraries.single()
        assertEquals(PlexLibraryScan.RequestStatus.ACKNOWLEDGED, scanner.request(server, library, token) { true })
        assertEquals(PlexLibraryScan.ScanStatus.WAITING_FOR_SCAN, scanner.check(server, library, token))
        assertEquals(PlexLibraryScan.RequestStatus.ALREADY_RECORDED, scanner.request(server, library, token) { true })
        fixture.scanning = true
        assertEquals(PlexLibraryScan.ScanStatus.SCAN_RUNNING, scanner.check(server, library, token))
        fixture.scanning = false
        val reopened = PlexLibraryScan(MediaManagerImport.Receipts(directory), fixture)
        assertEquals(PlexLibraryScan.ScanStatus.NEW_SCAN_REPORTED, reopened.check(server, library, token))
        assertEquals(1, fixture.writes.size)
    }

    @Test fun replacedServerAndLostReplyCannotTriggerAnotherScan() = runBlocking {
        val fixture = PlexFixture()
        val directory = temporary.newFolder()
        val scanner = PlexLibraryScan(MediaManagerImport.Receipts(directory), fixture)
        val server = requireNotNull(scanner.read(address, token))
        val library = server.libraries.single()
        fixture.serverId = "other-server"
        assertEquals(PlexLibraryScan.RequestStatus.NOT_SENT, scanner.request(server, library, token) { true })
        assertTrue(fixture.writes.isEmpty())
        fixture.serverId = server.serverId
        fixture.loseResponse = true
        assertEquals(PlexLibraryScan.RequestStatus.DELIVERY_UNCERTAIN, scanner.request(server, library, token) { true })
        val reopened = PlexLibraryScan(MediaManagerImport.Receipts(directory), fixture)
        assertEquals(PlexLibraryScan.RequestStatus.ALREADY_RECORDED, reopened.request(server, library, token) { true })
        assertEquals(PlexLibraryScan.ScanStatus.WAITING_FOR_SCAN, reopened.check(server, library, token))
        fixture.libraryUUID = "other-library"
        assertEquals(PlexLibraryScan.ScanStatus.CHECK_FAILED, reopened.check(server, library, token))
        assertEquals(1, fixture.writes.size)
    }

    @Test fun malformedLibrariesAndSignedAddressWithQueryAreRefused() = runBlocking {
        val fixture = PlexFixture()
        val scanner = PlexLibraryScan(MediaManagerImport.Receipts(), fixture)
        assertNull(scanner.read("$address/?token=wrong", token))
        assertTrue(fixture.writes.isEmpty())
        fixture.sectionOverride = "<!DOCTYPE MediaContainer SYSTEM 'file:///etc/passwd'><MediaContainer size='0'/>"
        assertNull(scanner.read(address, token))
        fixture.sectionOverride = "<MediaContainer size='2'><Directory key='1' uuid='library-one' title='First' type='movie'/></MediaContainer>"
        assertNull(scanner.read(address, token))
    }

    @Test fun verifiedSelectedFilesPermitOneSeparatelyReviewedPlexRequest() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fixture = PlexFixture()
        val directory = temporary.newFolder()
        val scanner = PlexLibraryScan(MediaManagerImport.Receipts(directory), fixture)
        val status = LocalTransferStatus(
            infoHash = "5".repeat(40), name = "local fixture", state = LocalTransferState.DOWNLOADING,
            stopped = false, progressPpm = 100_000, wantedBytes = 100, doneBytes = 10,
            payloadDownloadedBytes = 10, payloadUploadedBytes = 0, peers = 1, savePath = "/local-fixture",
            error = null, nativeReviewToken = "native-plex-event"
        )
        val finished = status.copy(state = LocalTransferState.SEEDING, doneBytes = 100, progressPpm = 1_000_000)
        val files = listOf(0)
        assertTrue(LocalCompletionNotices.clearHistory(context))
        try {
            assertTrue(LocalCompletionNotices.watches.watch(status, files,
                LocalCompletionWatches.Rule.DEFAULT.copy(offerPlexScan = true)))
            LocalCompletionNotices.observe(context, listOf(finished)) { LocalCompletionObservation(finished, files, false) }
            assertTrue(LocalCompletionNotices.pendingHandoffs.value.isEmpty())
            LocalCompletionNotices.observe(context, listOf(finished)) { LocalCompletionObservation(finished, files, true) }
            val event = LocalCompletionNotices.pendingHandoffs.value.single()
            assertEquals(CompletionHandoffKind.PLEX_SCAN, event.kind)
            assertTrue(fixture.writes.isEmpty())
            val reviewed = requireNotNull(scanner.read(address, token))
            fixture.serverId = "replaced-server"
            fun claim() = LocalCompletionNotices.claimHandoff(context, event)
            assertEquals(PlexLibraryScan.RequestStatus.NOT_SENT,
                scanner.request(reviewed, reviewed.libraries.single(), token, beforeDispatch = ::claim) { true })
            assertEquals(listOf(event), LocalCompletionNotices.pendingHandoffs.value)

            fixture.serverId = reviewed.serverId
            fixture.loseResponse = true
            assertEquals(PlexLibraryScan.RequestStatus.DELIVERY_UNCERTAIN,
                scanner.request(reviewed, reviewed.libraries.single(), token, beforeDispatch = ::claim) { true })
            assertTrue(LocalCompletionNotices.pendingHandoffs.value.isEmpty())
            fixture.libraryUUID = "other-library"
            val reopened = PlexLibraryScan(MediaManagerImport.Receipts(directory), fixture)
            val different = requireNotNull(reopened.read(address, token))
            assertEquals(PlexLibraryScan.RequestStatus.NOT_SENT,
                reopened.request(different, different.libraries.single(), token, beforeDispatch = ::claim) { true })
            assertEquals(listOf("/library/sections/4/refresh"), fixture.writes)
            assertTrue(LocalCompletionNotices.readHistory(context).orEmpty().any {
                it.key == "${event.id}.1" && it.outcome == LocalCompletionWatches.Outcome.PLEX_SCAN_SUBMISSION_UNVERIFIED
            })
        } finally {
            LocalCompletionNotices.observe(context, emptyList()) { null }
            LocalCompletionNotices.clearHistory(context)
        }
    }

    private inner class PlexFixture : ServiceHttp {
        var serverId = "plex-test-123"
        var libraryUUID = "exact-library"
        var scanning = false
        var scannedAt: Long? = 500L
        var loseResponse = false
        var sectionOverride: String? = null
        var afterIdentity: () -> Unit = {}
        val reads = mutableListOf<String>()
        val writes = mutableListOf<String>()

        override fun get(uri: URI, headers: Map<String, String>): Pair<Int, ByteArray> {
            assertEquals("plex-fixture.example", uri.host)
            assertEquals(null, uri.query)
            assertEquals(token, headers["X-Plex-Token"])
            return when (uri.path) {
                "/identity" -> {
                    reads += uri.path
                    (200 to "<MediaContainer machineIdentifier='$serverId'/>".encodeToByteArray()).also { afterIdentity() }
                }
                "/library/sections" -> {
                    reads += uri.path
                    200 to (sectionOverride ?: """
                    <MediaContainer size="1"><Directory key="4" uuid="$libraryUUID" title="Test library"
                    type="movie" refreshing="${if (scanning) 1 else 0}" ${scannedAt?.let { "scannedAt=\"$it\"" }.orEmpty()}/></MediaContainer>
                    """.trimIndent()).encodeToByteArray()
                }
                "/library/sections/4/refresh" -> {
                    writes.add(uri.path)
                    if (loseResponse) throw IOException("Fixture lost the reply")
                    200 to ByteArray(0)
                }
                else -> error("Unexpected Plex path")
            }
        }
    }
}
