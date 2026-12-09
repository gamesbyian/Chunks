package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.discovery.ServiceHttp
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

    private inner class PlexFixture : ServiceHttp {
        var serverId = "plex-test-123"
        var libraryUUID = "exact-library"
        var scanning = false
        var scannedAt: Long? = 500L
        var loseResponse = false
        var sectionOverride: String? = null
        val writes = mutableListOf<String>()

        override fun get(uri: URI, headers: Map<String, String>): Pair<Int, ByteArray> {
            assertEquals("plex-fixture.example", uri.host)
            assertEquals(null, uri.query)
            assertEquals(token, headers["X-Plex-Token"])
            return when (uri.path) {
                "/identity" -> 200 to "<MediaContainer machineIdentifier='$serverId'/>".encodeToByteArray()
                "/library/sections" -> 200 to (sectionOverride ?: """
                    <MediaContainer size="1"><Directory key="4" uuid="$libraryUUID" title="Test library"
                    type="movie" refreshing="${if (scanning) 1 else 0}" ${scannedAt?.let { "scannedAt=\"$it\"" }.orEmpty()}/></MediaContainer>
                """.trimIndent()).encodeToByteArray()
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
