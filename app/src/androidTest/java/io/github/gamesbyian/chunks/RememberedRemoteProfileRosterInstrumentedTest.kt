package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RememberedRemoteProfileRosterInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val alice = RemoteCredentials("https://seedbox.invalid/rpc2",
        "Alice", "passphrase-one-only-in-encrypted-payload")
    private val bob = RemoteCredentials("https://seedbox.invalid/rpc2",
        "alice", "other-password-different-case")
    private val other = RemoteCredentials("https://other.invalid/rpc2",
        "Alice", "other-host-secret")
    private var originalPreference = true
    @Before fun enableRememberingForTest() {
        val login = RememberedRemoteLogin(context)
        originalPreference = login.rememberingEnabled()
        assertTrue(login.setRememberingEnabled(true))
    }
    @After fun restoreRemembering() {
        RememberedRemoteProfileRoster(context).clearAll()
        RememberedRemoteLogin(context).setRememberingEnabled(originalPreference)
    }

    @Test fun encryptedProfilesSurviveReopenWithoutPlaintextPrefsOrAccountCollision() {
        val vault = RememberedRemoteProfileRoster(context)
        vault.clearAll()
        try {
            assertTrue(vault.saveVerified(alice))
            assertTrue(vault.saveVerified(bob))
            assertTrue(vault.saveVerified(other))
            val loaded = RememberedRemoteProfileRoster(context).list()
            assertEquals(3, loaded.size)
            assertEquals(3, loaded.map { it.id }.toSet().size)
            assertEquals(other.password, loaded[0].credentials.password)
            assertEquals(bob.password, loaded[1].credentials.password)
            assertEquals(alice.password, loaded[2].credentials.password)
            val prefs = context.getSharedPreferences(
                "chunks_remote_profiles_encrypted_v1", Context.MODE_PRIVATE)
            val serialized = prefs.all.entries.joinToString("|") { it.key + "=" + it.value }
            assertFalse(serialized.contains("passphrase-one"))
            assertFalse(serialized.contains("seedbox.invalid"))
            assertFalse(serialized.contains("Alice"))
            assertTrue(vault.forget(loaded[1].id))
            assertEquals(2, RememberedRemoteProfileRoster(context).list().size)
            assertTrue(vault.saveVerified(alice.copy(password = "rotated-password")))
            assertEquals(2, vault.list().size)
            assertEquals("rotated-password", vault.list().first().credentials.password)
        } finally { vault.clearAll() }
    }

    @Test fun friendlyNameRemainsEncryptedAndSurvivesAccountReconnect() {
        val vault = RememberedRemoteProfileRoster(context)
        vault.clearAll()
        try {
            assertTrue(vault.saveVerified(alice, verifiedAt = 5_000L))
            val initial = vault.list().single()
            assertTrue(vault.rename(initial.id, "Wood"))
            val renamed = RememberedRemoteProfileRoster(context).list().single()
            assertEquals("Wood", renamed.label)
            assertEquals(initial.id, renamed.id)
            assertEquals(initial.credentials, renamed.credentials)
            assertEquals(5_000L, renamed.lastVerifiedAt)
            assertTrue(vault.saveVerified(alice.copy(password = "new-secret"), verifiedAt = 6_000L))
            assertEquals("Wood", vault.list().single().label)
            assertEquals("new-secret", vault.list().single().credentials.password)
            assertFalse(vault.rename(initial.id, " "))
            assertFalse(vault.rename(initial.id, "x".repeat(101)))
            assertFalse(vault.rename("0".repeat(64), "Wrong account"))
            assertEquals("Wood", vault.list().single().label)
            val encrypted = context.getSharedPreferences("chunks_remote_profiles_encrypted_v1",
                Context.MODE_PRIVATE).getString("roster", "").orEmpty()
            assertFalse(encrypted.contains("Wood"))
        } finally { vault.clearAll() }
    }

    @Test fun savedProfileOwnerRenamesAndForgetsOnlyTheReviewedAccount() = runBlocking {
        val roster = RememberedRemoteProfileRoster(context)
        assertTrue(roster.clearAll())
        assertTrue(roster.saveVerified(alice))
        assertTrue(roster.saveVerified(bob))
        val edits = RemoteCredentialActionQueue()
        val owner = SavedRemoteProfiles.load(context, edits)
        val selected = owner.rTorrent.value.single { it.credentials == alice }

        assertTrue(owner.renameRTorrent(selected.id, "Studio"))
        assertFalse(owner.renameRTorrent("0".repeat(64), "Unknown"))
        assertEquals("Studio", owner.rTorrent.value.single { it.id == selected.id }.label)
        var removalConfirmed = false
        owner.forgetRTorrent(this, selected) { removalConfirmed = true }
        edits.awaitSettled()

        assertTrue(removalConfirmed)
        assertTrue(owner.hasSaved.value)
        assertEquals(listOf(bob), owner.rTorrent.value.map { it.credentials })
        assertEquals(listOf(bob), roster.list().map { it.credentials })
    }

    @Test fun initialNamesFollowOnlyTheCurrentVerifiedAccountAndAllowDuplicates() {
        val login = RememberedRemoteLogin(context)
        val roster = RememberedRemoteProfileRoster(context)
        assertTrue(roster.clearAll())
        val firstTicket = RemoteCredentialLock.beginConnection()
        assertTrue(RemoteCredentialLock.saveVerifiedPairIfCurrent(
            login, roster, alice, firstTicket, "  Studio  "))
        val secondTicket = RemoteCredentialLock.beginConnection()
        assertTrue(RemoteCredentialLock.saveVerifiedPairIfCurrent(
            login, roster, bob, secondTicket, "Studio"))
        // A late cancelled/auth-failed attempt has no authority to change the name or credentials.
        RemoteCredentialLock.invalidate()
        assertFalse(RemoteCredentialLock.saveVerifiedPairIfCurrent(
            login, roster, alice.copy(password = "stale"), firstTicket, "Wrong"))
        val reopened = RememberedRemoteProfileRoster(context).list()
        assertEquals(2, reopened.size)
        assertEquals(setOf("Studio"), reopened.map { it.label }.toSet())
        assertEquals(2, reopened.map { it.id }.toSet().size)
        assertEquals(alice, reopened.single { it.credentials.username == alice.username }.credentials)
        val thirdTicket = RemoteCredentialLock.beginConnection()
        assertTrue(RemoteCredentialLock.saveVerifiedPairIfCurrent(
            login, roster, other, thirdTicket, "   "))
        assertEquals("Alice @ other.invalid", RememberedRemoteProfileRoster(context).list().first().label)
        assertEquals(3, roster.list().size)
    }

    @Test fun twoInstancesOfOneAccountShowDistinctAddressesAndVerifiedTimes() {
        val vault = RememberedRemoteProfileRoster(context)
        vault.clearAll()
        try {
            val first = RemoteCredentials("https://box.invalid/rutorrent/plugins/httprpc/action.php", "ian", "a")
            val second = RemoteCredentials("https://box.invalid:8443/rutorrent2/plugins/httprpc/action.php", "ian", "b")
            assertTrue(vault.saveVerified(first, verifiedAt = 1_000L))
            assertTrue(vault.saveVerified(second, verifiedAt = 2_000L))
            val loaded = RememberedRemoteProfileRoster(context).list()
            assertEquals(loaded[0].label, loaded[1].label)
            assertEquals("box.invalid:8443/rutorrent2/plugins/httprpc/action.php", loaded[0].address)
            assertEquals("box.invalid/rutorrent/plugins/httprpc/action.php", loaded[1].address)
            assertEquals(listOf(2_000L, 1_000L), loaded.map { it.lastVerifiedAt })
        } finally { vault.clearAll() }
    }

    @Test fun recordsSavedBeforeVerifiedTimesStillLoad() {
        val vault = RememberedRemoteProfileRoster(context)
        vault.clearAll()
        try {
            val id = java.security.MessageDigest.getInstance("SHA-256")
                .digest((alice.endpoint + "\u0000" + alice.username).toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            assertTrue(vault.writeRows(org.json.JSONArray().put(org.json.JSONArray()
                .put(id).put("Alice @ seedbox.invalid").put(alice.endpoint).put(alice.username).put(alice.password))))
            val loaded = RememberedRemoteProfileRoster(context).list().single()
            assertEquals(alice.password, loaded.credentials.password)
            assertNull(loaded.lastVerifiedAt)
        } finally { vault.clearAll() }
    }

    @Test fun corruptedCiphertextFailsClosedAndNeverFallsBackToPlaintext() {
        val vault = RememberedRemoteProfileRoster(context)
        vault.clearAll()
        try {
            assertTrue(vault.saveVerified(alice))
            val prefs = context.getSharedPreferences(
                "chunks_remote_profiles_encrypted_v1", Context.MODE_PRIVATE)
            assertTrue(prefs.edit().putString("roster", "corrupted-garbage").commit())
            assertTrue(RememberedRemoteProfileRoster(context).list().isEmpty())
            // Unreadable encrypted bytes may become recoverable after a key
            // outage or an explicit repair. A read must never erase them.
            assertEquals("corrupted-garbage", prefs.getString("roster", null))
            assertFalse(RememberedRemoteProfileRoster(context).saveVerified(bob))
            assertEquals("corrupted-garbage", prefs.getString("roster", null))
            assertTrue(vault.clearAll())
            assertFalse(prefs.contains("roster"))
        } finally { vault.clearAll() }
    }

    @Test fun durableOptOutBlocksRosterReadsAndWritesAcrossRestart() {
        val roster = RememberedRemoteProfileRoster(context)
        roster.clearAll()
        assertTrue(roster.saveVerified(alice))
        val login = RememberedRemoteLogin(context)
        assertTrue(login.setRememberingEnabled(false))
        assertTrue(RememberedRemoteProfileRoster(context).list().isEmpty())
        assertFalse(roster.saveVerified(bob))
        assertTrue(roster.clearAll())
        assertTrue(login.setRememberingEnabled(true))
        assertTrue(roster.list().isEmpty())
    }

    @Test fun rosterCapsEntriesAndOptOutClearsAllCredentials() {
        val vault = RememberedRemoteProfileRoster(context)
        vault.clearAll()
        try {
            repeat(RememberedRemoteProfileRoster.MAX_PROFILES) { n ->
                assertTrue(vault.saveVerified(RemoteCredentials(
                    "https://host$n.invalid/RPC2", "user", "pass$n")))
            }
            assertEquals(12, vault.list().size)
            assertFalse(vault.saveVerified(RemoteCredentials(
                "https://extra.invalid/RPC2", "user", "extra")))
            assertEquals(12, vault.list().size)
            assertTrue(vault.clearAll())
            assertTrue(vault.list().isEmpty())
        } finally { vault.clearAll() }
    }
}
