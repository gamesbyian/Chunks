package io.github.gamesbyian.chunks.visual

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.ADD_CHANGE_PLACE
import io.github.gamesbyian.chunks.ADD_CHANGE_SOURCE
import io.github.gamesbyian.chunks.ADD_CHOSEN_SOURCE
import io.github.gamesbyian.chunks.ADD_KEEP_SOURCE
import io.github.gamesbyian.chunks.ADD_MORE_OPTIONS
import io.github.gamesbyian.chunks.ChunksSemantics
import io.github.gamesbyian.chunks.MainActivity
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.ClassName
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.GraphicsMode

/** Robolectric has no exclusive file create, so no folder could pass; every other part of Add stays real. */
@Implements(className = "io.github.gamesbyian.chunks.LocalPlaceWriteProbe", isInAndroidSdk = false)
class WritablePlaceShadow {
    @Suppress("UNUSED_PARAMETER")
    @Implementation
    fun verifyFailure(@ClassName("java.io.File") folder: Any?, @ClassName("java.util.Random") random: Any?,
        @ClassName("kotlin.jvm.functions.Function2") open: Any?, @ClassName("kotlin.jvm.functions.Function0") a: Any?,
        @ClassName("kotlin.jvm.functions.Function0") b: Any?, @ClassName("kotlin.jvm.functions.Function0") c: Any?
    ): @ClassName("io.github.gamesbyian.chunks.LocalPlaceFailure") Any? = null
}

/** The real activity: an opened source goes straight to what will be added, where, and Add transfer. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi", shadows = [WritablePlaceShadow::class])
class AddTransferLayoutRenderTest {
    @get:Rule val rule = createEmptyComposeRule()
    @org.junit.Before fun device() {
        io.github.gamesbyian.chunks.engine.DesktopLibtorrent.ensureLoaded()
        org.robolectric.shadows.ShadowEnvironment.setExternalStorageState(android.os.Environment.MEDIA_MOUNTED)
    }
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    private fun b(text: String) = "${text.toByteArray().size}:$text"
    private fun open(name: String): Intent {
        fun file(path: String, bytes: Long) = "d6:lengthi${bytes}e4:pathl${b(path)}ee"
        val torrent = "d8:announce" + b("https://tracker.example/announce") + "4:infod5:filesl" +
            file("Episode 1.mkv", 700_000_000) + file("Episode 2.mkv", 710_000_000) + file("Notes.txt", 900) + "e4:name" + b(name) +
            "12:piece lengthi16777216e6:pieces1700:" + "x".repeat(1700) + "ee"
        val uri = Uri.parse("content://chunks.test.documents/$name.torrent")
        shadowOf(context.contentResolver).registerInputStream(uri, torrent.toByteArray().inputStream())
        return Intent(Intent.ACTION_VIEW).setClassName(context, MainActivity::class.java.name)
            .setDataAndType(uri, "application/x-bittorrent").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    private fun waitFor(tag: String) = rule.waitUntil(30_000) {
        rule.onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
    }
    private fun shot(name: String) = rule.onAllNodes(isRoot())[0].captureRoboImage("build/chunks-visual/$name.png")

    /** Add stays on screen and above the navigation, wherever the form is scrolled to. */
    private fun assertAddAnchored() {
        val add = rule.onNodeWithTag(ChunksSemantics.ADD_SUBMIT).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val nav = rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).fetchSemanticsNode().boundsInRoot
        assertTrue("Add $add must end above the navigation $nav", add.bottom <= nav.top + 1f)
    }

    @Test fun anOpenedTorrentNeedsNoScrollingToAdd() {
        ActivityScenario.launch<MainActivity>(open("Example Show Season 1")).use {
            waitFor(ADD_CHOSEN_SOURCE)
            rule.waitUntil(30_000) { rule.onAllNodes(hasText("Add transfer") and androidx.compose.ui.test.isEnabled())
                .fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag(ChunksSemantics.ADD_SOURCE_FIELD).assertDoesNotExist()
            rule.onNodeWithText("Example Show Season 1").assertIsDisplayed()
            rule.onNodeWithText("3 files", substring = true).assertIsDisplayed()
            rule.onNodeWithTag(ChunksSemantics.ADD_REMOTE_SAVE_TO).assertIsDisplayed()
            rule.onNodeWithTag(ChunksSemantics.ADD_START_PREFERENCE).assertIsDisplayed()
            rule.onNodeWithTag(ADD_MORE_OPTIONS).assertIsDisplayed()
            rule.onNodeWithText("Infohash", substring = true).assertDoesNotExist()
            assertAddAnchored()
            shot("add-local-torrent")

            rule.onNodeWithTag(ADD_CHANGE_SOURCE).performClick()
            rule.onNodeWithTag(ChunksSemantics.ADD_SOURCE_FIELD).assertExists()
            rule.onNodeWithTag(ADD_KEEP_SOURCE).performScrollTo().performClick()
            rule.onNodeWithTag(ADD_CHOSEN_SOURCE).assertExists()

            rule.onNodeWithTag(ADD_MORE_OPTIONS).performScrollTo().performClick()
            rule.onNodeWithText("Display name in Chunks (optional)").performScrollTo()
            assertAddAnchored()
            shot("add-local-options")
            rule.onNodeWithText("Torrent details").performScrollTo()
            assertAddAnchored()
            shot("add-local-details")
        }
    }

    @Test fun oneEditorHoldsEveryDestinationChoice() {
        ActivityScenario.launch<MainActivity>(open("Example Show Season 1")).use {
            waitFor(ADD_CHOSEN_SOURCE)
            waitFor(ADD_CHANGE_PLACE)
            rule.onNodeWithTag(ADD_CHANGE_PLACE).performScrollTo().performClick()
            rule.onNodeWithText("New subfolder (optional)").performScrollTo()
            assertAddAnchored()
            shot("add-local-place")
        }
    }

    @Config(qualifiers = "w320dp-h700dp-xxhdpi", fontScale = 2f)
    @Test fun addStaysReachableWithLargeTextOnASmallScreen() {
        ActivityScenario.launch<MainActivity>(open("Example Show Season 1")).use {
            waitFor(ADD_CHOSEN_SOURCE)
            assertAddAnchored()
            shot("add-local-torrent-320-200")
            rule.onNodeWithTag(ADD_MORE_OPTIONS).performScrollTo().assertIsDisplayed()
            assertAddAnchored()
            shot("add-local-torrent-320-200-end")
        }
    }

    @Test fun aLinkTypedByHandStaysOpenUntilItIsUsed() {
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor(ChunksSemantics.FOOTER_ADD)
            rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).performClick()
            waitFor(ChunksSemantics.ADD_SOURCE_FIELD)
            rule.waitForIdle()
            shot("add-local-empty")
            val field = rule.onNodeWithTag(ChunksSemantics.ADD_SOURCE_FIELD)
            field.performScrollTo().performTextInput("magnet:?xt=urn:btih:" + "a".repeat(39))
            rule.onNodeWithTag(ADD_CHOSEN_SOURCE).assertDoesNotExist()
            field.performTextReplacement("magnet:?xt=urn:btih:" + "a".repeat(40))
            rule.onNodeWithTag(ADD_CHOSEN_SOURCE).assertDoesNotExist()
            rule.onNodeWithTag(ADD_KEEP_SOURCE).performScrollTo().performClick()
            rule.onNodeWithTag(ADD_CHOSEN_SOURCE).assertExists()
            assertAddAnchored()
            shot("add-local-magnet")
        }
    }
}
