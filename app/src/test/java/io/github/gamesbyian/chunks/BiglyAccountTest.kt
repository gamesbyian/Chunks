package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.RemoteBackendIdentity
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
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
}
