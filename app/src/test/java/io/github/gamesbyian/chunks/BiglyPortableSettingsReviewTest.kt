package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.gamesbyian.chunks.rpc.BiglyBtLimits
import io.github.gamesbyian.chunks.rpc.BiglyBtQueueRoster
import io.github.gamesbyian.chunks.rpc.BiglyLimit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BiglyPortableSettingsReviewTest {
    @get:Rule val rule = createComposeRule()
    private val sent = mutableListOf<Pair<BiglyLimit, Long>>()

    private fun show(draft: NativeSettingsDraft) {
        val before = BiglyBtLimits.from(Any(), "test", BiglyBtQueueRoster.read(JSONArray()),
            JSONObject().put("download-queue-size", 2).put("active-queue-size", 4)
                .put("download-queue-enabled", true).put("start-added-torrents", true)
                .put("speed-limit-up", 10).put("speed-limit-up-enabled", true)
                .put("speed-limit-down", 50).put("speed-limit-down-enabled", true))
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                BiglyLimitForm(before, draft) { field, value -> sent += field to value }
            }
        } }
    }

    @Test fun switchUsesExistingExplicitConfirmation() {
        show(NativeSettingsDraft("start-added-torrents", 0))
        rule.onNodeWithText("Automatic start for new transfers · On → Off").assertExists()
        assertTrue(sent.isEmpty())
        rule.onNodeWithText("Apply BiglyBT default").performScrollTo().performClick()
        assertEquals(listOf(BiglyLimit.START to 0L), sent)
    }

    @Test fun readOnlyUploadLimitCannotBecomeAnEdit() {
        show(NativeSettingsDraft("speed-limit-up", 20))
        rule.onNodeWithText("Change Download speed limit").assertExists()
        rule.onNodeWithText("Apply BiglyBT limit").assertDoesNotExist()
        assertTrue(sent.isEmpty())
    }
}
