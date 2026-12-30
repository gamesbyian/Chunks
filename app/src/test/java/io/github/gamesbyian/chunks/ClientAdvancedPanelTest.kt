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
import io.github.gamesbyian.chunks.rpc.ClientAdvancedSettings
import io.github.gamesbyian.chunks.rpc.AdvancedSettingsClient
import io.github.gamesbyian.chunks.rpc.AdvancedSettingsEditor
import io.github.gamesbyian.chunks.rpc.AdvancedSetting
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Review of the less common native settings. AdvancedSettingsInteropTest covers every one of them on real clients. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h2400dp")
class ClientAdvancedPanelTest {
    @get:Rule val rule = createComposeRule()

    private class Fake(override val advancedSettings: List<AdvancedSetting>, var now: Map<String, Any>) : AdvancedSettingsClient,
        TorrentClient by TransmissionClient(RemoteCredentials("https://example.invalid/transmission/rpc", "", "")) {
        val writes = mutableListOf<Pair<String, Any>>()
        override suspend fun advancedValues() = ClientAdvancedSettings(now)
        override suspend fun setAdvanced(setting: AdvancedSetting, value: Any) { writes += setting.key to value; now = now + (setting.key to value) }
    }

    @Test fun aGroupIsOpenedAndOneSettingIsReviewed() {
        val client = Fake(AdvancedSetting.qBittorrent, mapOf("upload_slots_behavior" to 0L, "send_buffer_watermark" to 500L, "disk_io_type" to 9L))
        rule.setContent { Column(Modifier.verticalScroll(rememberScrollState())) {
            ClientAdvancedPanel("Home", "qBittorrent", AdvancedSettingsEditor(client, 2, 1)) { true }
        } }
        fun await(text: String) = rule.waitUntil(5_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        await("3 advanced settings confirmed by this client.")
        rule.onNodeWithText("Trackers").assertDoesNotExist() // This version reports none of that group.
        rule.onNodeWithText("Memory and disk").performClick()
        rule.onNodeWithText("How files are read and written · Another value (9)").assertExists()
        rule.onNodeWithText("Largest send buffer · 500 KiB").performScrollTo().performClick()
        rule.onNodeWithText("1 to 1048576 KiB").performTextInput("0")
        rule.onNodeWithText("Apply advanced change").assertIsNotEnabled()
        rule.onNodeWithText("1 to 1048576 KiB").performTextInput("900")
        rule.onNodeWithText("Change this on Home from 500 KiB to 900 KiB? It applies to the whole client.").assertExists()
        rule.onNodeWithText("Apply advanced change").performClick()
        await("Largest send buffer · 900 KiB")
        assertEquals(listOf("send_buffer_watermark" to 900L), client.writes)
    }

    @Test fun aSavedSnapshotOpensTheSameReview() {
        val section = PortableNativeSettings.Client.QBITTORRENT_ADVANCED
        val client = Fake(AdvancedSetting.qBittorrent, mapOf("torrent_stop_condition" to "None", "send_buffer_watermark" to 500L, "disk_io_type" to 9L))
        rule.setContent { Column(Modifier.verticalScroll(rememberScrollState())) {
            ClientAdvancedPanel("Home", "qBittorrent", AdvancedSettingsEditor(client, 2, 1)) { true }
        } }
        fun await(text: String) = rule.waitUntil(5_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        await("Transfer advanced settings")
        rule.onNodeWithText("Transfer advanced settings").performScrollTo().performClick()
        // A value that the table does not know is left out of the snapshot.
        rule.onNodeWithText("CHUNKS-NATIVE-SETTINGS-V1 qbittorrent-advanced\nsend_buffer_watermark=500\ntorrent_stop_condition=0").assertExists()
        rule.onNodeWithText("Saved native settings text").performTextInput(
            PortableNativeSettings.export(section, mapOf("torrent_stop_condition" to 2L, "send_buffer_watermark" to 500L)))
        rule.onNodeWithText("Compare native settings").performScrollTo().performClick()
        rule.onNodeWithText("Review saved Stop a new transfer: After its files are checked").performScrollTo().performClick()
        rule.onNodeWithText("Change this on Home from Never to After its files are checked?", substring = true).assertExists()
        assertTrue("comparing writes nothing", client.writes.isEmpty())
        rule.onNodeWithText("Apply advanced change").performScrollTo().performClick()
        await("Changed: the client now reports the new advanced settings.")
        assertEquals(listOf("torrent_stop_condition" to "FilesChecked"), client.writes)
    }

    @Test fun everySettingHasASnapshotNumberThatFitsTheFile() {
        for (kind in listOf("Transmission", "qBittorrent", "Deluge", "rTorrent")) {
            val section = requireNotNull(NativeSettingsGroup.section(kind, NativeSettingsGroup.Category.ADVANCED))
            val table = when (kind) { "Transmission" -> AdvancedSetting.transmission; "qBittorrent" -> AdvancedSetting.qBittorrent
                "Deluge" -> AdvancedSetting.deluge; else -> AdvancedSetting.rTorrent }
            val largest = table.associate { setting -> setting.key to when (val shape = setting.shape) {
                AdvancedSetting.Switch -> 1L
                is AdvancedSetting.Number -> shape.range.last
                is AdvancedSetting.Choice -> requireNotNull(setting.number(shape.options.keys.last()))
            } }
            for (setting in table) (setting.shape as? AdvancedSetting.Choice)?.options?.keys?.forEach {
                assertEquals(setting.key, it, setting.value(requireNotNull(setting.number(it))))
            }
            val text = PortableNativeSettings.export(section, largest)
            assertEquals(largest, PortableNativeSettings.parse(section, text))
            assertTrue("$kind ${text.length}", text.length < PortableNativeSettings.MAX_CHARS * 3 / 5)
        }
    }

    @Test fun valuesOutsideTheTableSendNothing() = runBlocking {
        val client = Fake(AdvancedSetting.transmission, mapOf("utp-enabled" to true))
        val editor = AdvancedSettingsEditor(client, 2, 1)
        val reviewed = requireNotNull(editor.read())
        val (utp, trash) = client.advancedSettings
        for ((setting, value) in listOf(utp to 1L, utp to "on", trash to true))
            assertTrue("${setting.key} $value", editor.apply(reviewed, setting, value) is SettingEditOutcome.Refused)
        assertTrue(client.writes.isEmpty())
        assertTrue(editor.apply(reviewed, utp, false) is SettingEditOutcome.Verified)
        assertTrue("the older review", editor.apply(reviewed, utp, true) is SettingEditOutcome.ChangedSinceReview)
    }

    @Test fun nativeNamesAreUniqueAndChoicesHaveOneType() {
        for (table in listOf(AdvancedSetting.transmission, AdvancedSetting.qBittorrent, AdvancedSetting.deluge, AdvancedSetting.rTorrent)) {
            assertEquals(table.size, table.map { it.key }.toSet().size)
            for (setting in table) (setting.shape as? AdvancedSetting.Choice)?.options?.keys?.forEach { assertEquals(setting.key, it, setting.parse(it)) }
        }
    }
}
