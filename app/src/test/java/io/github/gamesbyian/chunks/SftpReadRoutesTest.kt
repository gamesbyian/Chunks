package io.github.gamesbyian.chunks

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.storage.SftpReadPlace
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h2400dp")
class SftpReadRoutesTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val pin = "SHA256:" + "Ab+/".repeat(10) + "abc"
    private val place = requireNotNull(SftpReadPlace.of("box.example:2222", "me", pin, "/home/me/my files/100% #1?"))
    private val route = SftpReadRoutes.encode(place)

    @After fun forget() = SftpReadRoutes.signOut(route)

    @Test fun savedRouteIsExactAndNeverHoldsThePassword() {
        assertEquals(place, SftpReadRoutes.place(route))
        assertNull(SftpReadRoutes.place(route.replace("me@", "me:secret@")))
        assertNull(SftpReadRoutes.place("content://folder/tree"))
        assertNull(SftpReadRoutes.tree(route).root())
        assertFalse(SftpReadRoutes.signedIn(route))
        assertTrue(SftpReadRoutes.signIn(route, "do-not-save"))
        assertTrue(SftpReadRoutes.signedIn(route))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = RemotePathRuleStore(context)
        assertTrue(store.add("studio", RemotePathRule("/downloads", route, RemotePathRule.Proof("a".repeat(40), 1, 1, 1))))
        assertEquals(route, (store.read("studio") as RemotePathRuleStore.Read.Rules).rules.single().treeUri)
        assertFalse(context.getSharedPreferences(RemotePathRuleStore.PREFS, 0).all.toString().contains("do-not-save"))
        assertTrue(store.remove("studio", "/downloads"))
        SftpReadRoutes.signOut(route)
        assertNull(SftpReadRoutes.tree(route).root())
    }

    @Test fun replacingTheSameRouteRetiresTheReviewedSession() {
        assertTrue(SftpReadRoutes.signIn(route, "first"))
        val previous = SftpReadRoutes.reviewedSessions().single()
        assertTrue(previous.live())
        assertTrue(SftpReadRoutes.signIn(route, "second"))
        val active = SftpReadRoutes.reviewedSessions().single()
        assertNotSame(previous, active)
        assertFalse(previous.live())
        assertTrue(active.live())
    }

    @Test fun setupTestsTheExactPlaceAndForgetsTheTypedPassword() {
        val tested = ArrayList<String>()
        rule.setContent { ChunksTheme { SftpReadSetup("/downloads", true, null) { to, _ -> tested += to } } }
        fun field(tag: String) = rule.onNodeWithTag("$REMOTE_PATHS_TAG.sftp$tag")
        field("").performClick()
        field(".folder").assert(hasText("/downloads"))
        field(".server").performTextInput("box.example:2222")
        field(".user").performTextInput("me")
        field(".pin").performTextInput("SHA256:short")
        field(".password").performTextInput("secret")
        field(".test").assertIsNotEnabled()
        field(".pin").performTextReplacement(pin)
        field(".folder").performTextReplacement(place.root)
        field(".test").performClick()
        rule.runOnIdle { assertEquals(listOf(route), tested) }
        field(".test").assertIsNotEnabled()
    }

    @Test fun sftpFilesAreNeverHandedOnAsRawAddresses() {
        val node = MappedTree.Node("/x/a.mkv", "a.mkv", false, 5, "sftp:/x/a.mkv", null)
        val file = MappingCheck.Found("a.mkv", node, checkedBytes = { _, _ -> error("unused") })
        var handed: MappingCheck.Found? = null
        rule.setContent { MappedFileResults(listOf(file), handOff = { handed = it }) { error("raw open") } }
        rule.onNodeWithText("Open a.mkv").assertDoesNotExist()
        rule.onNodeWithTag("$REMOTE_PATHS_TAG.handoff").performClick()
        rule.runOnIdle { assertSame(file, handed) }
    }
}
