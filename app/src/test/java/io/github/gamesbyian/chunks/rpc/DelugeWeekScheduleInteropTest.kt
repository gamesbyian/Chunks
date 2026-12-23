package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.rpc.DelugeWeekSchedule.Mode
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** O037 on a real Deluge: its own Scheduler plugin is turned on, given a timetable that takes effect, and turned off. */
class DelugeWeekScheduleInteropTest {
    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_DELUGE_$name").orEmpty()

    @Test fun aReviewedTimetableTakesEffectOnTheRealDaemonAndIsRestored(): Unit = runBlocking {
        assumeTrue(env("URL").isNotBlank())
        val wire = DelugeReadOnlyRpc.HttpWire
        val endpoint = java.net.URI(env("URL"))
        var cookie: String? = null
        suspend fun raw(method: String, params: String = "[]"): JSONObject {
            val reply = wire.exchange(DelugeReadOnlyRpc.Request(endpoint,
                """{"method":"$method","params":$params,"id":1}""".toByteArray(), cookie))
            if (cookie == null) cookie = reply.header("Set-Cookie").first().substringBefore(';')
            return JSONObject(reply.body)
        }
        raw("auth.login", """["${env("PASS")}"]""")
        val host = raw("web.get_hosts").getJSONArray("result").getJSONArray(0).getString(0)
        val client = DelugeClient(RemoteCredentials(env("URL"), "", env("PASS")), host)
        val editor = DelugeScheduleEditor(client)
        val first = editor.read()
        assumeTrue("This Deluge has the Scheduler plugin, off", first != null && !first.on)

        suspend fun change(from: DelugeWeekSchedule, field: DelugeScheduleField, target: DelugeScheduleTarget): DelugeWeekSchedule {
            val outcome = editor.apply(from, field, target)
            assertTrue("$field $outcome", outcome is SettingEditOutcome.Verified)
            return (outcome as SettingEditOutcome.Verified).observed
        }
        suspend fun paused() = raw("core.is_session_paused").getBoolean("result")
        val on = change(requireNotNull(first), DelugeScheduleField.PLUGIN, DelugeScheduleTarget.Plugin(true))
        try {
            val original = requireNotNull(on.hours)
            assertEquals(false, paused())
            val stopped = change(on, DelugeScheduleField.HOURS, DelugeScheduleTarget.Hours(
                requireNotNull(on.with((1..7).toSet(), 0, 24, Mode.STOPPED))))
            assertEquals(Mode.STOPPED, editor.now())
            assertTrue("a stopped hour pauses the session", paused())
            val slow = change(change(stopped, DelugeScheduleField.HOURS, DelugeScheduleTarget.Hours(
                requireNotNull(stopped.with((1..7).toSet(), 0, 24, Mode.SLOW)))), DelugeScheduleField.SLOW_DOWN, DelugeScheduleTarget.Limit(64))
            assertEquals(Mode.SLOW, editor.now())
            assertEquals(false, paused())
            assertEquals(64.0, slow.slow?.down)
            val open = change(slow, DelugeScheduleField.SLOW_DOWN, DelugeScheduleTarget.Limit(null))
            assertNull(open.slow?.down)
            // Another person's change is never overwritten by an earlier review.
            assertTrue(editor.apply(slow, DelugeScheduleField.SLOW_UP, DelugeScheduleTarget.Limit(9)) is SettingEditOutcome.ChangedSinceReview)
            assertEquals(original, change(open, DelugeScheduleField.HOURS, DelugeScheduleTarget.Hours(original)).hours)
        } finally {
            raw("scheduler.set_config", """[{"button_state":${DelugeWeekSchedule.wire(List(24) { List(7) { Mode.NORMAL } })}}]""")
            editor.apply(requireNotNull(editor.read()), DelugeScheduleField.PLUGIN, DelugeScheduleTarget.Plugin(false))
        }
        assertEquals(DelugeWeekSchedule(null, null), editor.read())
        assertEquals(false, paused())
        println("CHUNKS_DELUGE_SCHEDULE: timetable_effect=verified stale_review=refused plugin_restored=true")
    }
}
