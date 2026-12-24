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
                .put("seedRatioLimit", 1.5).put("seedRatioLimited", true)
                .put("speed-limit-up", 10).put("speed-limit-up-enabled", true)
                .put("speed-limit-down", 50).put("speed-limit-down-enabled", true))
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                BiglyLimitForm(before, draft) { field, value, _ -> sent += field to value }
            }
        } }
    }

    @Test fun decimalRatioRequiresOneConfirmationAndUsesPortableHundredths() {
        val field = BiglyLimit.RATIO
        val client = PortableNativeSettings.Client.BIGLYBT
        val report = PortableNativeSettings.export(client, mapOf(field.key to 225L))
        val saved = requireNotNull(PortableNativeSettings.parse(client, report))
        assertNull(PortableNativeSettings.parse(client, report.replace("225", "100001")))
        assertNull(field.parse("1.234"))
        assertEquals(225L, field.parse("2.25"))
        show(NativeSettingsDraft(field.key, saved.getValue(field.key)))
        rule.onNodeWithText("Stop ratio · 1.5 → 2.25").assertExists()
        assertTrue(sent.isEmpty())
        rule.onNodeWithText("Apply BiglyBT limit").performScrollTo().performClick()
        assertEquals(listOf(field to 225L), sent)
    }

    @Test fun switchUsesExistingExplicitConfirmation() {
        show(NativeSettingsDraft("start-added-torrents", 0))
        rule.onNodeWithText("Automatic start for new transfers · On → Off").assertExists()
        assertTrue(sent.isEmpty())
        rule.onNodeWithText("Apply BiglyBT default").performScrollTo().performClick()
        assertEquals(listOf(BiglyLimit.START to 0L), sent)
    }

    @Test fun savedUploadLimitIsReviewedBeforeItsOneWrite() {
        show(NativeSettingsDraft("speed-limit-up", 20))
        rule.onNodeWithText("Upload speed limit · 10 KiB/s → 20 KiB/s").assertExists()
        assertTrue(sent.isEmpty())
        rule.onNodeWithText("Apply BiglyBT limit").performScrollTo().performClick()
        assertEquals(listOf(BiglyLimit.UPLOAD to 20L), sent)
    }

    @Test fun aSavedPortThisClientDoesNotReportCannotBecomeAnEdit() {
        show(NativeSettingsDraft("peer-port", 51_515))
        rule.onNodeWithText("Change Download speed limit").assertExists()
        rule.onNodeWithText("Apply BiglyBT limit").assertDoesNotExist()
        assertTrue(sent.isEmpty())
    }
}
