package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SavedRemoteProfilesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val edits = RemoteCredentialActionQueue()
    private val legacy = context.getSharedPreferences(RememberedRemoteLogin.PREFS, Context.MODE_PRIVATE)
    private val protocols = context.getSharedPreferences(RememberedRemoteProtocolProfiles.PREFS, Context.MODE_PRIVATE)

    @Test fun unreadableBytesRemainAvailableForExplicitForgetWithoutSupplyingCredentials() = runBlocking {
        assertTrue(legacy.edit().putString("ciphertext", "damaged legacy").commit())
        assertTrue(protocols.edit().putString("roster", "damaged roster").commit())
        val saved = SavedRemoteProfiles.load(context, edits)

        assertTrue(saved.remembering.value)
        assertTrue(saved.hasSaved.value)
        assertNotNull(saved.notice.value)
        assertNull(saved.remembered.value)
        assertTrue(saved.protocols.value.isEmpty())
        assertEquals("damaged legacy", legacy.getString("ciphertext", null))
        assertEquals("damaged roster", protocols.getString("roster", null))

        var cleared = false
        saved.forgetAll(this) { cleared = it }
        assertFalse(saved.remembering.value)
        edits.awaitSettled()
        assertTrue(cleared)
        assertFalse(saved.hasSaved.value)
        assertFalse(legacy.contains("ciphertext"))
        assertFalse(protocols.contains("roster"))
    }

    @Test fun settlingOneClientKeepsOtherUnreadableSavedProfilesAvailableForForget() = runBlocking {
        assertTrue(protocols.edit().putString("roster", "damaged roster").commit())
        val saved = SavedRemoteProfiles.load(context, edits)
        val older = RemoteCredentialLock.beginConnection()
        RemoteCredentialLock.invalidate()

        val credentials = io.github.gamesbyian.chunks.rpc.RemoteCredentials("https://client.example/RPC2", "user", "secret")
        val result = requireNotNull(saved.settleVerifiedRTorrent(credentials, older, null,
            remember = true, editRevision = edits.snapshotRevision()) { true })
        assertFalse(result.persisted)
        assertTrue(saved.hasSaved.value)
        assertEquals("damaged roster", protocols.getString("roster", null))
        assertNull(saved.settleVerifiedRTorrent(credentials, older, null,
            remember = true, editRevision = edits.snapshotRevision()) { false })
    }

    @Test fun startupHonorsDurableOptOutAndDisconnectWithoutOpeningLeftoverCredentials() {
        assertTrue(legacy.edit().putBoolean("remember_enabled", false)
            .putString("ciphertext", "old legacy").putBoolean("signed_out", true).commit())
        assertTrue(protocols.edit().putString("roster", "old roster").commit())

        val saved = SavedRemoteProfiles.load(context, edits)
        assertFalse(saved.remembering.value)
        assertTrue(saved.signedOut)
        assertFalse(saved.hasSaved.value)
        assertNull(saved.remembered.value)
        assertNull(saved.notice.value)
        assertEquals("old legacy", legacy.getString("ciphertext", null))
        assertEquals("old roster", protocols.getString("roster", null))
    }
}
