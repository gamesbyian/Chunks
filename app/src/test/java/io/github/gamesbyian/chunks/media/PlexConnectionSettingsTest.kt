package io.github.gamesbyian.chunks.media

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.SealingKeys
import java.io.IOException
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlexConnectionSettingsTest {
    private class TestKey : SealingKeys {
        var failErase = false
        var key: SecretKey? = null
        override fun encryptionKey() = key ?: KeyGenerator.getInstance("AES").apply { init(256) }
            .generateKey().also { key = it }
        override fun decryptionKey() = key
        override fun erase() {
            if (failErase) throw IOException("Key still present")
            key = null
        }
    }

    private val preferences = ApplicationProvider.getApplicationContext<Context>()
        .getSharedPreferences("test-plex-sign-in", Context.MODE_PRIVATE)
    private val keys = mutableMapOf<UUID, TestKey>()
    private val token = "private-plex-token"
    private val server = PlexLibraryScan.Snapshot("https://plex-test.example", "verified-plex-machine", emptyList())
    private fun store() = PlexConnectionSettings(preferences) { id -> keys.getOrPut(id) { TestKey() } }

    @Test fun savedCredentialsAreSealedAndCanOnlyBeOpenedForTheExactReviewedConnection() {
        val one = store()
        assertFalse(one.remember(server, token) { false })
        assertEquals(PlexConnectionSettings.Status.EMPTY, one.review().status)
        assertTrue(one.remember(server, token) { true })
        assertFalse(one.remember(server.copy(serverId = "other-machine"), "other-token") { true })
        val packed = requireNotNull(preferences.getString(PlexConnectionSettings.RECORD, null))
        assertFalse(packed.contains(token))
        assertFalse(packed.contains(server.endpoint))
        assertFalse(packed.contains(server.serverId))
        val reopened = store()
        val selected = reopened.review()
        assertNull(reopened.open(selected.copy(id = UUID.randomUUID())))
        val signIn = requireNotNull(reopened.open(selected))
        assertEquals(server.endpoint, signIn.endpoint)
        assertEquals(server.serverId, signIn.serverId)
        assertEquals(token, signIn.token)
        assertTrue(signIn.current())
        assertFalse(signIn.toString().contains(token))
    }

    @Test fun failedKeyErasureRevokesTheOpenLeaseAndPersistsACredentialFreeHold() {
        val first = store()
        assertTrue(first.remember(server, token) { true })
        val saved = first.review()
        val id = requireNotNull(saved.id)
        val signIn = requireNotNull(first.open(saved))
        keys.getValue(id).failErase = true
        assertFalse(first.forget(saved))
        assertFalse(signIn.current())
        assertEquals("$id:", preferences.getString(PlexConnectionSettings.RECORD, null))
        assertTrue(keys.getValue(id).key != null)

        val reopened = store()
        val held = reopened.review()
        assertEquals(PlexConnectionSettings.Status.HELD, held.status)
        assertNull(reopened.open(saved))
        assertFalse(reopened.remember(server, token) { true })
        keys.getValue(id).failErase = false
        assertTrue(reopened.forget(held))
        assertNull(keys.getValue(id).key)
        assertEquals(PlexConnectionSettings.Status.EMPTY, store().review().status)
    }
}
