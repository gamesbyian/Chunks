package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h900dp-xhdpi")
class VerifiedV2ShareReviewTest {
    @get:Rule val rule = createComposeRule()

    @Test fun copyingRechecksTheExactOwnerAndUsesOnlyBothReviewedTopics() {
        val request = TorrentMetainfoBuilder.Request("film.bin", listOf(
            TorrentMetainfoBuilder.Entry(listOf("film.bin"), 32768) { ByteArray(32768) { 9 }.inputStream() }
        ), pieceLength = 16384, hybrid = true)
        val bytes = TorrentMetainfoBuilder.buildForShare(request, v2Only = false).torrent
        val id = TorrentMetainfoReader.inspectV2(bytes).identity
        val share = LocalV2Share.fromTrackerlessCopy(TorrentMetainfoReader.trackerlessV2Copy(bytes, id), id)
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        fun clip() = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
        val before = clip()
        var current = true
        var reads = 0
        rule.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                VerifiedV2ShareReview(id, { current }) {
                    if (++reads == 2) current = false
                    share
                }
            }
        }
        fun click(text: String) {
            rule.onNodeWithText(text).performScrollTo().performClick()
            rule.waitForIdle()
        }
        rule.onNodeWithText("Copy magnet link").assertDoesNotExist()
        assertEquals(0, reads)
        click("Review tracker-free sharing")
        assertEquals(before, clip())
        click("Copy magnet link")
        rule.onNodeWithText("Copy magnet link").assertDoesNotExist()
        assertEquals(before, clip())
        current = true
        click("Review tracker-free sharing")
        click("Copy magnet link")
        assertEquals(4, reads)
        val topics = "magnet:?xt=urn:btih:${id.v1}&xt=urn:btmh:1220${id.v2}"
        assertEquals(topics, clip())
        rule.onNodeWithContentDescription("Include the torrent name in the magnet").performScrollTo().performClick()
        assertEquals(topics, clip())
        click("Copy magnet link")
        assertEquals(5, reads)
        assertEquals("$topics&dn=film.bin", clip())
    }
}
