package io.github.gamesbyian.chunks.seeding

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.seeding.SeedingController.Assignment
import java.math.BigDecimal
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Real SharedPreferences serialization is part of the at-most-once stop boundary. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PreferencesAssignmentStoreTest {
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val prefs get() = context.getSharedPreferences("chunks_seeding_assignments", 0)

    @Before fun clean() {
        assertTrue(prefs.edit().clear().commit())
    }

    @Test fun sameLocatorNeverTransfersPolicyAndOldUncertainPauseVetoesAutomaticChanges() {
        val v1 = "a".repeat(40)
        val digest = "b".repeat(64)
        val suffix = digest.take(40) + "c".repeat(24)
        val hybrid = "1:$v1:$digest"
        val other = "1:$v1:$suffix"
        val legacy = Assignment(SeedingPolicy(), SeedingResolution.Source.RULE, "old", stopAttemptedReason = "time")
        val local = PreferencesAssignmentStore(context)
        assertTrue(local.put(v1, legacy))
        val original = prefs.getString("a:$v1", null)
        assertNull(local.get(hybrid)?.policy)
        assertNotNull(local.get(hybrid)?.note)
        assertFalse(local.put(hybrid, legacy))
        assertFalse(local.put(other, legacy))
        assertEquals(original, prefs.getString("a:$v1", null))
        assertEquals("time", PreferencesAssignmentStore(context).get(v1)?.stopAttemptedReason)
        assertTrue(local.put(digest, legacy))
        assertNull(local.get(suffix))
        assertNull(local.get(digest.take(40)))
        assertTrue(local.put(suffix, legacy.copy(ruleId = "separate")))
        assertEquals("old", PreferencesAssignmentStore(context).get(digest)?.ruleId)
        assertEquals("separate", PreferencesAssignmentStore(context).get(suffix)?.ruleId)
        assertTrue(prefs.edit().putInt("a:" + digest.take(40), 3).commit())
        assertNull(local.get(digest)?.policy)
        assertFalse(local.put(suffix, legacy))
        assertEquals(3, prefs.getInt("a:" + digest.take(40), 0))
    }

    @Test fun corruptEpochIsPreservedAndNeverReinitializedByAutomaticEnforcement() {
        // The same old preference file can be present with an unexpected
        // type after corruption or a mismatched prior app version. A new
        // epoch at startup could retroactively manage old transfers.
        assertTrue(prefs.edit().putString("epoch", "damaged").commit())
        val first = PreferencesAssignmentStore(context)
        assertNull(first.epoch())
        assertFalse("Corrupt epoch must not be overwritten", first.setEpoch(20_000L))
        assertEquals("damaged", prefs.getString("epoch", null))
        assertNull(PreferencesAssignmentStore(context).epoch())
    }

    @Test fun corruptEpochPreventsControllerFromEvenInspectingTransfers(): Unit = runBlocking {
        assertTrue(prefs.edit().putInt("epoch", 7).commit())
        var inspected = false
        val engine = object : SeedingController.EnginePort {
            override suspend fun transfers(): List<SeedingController.Facts> {
                inspected = true
                return listOf(SeedingController.Facts("a".repeat(40), 10L, emptyList(), false))
            }
            override suspend fun observe(infoHash: String): SeedingObservation? =
                error("No policy observation while activation is corrupted")
            override suspend fun uploadLimit(infoHash: String): Int? =
                error("No cap inspection while activation is corrupted")
            override suspend fun setUploadLimit(infoHash: String, bytesPerSecond: Long?): Boolean =
                error("No cap write while activation is corrupted")
            override suspend fun pause(infoHash: String): Boolean =
                error("No Pause while activation is corrupted")
        }
        SeedingController(engine, PreferencesAssignmentStore(context))
            .tick("local", emptyList(), SeedingPolicy(), 20_000L)
        assertFalse("An invalid epoch revokes all controller work", inspected)
        assertEquals(7, prefs.getInt("epoch", -1))
    }

    @Test fun absentEpochIsSavedOnceButCannotBeSilentlyRebased() {
        val store = PreferencesAssignmentStore(context)
        assertNull(store.epoch())
        assertTrue(store.setEpoch(1000L))
        assertEquals(1000L, store.epoch())
        assertFalse("Existing epoch is immutable", store.setEpoch(2000L))
        assertEquals(1000L, PreferencesAssignmentStore(context).epoch())
        assertFalse(store.setEpoch(-1L))
    }

    @Test fun pendingAttemptSurvivesStoreRecreationAndPreservesStopUncertainty() {
        val original = Assignment(
            SeedingPolicy(ratioGoal = BigDecimal("1.00")),
            SeedingResolution.Source.RULE, "ipt",
            reasons = listOf("Saved rule"),
            stopAttemptedReason = "Ratio reached the threshold.",
            note = "The engine did not confirm the pause."
        )
        assertTrue(PreferencesAssignmentStore(context).put("ABCD", original))
        val restored = PreferencesAssignmentStore(context).get("abcd")
        assertEquals(original, restored)
        assertTrue(prefs.getString("a:abcd", "").orEmpty().contains("stopAttempt"))
        assertNull(restored?.stoppedByRule)
    }

    @Test fun earlierAssignmentsWithoutStopAttemptMarkerKeepTheirMeaning() {
        val old = Assignment(SeedingPolicy(maxSeedSeconds = 1), SeedingResolution.Source.DEFAULT, null,
            stoppedByRule = "Time limit reached")
        assertTrue(PreferencesAssignmentStore(context).put("old", old))
        val raw = org.json.JSONObject(prefs.getString("a:old", null)!!)
        raw.remove("stopAttempt") // the deployed pre-journal schema
        assertTrue(prefs.edit().putString("a:old", raw.toString()).commit())
        val recovered = PreferencesAssignmentStore(context).get("old")
        assertEquals(old, recovered)
        assertNull(recovered?.stopAttemptedReason)
    }

    @Test fun occupiedUnreadableRecordCannotBecomeANewManagedTransfer() {
        val key = "a:broken"
        assertTrue(prefs.edit().putString(key, "{unreadable").commit())
        val restored = PreferencesAssignmentStore(context).get("broken")
        assertNotNull(restored)
        assertNull(restored?.policy)
        assertTrue(restored?.note.orEmpty().contains("left unchanged"))
        assertEquals("{unreadable", prefs.getString(key, null))
        assertNull("Only an absent record means no assignment",
            PreferencesAssignmentStore(context).get("new-transfer"))

        assertTrue(prefs.edit().putInt(key, 3).commit())
        assertNull(PreferencesAssignmentStore(context).get("broken")?.policy)
        assertEquals(3, prefs.getInt(key, 0))
    }

    @Test fun recordedTiesRoundTripAndOlderAssignmentsReadAsNoneKnown() {
        val store = PreferencesAssignmentStore(context)
        val hash = "b".repeat(40)
        assertTrue(store.put(hash, Assignment(SeedingPolicy(), SeedingResolution.Source.RULE, "r1",
            listOf("Tracker host matches Club"), conflicts = listOf("Club archive"))))
        assertEquals(listOf("Club archive"), PreferencesAssignmentStore(context).get(hash)?.conflicts)
        // A record written before ties were saved has no "conflicts" key.
        assertTrue(prefs.edit().putString("a:" + "c".repeat(40), "{\"policy\":null,\"source\":null,\"ruleId\":null," +
            "\"reasons\":[],\"stopped\":null,\"note\":null,\"stopAttempt\":null}").commit())
        val old = PreferencesAssignmentStore(context).get("c".repeat(40))
        assertNotNull(old)
        assertNull("an older record stays readable, not quarantined as unreadable", old!!.note)
        assertEquals(emptyList<String>(), old.conflicts)
    }

    @Test fun pendingCapSurvivesReopenAndRejectsStaleRuleAndMalformedMarker() {
        val key = "f".repeat(40)
        val old = Assignment(SeedingPolicy(uploadLimit = RateLimit.parse("24 KiB/s").getOrThrow()),
            SeedingResolution.Source.DEFAULT, null)
        val pending = old.copy(capPending = true)
        val store = PreferencesAssignmentStore(context)
        assertTrue(store.put(key, old))
        assertTrue(store.replace(key, old, pending))
        val fresh = PreferencesAssignmentStore(context)
        assertEquals(pending, fresh.get(key))
        assertFalse(fresh.replace(key, old, old))
        val raw = org.json.JSONObject(prefs.getString("a:$key", null)!!)
        assertTrue(prefs.edit().putString("a:$key", raw.put("capPending", "false").toString()).commit())
        assertNull(store.get(key)?.policy)
        raw.remove("capPending")
        raw.put("note", "The client did not confirm the upload limit.")
        assertTrue(prefs.edit().putString("a:$key", raw.toString()).commit())
        assertTrue(store.get(key)!!.capPending)
    }
}
