package io.github.gamesbyian.chunks.rpc

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TransmissionAdmissionTest {
    private val client = TransmissionClient(RemoteCredentials("http://127.0.0.1:19091/transmission/rpc", "user", "fixture"))
    private val generation = Any()
    private val first = "a".repeat(40)
    private val target = "b".repeat(40)
    private val limits = NativeQueue(null, NativeQueue.Limit(true, 1), NativeQueue.Limit(false, 4), null)

    private fun row(hash: String, index: Int, status: Int, stalled: Boolean) =
        JSONObject().put("hashString", hash).put("id", index + 1).put("name", "job-$index")
            .put("queuePosition", index).put("status", status).put("addedDate", 1700000000)
            .put("totalSize", 16384).put("sizeWhenDone", 16384).put("leftUntilDone", 16384)
            .put("metadataPercentComplete", 1).put("error", 0).put("isStalled", stalled)
            .put("downloadDir", "/fixture").put("rateDownload", 0).put("rateUpload", 0)

    private fun plan(active: JSONObject = row(first, 0, 4, false),
        last: JSONObject = row(target, 1, 0, true), session: Any = generation, minutes: Long = 30) =
        requireNotNull(RemoteAdmission.transmission(client, session, target, limits,
            JSONArray().put(active).put(last), false, minutes))

    @Test fun version415CannotAuthorizeRemovalOrSurviveVersionChange() {
        val version = "4.1.5 (004527f8d1)"
        assertTrue(version in TransmissionClient.admissionVersions)
        fun read(build: String, other: JSONObject = row(first, 0, 4, false)) = requireNotNull(
            RemoteAdmission.transmission(client, generation, target, limits,
                JSONArray().put(other).put(row(target, 1, 0, true)), false, 30, build))
        val review = read(version)
        assertTrue(review.canWait && review.canForce && review.stopOnly)
        assertTrue(review.permits(RemoteAdmission.Mode.MAKE_ROOM, setOf(first)))
        assertFalse(review.permits(RemoteAdmission.Mode.MAKE_ROOM, setOf(first), setOf(first)))
        assertFalse(review.matches(read("4.1.1 (56442e2929)"), emptySet()))
        assertFalse(read(version, row(first, 0, 6, false).put("leftUntilDone", 0)
            .put("haveValid", 16384).put("haveUnchecked", 0)).ready)
    }

    @Test fun stoppedAndWaitingJobsDoNotOccupyStalledSlots() {
        val review = plan()
        assertTrue(review.canWait && review.canForce)
        assertTrue(review.matches(plan(last = row(target, 1, 3, true)), emptySet(), RemoteAdmission.Mode.WAIT))
        assertFalse(review.matches(plan(last = row(target, 1, 4, false)), emptySet(), RemoteAdmission.Mode.WAIT))
        assertThrows(IllegalArgumentException::class.java) { plan(active = row(first, 0, 4, true)) }
        assertThrows(IllegalArgumentException::class.java) { plan(active = row(first, 0, 4, false).apply { remove("isStalled") }) }
    }

    @Test fun refusalOnReplacementAccountRegistrationStallPolicyOrCompetingWaiter() {
        val review = plan()
        assertFalse(review.matches(plan(session = Any()), emptySet()))
        assertFalse(review.matches(plan(minutes = 15), emptySet()))
        assertFalse(review.matches(plan(active = row(first, 0, 4, false).put("id", 19)), emptySet()))
        assertFalse(review.matches(plan(last = row(target, 1, 0, true).put("addedDate", 1700000001)), emptySet()))
        assertFalse(plan(active = row(first, 0, 3, true)).ready)
        assertFalse(review.permits(RemoteAdmission.Mode.MAKE_ROOM, setOf(target)))
        assertFalse(review.permits(RemoteAdmission.Mode.MAKE_ROOM, setOf(first), setOf(target)))
    }

    @Test fun fullSeedQueueRequiresVerifiedBytesAndAnActualSeedVacancy() {
        val seed = "c".repeat(40)
        val both = NativeQueue(null, NativeQueue.Limit(true, 1), NativeQueue.Limit(true, 1), null)
        fun complete(hash: String, index: Int, state: Int) = row(hash, index, state, false)
            .put("leftUntilDone", 0).put("haveValid", 16384).put("haveUnchecked", 0)
        fun mixed(last: JSONObject, active: JSONObject = complete(seed, 1, 6), pressure: Boolean = true) =
            requireNotNull(RemoteAdmission.transmission(client, generation, target, both,
                JSONArray().put(row(first, 0, 4, false)).put(active).put(last), pressure, 30))
        val restricted = requireNotNull(RemoteAdmission.transmission(client, generation, target, both,
            JSONArray().put(row(first, 0, 4, false)).put(complete(seed, 1, 6)).put(complete(target, 2, 0)),
            true, 30, "4.1.5 (004527f8d1)"))
        assertTrue(restricted.canWait && restricted.canForce)
        assertTrue(restricted.permits(RemoteAdmission.Mode.MAKE_ROOM, setOf(seed)))
        assertFalse(restricted.permits(RemoteAdmission.Mode.MAKE_ROOM, setOf(first)))
        assertFalse(restricted.permits(RemoteAdmission.Mode.MAKE_ROOM, setOf(seed), setOf(seed)))
        val review = mixed(complete(target, 2, 0))
        assertTrue(review.canWait && review.canForce && review.target.seed)
        assertEquals(1, review.seeds)
        assertEquals(1, review.downloads)
        assertFalse(review.permits(RemoteAdmission.Mode.MAKE_ROOM, setOf(first)))
        assertTrue(review.permits(RemoteAdmission.Mode.MAKE_ROOM, setOf(first, seed), setOf(seed)))
        assertTrue(review.matches(mixed(complete(target, 2, 5), pressure = false), emptySet(), RemoteAdmission.Mode.WAIT))
        assertFalse(review.matches(mixed(row(target, 2, 0, false)), emptySet()))
        assertThrows(IllegalArgumentException::class.java) { mixed(complete(target, 2, 0).put("haveUnchecked", 1)) }
        assertThrows(IllegalArgumentException::class.java) { mixed(complete(target, 2, 0).put("haveValid", 0)) }
        assertThrows(java.io.IOException::class.java) { mixed(complete(target, 2, 0), complete(seed, 1, 4), pressure = false) }
    }
}
