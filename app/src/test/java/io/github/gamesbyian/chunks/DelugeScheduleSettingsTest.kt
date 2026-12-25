package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import io.github.gamesbyian.chunks.rpc.DelugeClient
import io.github.gamesbyian.chunks.rpc.DelugeReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.DelugeScheduleEditor
import io.github.gamesbyian.chunks.rpc.DelugeScheduleField
import io.github.gamesbyian.chunks.rpc.DelugeScheduleTarget
import io.github.gamesbyian.chunks.rpc.DelugeWeekSchedule
import io.github.gamesbyian.chunks.rpc.DelugeWeekSchedule.Mode
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O037: Deluge's Scheduler plugin through the real Deluge client, over replies recorded from Deluge 2.2.0. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h2400dp")
class DelugeScheduleSettingsTest {
    @get:Rule val rule = createComposeRule()

    private class Wire(var installed: Boolean = true, var on: Boolean = false) : DelugeReadOnlyRpc.Wire {
        val config = JSONObject("""{"low_down":-1.0,"low_up":-1.0,"low_active":8,"low_active_down":3,"low_active_up":5}""")
            .put("button_state", DelugeWeekSchedule.wire(List(24) { List(7) { Mode.NORMAL } }))
        val writes = mutableListOf<String>()
        var loseReply = false

        override suspend fun exchange(request: DelugeReadOnlyRpc.Request): DelugeReadOnlyRpc.Response {
            val rpc = JSONObject(request.body.toString(Charsets.UTF_8))
            val args = rpc.getJSONArray("params")
            fun reply(value: String, error: String = "null") = DelugeReadOnlyRpc.Response(200,
                """{"id":${rpc.getInt("id")},"error":$error,"result":$value}""", mapOf("Set-Cookie" to listOf("_session_id=disposable-week; Path=/")))
            val method = rpc.getString("method")
            if (method in setOf("core.enable_plugin", "core.disable_plugin", "scheduler.set_config")) writes += "$method $args"
            if (method.startsWith("scheduler.") && !on) return reply("null", """{"code":2,"message":"Unknown method"}""")
            return when (method) {
                "auth.login" -> reply("true")
                "web.get_hosts" -> reply("""[["week-host","127.0.0.1",58846,"localclient"]]""")
                "web.get_host_status" -> reply("""["week-host","Connected","2.2.0"]""")
                "daemon.get_method_list" -> reply(JSONArray(listOf("core.get_enabled_plugins", "core.get_available_plugins",
                    "core.enable_plugin", "core.disable_plugin")).toString())
                "core.get_available_plugins" -> reply(if (installed) """["Label","Scheduler"]""" else """["Label"]""")
                "core.get_enabled_plugins" -> reply(if (on) """["Scheduler"]""" else "[]")
                "core.enable_plugin" -> { on = true; reply("true") }
                "core.disable_plugin" -> { on = false; reply("true") }
                "scheduler.get_config" -> reply(config.toString())
                "scheduler.get_state" -> reply("\"Yellow\"")
                "scheduler.set_config" -> {
                    val change = args.getJSONObject(0)
                    change.keys().forEach { config.put(it, change.get(it)) }
                    if (loseReply) throw IOException("lost")
                    reply("null")
                }
                else -> error("Unexpected $method")
            }
        }
    }

    private fun client(wire: Wire) = DelugeClient(RemoteCredentials("https://week.test/json", "", "fixture"), "week-host", wire)

    @Test fun timetableEditsKeepOtherHoursAndRunPastMidnight() {
        val plain = DelugeWeekSchedule(List(24) { List(7) { Mode.NORMAL } }, null)
        val work = plain.copy(hours = plain.with((1..5).toSet(), 8, 18, Mode.SLOW))
        assertEquals(listOf("Monday–Friday · Slow 08:00–18:00", "Saturday, Sunday · Normal all day"), delugeScheduleLines(work.hours!!))
        val night = work.with(setOf(7), 22, 6, Mode.STOPPED)!!
        assertEquals(listOf("Monday · Stopped 00:00–06:00 · Slow 08:00–18:00", "Tuesday–Friday · Slow 08:00–18:00",
            "Saturday · Normal all day", "Sunday · Stopped 22:00–24:00"), delugeScheduleLines(night))
        assertEquals(listOf("Every day · Stopped all day"), delugeScheduleLines(plain.with((1..7).toSet(), 0, 24, Mode.STOPPED)!!))
        assertNull(plain.with(emptySet(), 1, 2, Mode.SLOW))
        assertNull(plain.with(setOf(1), 5, 5, Mode.SLOW))
        assertNull(plain.with(setOf(1), 24, 3, Mode.SLOW))
        assertEquals(night, DelugeWeekSchedule.grid(JSONArray(DelugeWeekSchedule.wire(night).toString())))
        assertNull("an unknown hour state is never guessed", DelugeWeekSchedule.grid(DelugeWeekSchedule.wire(night).also { it.getJSONArray(4).put(2, 3) }))
        assertNull(DelugeWeekSchedule.grid(JSONArray("[[0,0,0,0,0,0,0]]")))
    }

    @Test fun anAbsentPluginOffersNothingAndALostReplyIsNeverRepeated() = runBlocking {
        assertNull(client(Wire(installed = false)).weekSchedule())
        val wire = Wire(on = true)
        val editor = DelugeScheduleEditor(client(wire), 2, 0)
        val before = requireNotNull(editor.read())
        wire.loseReply = true
        assertTrue(editor.apply(before, DelugeScheduleField.SLOW_UP, DelugeScheduleTarget.Limit(20)) is SettingEditOutcome.Uncertain)
        assertEquals(1, wire.writes.size)
        wire.loseReply = false
        assertTrue("the earlier review is stale", editor.apply(before, DelugeScheduleField.SLOW_UP,
            DelugeScheduleTarget.Limit(30)) is SettingEditOutcome.ChangedSinceReview)
        assertTrue(editor.apply(before, DelugeScheduleField.SLOW_UP, DelugeScheduleTarget.Limit(0)) is SettingEditOutcome.Refused)
        assertEquals(1, wire.writes.size)
    }

    @Test fun turningItOnThenChoosingHoursWritesOnlyTheReviewedTimetable() {
        val wire = Wire()
        val editor = DelugeScheduleEditor(client(wire), 2, 0)
        rule.setContent {
            ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) { DelugeScheduleSettings("Studio", editor) { true } } }
        }
        fun await(text: String) = rule.waitUntil(10_000) {
            rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        await("The schedule is off")
        rule.onNodeWithText("Turn weekly schedule on").performScrollTo().performClick()
        assertTrue(wire.writes.isEmpty())
        rule.onNodeWithText("Apply schedule change").performScrollTo().performClick()
        await("Every day · Normal all day")
        rule.onNodeWithText("This hour · Slow", substring = true).assertExists()

        rule.onNodeWithText("Change scheduled hours").performScrollTo().performClick()
        rule.onNodeWithText("Review timetable").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("Stopped").performScrollTo().performClick()
        rule.onNodeWithText("From hour (0–23, client time)").performScrollTo().performTextInput("9")
        rule.onNodeWithText("To hour (1–24)").performScrollTo().performTextInput("17")
        rule.onNodeWithText("Review timetable").performScrollTo().performClick()
        rule.onNodeWithText("Stopped hours pause every transfer on this Deluge", substring = true).assertExists()
        assertEquals(1, wire.writes.size)
        rule.onNodeWithText("Apply schedule change").performScrollTo().performClick()
        await("the client now reports the new weekly schedule")
        await("Monday–Friday · Stopped 09:00–17:00")
        assertEquals(2, wire.writes.size)
        assertEquals(setOf("button_state"), JSONArray(wire.writes.last().substringAfter(' ')).getJSONObject(0).keys().asSequence().toSet())
    }
}
