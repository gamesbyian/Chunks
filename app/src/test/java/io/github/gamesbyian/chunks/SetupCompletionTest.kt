package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class SetupCompletionTest {
    @get:Rule val rule = createComposeRule()
    private val context: Context = RuntimeEnvironment.getApplication()
    private val studio = PortableSetup.Entry(RemoteBackendKind.QBITTORRENT, "Studio", "https://studio.example/qbittorrent/")
    private val aria = PortableSetup.Entry(RemoteBackendKind.ARIA2, "Aria", "https://aria.example/jsonrpc")

    @Before fun empty() { SetupCompletion.forget(); SetupCompletion.clear(context) }

    private fun file(help: String?, clients: String = """{"client":"qbittorrent","label":"Studio","address":"https://studio.example/qbittorrent/"},
        {"client":"aria2","label":"Aria","address":"https://aria.example/jsonrpc"}""") =
        PortableSettingsFile.parse("""{"format":"chunks-settings-file","version":1,"parts":{"clients":{"format":"chunks-setup","version":1,"profiles":[$clients]}
            ${if (help == null) "" else ",\"signInHelp\":[$help]"}}}""")
    private fun help(text: String = "Your host's panel shows it.", client: String = "qbittorrent", name: String = "Studio", field: String = "password", more: String = "") =
        """{"client":"$client","name":"$name","field":"$field","text":"$text"$more}"""

    @Test fun adviceIsOptionalAndAlwaysAboutAClientAndFieldThatChunksKnows() {
        assertEquals(emptyList<SetupGuidance>(), file(null)!!.guidance)
        val read = file(help(more = ""","source":"https://docs.example/web-ui","appliesTo":"qBittorrent 5"""") + "," + help(client = "aria2", name = "Aria", field = "rpcSecret"))!!
        assertEquals(listOf(SignInField.PASSWORD, SignInField.RPC_SECRET), read.guidance.map { it.field })
        assertTrue(read.guidance[0].about(studio)); assertFalse(read.guidance[0].about(aria))
        for (bad in listOf(help() + "," + help(), help(name = "Attic"), help(client = "deluge"), help(field = "token"), help(field = "rpcSecret"),
            help(text = " "), help(text = "x".repeat(401)), help(text = "password: hunter2"), help(text = "It is 8f3kd93jf02kd93jf02kd93jf"),
            help(text = "a\\u202Eb"), help(more = ",\"value\":\"x\""), help(more = ",\"source\":\"http://docs.example/\""),
            help(more = ",\"source\":\"https://user:pw@docs.example/\""), help(more = ",\"source\":\"https://docs.example/?key=1\""), "5"))
            assertNull(bad, file(bad))
        assertNull("advice needs its clients", PortableSettingsFile.parse("""{"format":"chunks-settings-file","version":1,"parts":{"signInHelp":[${help()}]}}"""))
    }

    @Test fun theListSurvivesARestartWithoutAnythingTyped() {
        val advice = file(help())!!.guidance
        assertTrue(SetupCompletion.add(context, listOf(studio, aria), advice))
        SetupCompletion.finish(context, aria)
        SetupCompletion.forget(); SetupCompletion.load(context)
        assertEquals(listOf(studio to false, aria to true), SetupCompletion.items.map { it.entry to it.done })
        assertEquals(advice, SetupCompletion.items[0].guidance)
        assertEquals(1, SetupCompletion.waiting)
        SetupCompletion.remove(context, studio)
        assertEquals(listOf(aria), SetupCompletion.items.map { it.entry })
    }

    @Test fun eachClientIsCheckedOnlyOnRequestAndFailsAlone() {
        SetupCompletion.add(context, listOf(studio, aria), file(help())!!.guidance)
        val sent = mutableListOf<List<String>>()
        val signIn = object : SetupSignIn {
            override suspend fun verify(entry: PortableSetup.Entry, username: String, secret: String, daemon: String): SetupSignIn.Result {
                sent += listOf(entry.address, username, secret)
                return if (entry == aria) SetupSignIn.Result.Failed("The client refused this login.") else SetupSignIn.Result.Saved(null)
            }
            override suspend fun reuse(entry: PortableSetup.Entry, savedId: String): SetupSignIn.Result {
                sent += listOf("reuse", savedId); return SetupSignIn.Result.Saved("Old aria")
            }
        }
        rule.setContent { ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            SetupCompletionScreen(signIn, true, listOf(SavedClientName("saved-id", RemoteBackendKind.ARIA2, "Old aria", aria.address)), { _, _ -> }) {}
        } } }
        fun tag(tag: String) = rule.onNodeWithTag("setup.completion.$tag").performScrollTo()
        rule.onNodeWithText("The file suggests, for Password: Your host's panel shows it.").assertExists()
        rule.onAllNodesWithText("Username", substring = true).fetchSemanticsNodes().let { assertEquals("aria2 has no user name", 1, it.size) }
        tag("Studio.check").assertIsNotEnabled()
        tag("Studio.username").performTextInput("me")
        tag("Studio.secret").performTextInput("s3cret")
        tag("Aria.secret").performTextInput("other")
        rule.runOnIdle { assertTrue("typing sends nothing", sent.isEmpty()) }
        assertNotNull(tag("Studio.secret").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Password))
        tag("all").assertIsEnabled().performClick()
        rule.waitUntil(5_000) { sent.size == 2 }
        rule.waitForIdle()
        assertEquals(listOf(listOf(studio.address, "me", "s3cret"), listOf(aria.address, "", "other")), sent)
        rule.onNodeWithText("Ready").assertExists()
        rule.onNodeWithText("The client refused this login.").assertExists()
        assertEquals(listOf(true, false), SetupCompletion.items.map { it.done })
        tag("Aria.reuse").performClick()
        rule.waitUntil(5_000) { SetupCompletion.waiting == 0 }
        assertEquals(listOf("reuse", "saved-id"), sent.last())
        rule.onNodeWithText("Ready. This account was already saved as Old aria.").assertExists()
        assertFalse("nothing typed is kept", context.getSharedPreferences("setup-completion", 0).all.toString().let { "s3cret" in it || "other" in it })
        tag("later").performClick()
        assertTrue(SetupCompletion.items.isEmpty())
    }
}
