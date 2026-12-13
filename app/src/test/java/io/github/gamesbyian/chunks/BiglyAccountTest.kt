package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.RemoteBackendIdentity
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.RemoteProtocolReadOnlyClient
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.BiglyBtRpc
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BiglyAccountTest {
    private val kind = RemoteBackendKind.BIGLYBT
    private val endpoint = RemoteProtocolConnect.normalizeEndpoint(kind, "https://box.example:9091")
    private val credentials = RemoteCredentials(endpoint, "user", "fixture-secret")

    @Test fun inventoryDoesNotAuthorizeCatalogOrWritesOnACompatibleEndpoint() {
        assertEquals("https://box.example:9091/transmission/rpc", endpoint)
        val account = BiglyAccount(credentials, "Box")
        assertFalse(account.toString().contains(credentials.password))
        assertNotEquals(account.id, RemoteBackendIdentity.of(
            RemoteBackendKind.TRANSMISSION, endpoint, credentials.username).value)
        val profile = RememberedRemoteProtocolProfiles.Profile(account.id, kind, "Box", credentials, null, 123L)
        assertEquals(account.id, BiglyAccount(credentials, "Box", saved = profile).id)
        assertTrue(RemoteProtocolCombinedProfiles.saved(listOf(profile)).isEmpty())
        assertNotNull(CombinedReadOnlyProtocolAdmission.accountPrivacyScope(kind, account.id))
        assertNull(CombinedReadOnlyProtocolAdmission.privacyScope(kind, account.id, 0))
        for (other in listOf(
            credentials.copy(username = "other"), credentials.copy(password = "different"),
            credentials.copy(endpoint = "https://other.example/transmission/rpc")
        )) assertThrows(IllegalArgumentException::class.java) {
            BiglyAccount(other, "Box", saved = profile)
        }
        assertThrows(IllegalArgumentException::class.java) { BiglyAccount(credentials.copy(username = ""), "Box") }
        assertThrows(IllegalArgumentException::class.java) {
            BiglyAccount(credentials, "Box", saved = profile.copy(backend = RemoteBackendKind.TRANSMISSION))
        }
    }

    @Test fun corroboratedCatalogIsSessionOnlyAndWithholdsPartialSelectionProgress() = runBlocking {
        val hash = "ab".repeat(20)
        val row = BiglyBtRpc.Job(hash, 10, "Fixture", "/folder", 0, true,
            100L, 50L, 25L, 0L, 0L, catalogIdentity = TorrentIdentity(hash, null),
            registeredAt = 123L, hasError = false)
        val config = RemoteProtocolReadOnlyClient.Configuration(kind, credentials)
        fun client(job: BiglyBtRpc.Job) = RemoteProtocolReadOnlyClient({
            RemoteProtocolReadOnlyClient.ProtocolResponse.Bigly(
                BiglyBtRpc.Snapshot("4.2.0.0", "1.3.3", listOf(job)))
        }, { 123456L })
        val reader = client(row)
        val profile = RemoteProtocolCombinedProfiles.transient(config, reader.inspect(config), "Box", reader)
        assertNull(profile.operations)
        assertNull(profile.addOperations)
        val snapshot = CombinedReadOnlyProtocolAdmission.accept(profile, profile.inspect(), 123456L)
        val transfer = snapshot.transfers.single()
        assertEquals(hash, transfer.key.infoHash)
        assertEquals(123000L, transfer.addedAtEpochMillis)
        assertNull(transfer.progressPpm)
        assertNull(transfer.completedPayloadBytes)
        assertEquals(250000, client(row.copy(selectedBytes = 100L)).inspect(config)
            .snapshot.transfers.single().progressPpm)
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { client(row.copy(catalogIdentity = null)).inspect(config) }
        }
        Unit
    }
}
