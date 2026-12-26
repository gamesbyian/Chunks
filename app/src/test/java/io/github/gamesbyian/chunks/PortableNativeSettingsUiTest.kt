package io.github.gamesbyian.chunks

import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.onAllNodesWithText
import org.robolectric.Shadows.shadowOf
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.snapshots.SnapshotManifestV1
import io.github.gamesbyian.chunks.snapshots.SnapshotSelection
import io.github.gamesbyian.chunks.snapshots.RemoteRestoreSelection
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.QBittorrentClient.WantedPriority
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PortableNativeSettingsUiTest {
    @get:Rule val rule = createComposeRule()
    @Test fun biglyPickerRequiresSeparateConnectAndDiscardsResultsAfterSwitch() {
        val owner = mutableStateOf("first")
        val network = PortableNativeSettings.Client.BIGLYBT
        val report = PortableNativeSettings.export(network, mapOf("active-queue-size" to 70L))
        val reviews = mutableListOf<BiglyAccount.Panel>()
        val resolver = ApplicationProvider.getApplicationContext<android.content.Context>().contentResolver
        val uri = android.net.Uri.parse("content://fixture/settings.txt")
        shadowOf(resolver).registerInputStream(uri, report.byteInputStream())
        var request = -1
        val registry = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                    input: I, options: ActivityOptionsCompat?) { request = requestCode }
            }
        }
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        BiglyReportImport(owner.value, true) { reviews.add(it) }
                    }
                }
            }
        }
        fun click(label: String) = rule.onNodeWithText(label).performScrollTo().performClick()
        fun finishPicker() = rule.runOnIdle {
            check(request >= 0)
            registry.activityResultRegistry.dispatchResult(request, android.app.Activity.RESULT_OK,
                android.content.Intent().setData(uri))
        }

        val connect = "Connect and compare BiglyBT settings"
        click("Open report · BiglyBT")
        rule.runOnIdle { io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.onBackground() }
        rule.runOnIdle { io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.onForeground() }
        finishPicker()
        rule.waitUntil(10_000) { rule.onAllNodesWithText(connect).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(reviews.isEmpty())
        click(connect)
        assertEquals(mapOf("active-queue-size" to 70L), (reviews.single() as BiglyAccount.Panel.Compare).report)
        rule.onNodeWithText(connect).assertDoesNotExist()
        click("Open report · BiglyBT")
        rule.runOnIdle { owner.value = "other" }
        finishPicker()
        rule.onNodeWithText(connect).assertDoesNotExist()
        assertEquals(1, reviews.size)
    }

    @Test fun oneSettingIsPutBackToTheClientDefaultThroughItsOwnReview() {
        val reviews = mutableListOf<NativeSettingsDraft>()
        val values = mapOf("peers_global" to 40L, "peers_per_torrent" to 50L)
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    PortableNativeSettingsControls(PortableNativeSettings.Client.TRANSMISSION_NETWORK, "account", values,
                        reviewable = { key, value -> values[key] != value }, onReview = { reviews.add(it) }) { true }
                }
            }
        }
        fun click(label: String) = rule.onNodeWithText(label, substring = true).performScrollTo().performClick()
        click("Transfer native settings")
        click("Compare with defaults")
        rule.onNodeWithText("Transmission 4.0", substring = true).assertExists()
        rule.onNodeWithText("Default: 50", substring = true).assertDoesNotExist()
        assertTrue(reviews.isEmpty())
        click("Review default ")
        assertEquals(listOf("peers_global" to 200L), reviews.map { it.key to it.value })
    }

    @Test fun individualReportReturnsToAnExplicitReviewAndNeverChangesOwners() {
        val owner = mutableStateOf("first")
        val network = PortableNativeSettings.Client.TRANSMISSION_NETWORK
        val report = PortableNativeSettings.export(network, mapOf("peers_global" to 70L))
        val reviews = mutableListOf<NativeSettingsDraft>()
        val resolver = ApplicationProvider.getApplicationContext<android.content.Context>().contentResolver
        val uri = android.net.Uri.parse("content://fixture/settings.txt")
        shadowOf(resolver).registerInputStream(uri, report.byteInputStream())
        var request = -1
        val registry = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                    input: I, options: ActivityOptionsCompat?) { request = requestCode }
            }
        }
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        PortableNativeSettingsControls(network, owner.value, mapOf("peers_global" to 40L),
                            reviewable = { _, _ -> true }, onReview = { reviews.add(it) }) { true }
                    }
                }
            }
        }
        fun click(label: String) = rule.onNodeWithText(label).performScrollTo().performClick()
        fun finishPicker() = rule.runOnIdle {
            check(request >= 0)
            registry.activityResultRegistry.dispatchResult(request, android.app.Activity.RESULT_OK,
                android.content.Intent().setData(uri))
        }
        val compare = PortableNativeSettings.reviewLabel(network, "peers_global", 70)
        click("Transfer native settings")
        rule.onNodeWithText("Share report · ${network.title}").assertExists()
        click("Open report · ${network.title}")
        rule.runOnIdle { io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.onBackground() }
        rule.runOnIdle { io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.onForeground() }
        finishPicker()
        rule.waitUntil(10_000) { rule.onAllNodesWithText(compare).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(reviews.isEmpty())
        click(compare)
        assertEquals(70L, reviews.single().value)
        click("Transfer native settings")
        click("Open report · ${network.title}")
        rule.runOnIdle { owner.value = "other" }
        finishPicker()
        click("Transfer native settings")
        rule.onNodeWithText(compare).assertDoesNotExist()
        assertEquals(1, reviews.size)
    }

    @Test fun groupedFileSurvivesPickerReturnWithoutCarryingAnExistingReviewOrGrant() {
        val owner = mutableStateOf("first")
        val network = PortableNativeSettings.Client.TRANSMISSION_NETWORK
        val report = NativeSettingsGroup.encode("Transmission", mapOf(network to mapOf("peers_global" to 70L)))
        val reviews = mutableListOf<NativeSettingsDraft>()
        val resolver = ApplicationProvider.getApplicationContext<android.content.Context>().contentResolver
        val uri = android.net.Uri.parse("content://fixture/settings.txt")
        shadowOf(resolver).registerInputStream(uri, report.byteInputStream())
        var request = -1
        val registry = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                    input: I, options: ActivityOptionsCompat?) { request = requestCode }
            }
        }
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        GroupedNativeSettings("Transmission", owner.value, { true }) {
                            PortableNativeSettingsControls(network, owner.value, mapOf("peers_global" to 40L),
                                reviewable = { _, _ -> true }, onReview = { reviews.add(it) }) { true }
                        }
                    }
                }
            }
        }
        fun click(label: String) = rule.onNodeWithText(label).performScrollTo().performClick()
        fun finishPicker() = rule.runOnIdle {
            check(request >= 0)
            registry.activityResultRegistry.dispatchResult(request, android.app.Activity.RESULT_OK,
                android.content.Intent().setData(uri))
        }
        click("Transfer several settings sections · Transmission")
        rule.onNodeWithText("Share grouped settings file").assertExists()
        click("Open grouped settings file")
        rule.runOnIdle { io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.onBackground() }
        rule.runOnIdle { io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.onForeground() }
        finishPicker()
        val compare = "Open comparison · ${network.title}"
        rule.waitUntil(10_000) { rule.onAllNodesWithText(compare).fetchSemanticsNodes().isNotEmpty() }
        click(compare)
        assertTrue(reviews.isEmpty())
        click(PortableNativeSettings.reviewLabel(network, "peers_global", 70))
        assertEquals(70L, reviews.single().value)
        click("Open grouped settings file")
        rule.runOnIdle { owner.value = "other" }
        finishPicker()
        click("Transfer several settings sections · Transmission")
        rule.onNodeWithText(compare).assertDoesNotExist()
        assertEquals(1, reviews.size)
    }

    @Test fun groupedReportOpensOneReviewAndDropsOnAccountSwitch() {
        val owner = mutableStateOf("first")
        val reviews = mutableListOf<NativeSettingsDraft>()
        val network = PortableNativeSettings.Client.TRANSMISSION_NETWORK
        val downloads = PortableNativeSettings.Client.TRANSMISSION_DOWNLOADS
        val report = NativeSettingsGroup.encode("Transmission", mapOf(network to mapOf("peers_global" to 70L),
            downloads to mapOf("add_paused" to 1L)))
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                GroupedNativeSettings("Transmission", owner.value, { true }) {
                    PortableNativeSettingsControls(network, owner.value, mapOf("peers_global" to 40L),
                        transferLabel = "Network report", reviewable = { _, _ -> true },
                        onReview = { reviews.add(it) }) { true }
                    PortableNativeSettingsControls(downloads, owner.value, mapOf("add_paused" to 0L),
                        transferLabel = "Downloads report") { true }
                }
            }
        } }
        fun click(label: String) = rule.onNodeWithText(label).performScrollTo().performClick()
        val search = rule.onNode(hasText("Find a setting on this client") and hasSetTextAction())
        search.performScrollTo().performTextReplacement("peer-limit-global")
        rule.onNodeWithText("Overall peer limit · 40 · ${network.title}").performScrollTo().performClick()
        assertTrue(reviews.isEmpty())
        search.performScrollTo().performTextReplacement("")
        click("Transfer several settings sections · Transmission")
        rule.onNodeWithText("Copy 2 settings sections").assertExists()
        rule.onNode(hasText("Paste grouped settings") and hasSetTextAction()).performScrollTo().performTextReplacement(report)
        click("Load sections for comparison")
        rule.onNodeWithText("${network.title} · 0 matching · 1 different · 0 unavailable").assertExists()
        click("Open comparison · ${network.title}")
        rule.onNodeWithText("Review each difference separately. Comparing settings makes no changes.").assertExists()
        assertTrue(reviews.isEmpty())
        click(PortableNativeSettings.reviewLabel(network, "peers_global", 70))
        assertEquals("peers_global", reviews.single().key)
        assertEquals(70L, reviews.single().value)
        click("Downloads report")
        rule.onNodeWithText("Compare loaded ${downloads.title} section").assertExists()
        rule.runOnIdle { owner.value = "second" }
        click("Downloads report")
        rule.onNodeWithText("Compare loaded ${downloads.title} section").assertDoesNotExist()
    }


    @Test fun oversizedRestoreStartsEmptyAndReviewsOnlyChosenHashesAcrossFilters() {
        val items = (1..33).map { it.toString(16).padStart(40, '0') to "Same" }
        val rows = mutableStateOf(items)
        val reviews = mutableListOf<List<String>>()
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                RemoteRestoreSelection(rows.value, true) { reviews.add(it) }
            }
        } }
        fun choose(index: Int) {
            val hash = items[index].first
            rule.onNodeWithText("Find a transfer by name or hash").performScrollTo().performTextReplacement(hash)
            rule.onNodeWithText("Same · $hash").performScrollTo().performClick()
        }
        val review = "Review 2 stopped remote restores"
        choose(32)
        rule.onNodeWithText(review).assertDoesNotExist()
        choose(1)
        assertTrue(reviews.isEmpty())
        rule.onNodeWithText(review).performScrollTo().performClick()
        assertEquals(listOf(listOf(items[32].first, items[1].first)), reviews)
        rule.runOnIdle { rows.value = items.take(3) }
        rule.onNodeWithText(review).assertDoesNotExist()
        rule.onNodeWithText("Choose definitions to restore").performScrollTo().performClick()
        rule.onNodeWithText("Same · " + items[0].first).performScrollTo().performClick()
        rule.onNodeWithText(review).performScrollTo().performClick()
        assertEquals(items.slice(1..2).map { it.first }, reviews.last())
    }

    @Test fun sameNameSnapshotSelectionsStayExactAcrossPagesAndSearch() {
        val rows = ('1'..'9').map { letter ->
            SnapshotManifestV1.Item(letter.toString().repeat(40), "Pack", SnapshotManifestV1.Recovery.INVENTORY)
        }
        val selected = mutableStateOf(emptyMap<String, String>())
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SnapshotSelection(rows.map { it.infoHashV1 to it.originalName }, selected.value, true) { selected.value = it }
            }
        } }
        val first = rows.first().infoHashV1
        val last = rows.last().infoHashV1
        rule.onNodeWithText("Pack · $first").performScrollTo().performClick()
        rule.onNodeWithText("Next").performScrollTo().performClick()
        rule.onNodeWithText("Pack · $last").performScrollTo().performClick()
        assertEquals(setOf(first, last), selected.value.keys)
        rule.onNodeWithText("Find a transfer by name or hash").performScrollTo().performTextReplacement("1111")
        rule.onNodeWithText("Pack · $last").assertDoesNotExist()
        rule.onNodeWithText("Pack · $first").performScrollTo().performClick()
        assertEquals(setOf(last), selected.value.keys)
        rule.onNodeWithText("Clear snapshot selection").performScrollTo().performClick()
        assertTrue(selected.value.isEmpty())
    }

    @Test fun selectedStartListsEveryChoiceAndWaitsForConfirmation() {
        var starts = 0
        val review = QBittorrentClient.PriorityReview(listOf(
            ClientFile(0, "two/a.bin", 24777, null, ClientFilePriority.NORMAL),
            ClientFile(1, "two/inner/b.bin", 7377, null, ClientFilePriority.SKIP)
        ), listOf(WantedPriority.NORMAL, WantedPriority.SKIP), true, { error("Unexpected RPC") }) { _, _ -> error("Unexpected edit") }
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SelectedFileStart(review, "Lab", "/test", true) { starts++ }
            }
        } }
        rule.onNodeWithText("Start with this selection").assertDoesNotExist()
        rule.onNodeWithText("Review selected files before Start").performClick()
        rule.onNodeWithText("Download · two/a.bin · 24777 bytes").assertExists()
        rule.onNodeWithText("Skip · two/inner/b.bin · 7377 bytes").assertExists()
        rule.onNodeWithText("Cancel selection review").performScrollTo().performClick()
        assertEquals(0, starts)
        rule.onNodeWithText("Review selected files before Start").performScrollTo().performClick()
        rule.onNodeWithText("Start with this selection").performScrollTo().performClick()
        assertEquals(1, starts)
    }

    @Test fun severalReportedFilesTakeOneLevelAndTheLastWantedOneCannotBeSkipped() {
        val files = (0 until 60).map { ClientFile(it, "show/e%02d.mkv".format(it), 1_000, null,
            if (it == 0) ClientFilePriority.SKIP else ClientFilePriority.NORMAL) }
        val review = QBittorrentClient.PriorityReview(files, files.map { if (it.index == 0) WantedPriority.SKIP else WantedPriority.NORMAL },
            true, null) { _, _ -> error("Unexpected edit") }
        val changes = mutableListOf<Pair<Set<Int>, WantedPriority>>()
        rule.setContent { ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            ReportedFileChoices(review, true) { indices, target -> changes += indices to target }
        } } }
        rule.onNodeWithText("60 files · 59 to download").assertExists()
        rule.onNodeWithText("show/e55.mkv", substring = true).assertDoesNotExist()
        rule.onNodeWithText("show/e01.mkv", substring = true).performScrollTo().performClick()
        rule.onNodeWithText("show/e02.mkv", substring = true).performScrollTo().performClick()
        rule.onNodeWithText("Set these 2 files to Normal").assertDoesNotExist()
        rule.onNodeWithText("Skip these 2 files").performScrollTo().performClick()
        assertEquals(listOf(setOf(1, 2) to WantedPriority.SKIP), changes)
        rule.onNodeWithText("Tick all 60 files").performScrollTo().performClick()
        rule.onNodeWithText("Skip these 60 files").assertDoesNotExist()
        rule.onNodeWithText("Set these 60 files to High").performScrollTo().performClick()
        assertEquals((0 until 60).toSet() to WantedPriority.HIGH, changes.last())
        rule.onNodeWithText("Show more files (10 left)").performScrollTo().performClick()
        rule.onNodeWithText("show/e55.mkv", substring = true).assertExists()
    }

    @Test fun partialSelectionRequiresExplicitResume() {
        var starts = 0
        val review = QBittorrentClient.PriorityReview(listOf(
            ClientFile(0, "two/a.bin", 24777, null, ClientFilePriority.NORMAL),
            ClientFile(1, "two/b.bin", 7377, null, ClientFilePriority.SKIP)
        ), listOf(WantedPriority.NORMAL, WantedPriority.SKIP), false, { error("Unexpected RPC") },
            completedBytes = 16384L) { _, _ -> error("Unexpected edit") }
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SelectedFileStart(review, "Lab", "/test", true) { starts++ }
            }
        } }
        rule.onNodeWithText("Review selected files before Resume").performClick()
        rule.onNodeWithText("qBittorrent reports 16384 bytes completed", substring = true).assertExists()
        rule.onNodeWithText("Resume on Lab · /test").assertExists()
        assertEquals(0, starts)
        rule.onNodeWithText("Resume with this selection").performScrollTo().performClick()
        assertEquals(1, starts)
    }

    @Test fun savedPiecePreferenceOpensOnlyTheMatchingReview() {
        val client = PortableNativeSettings.Client.BIGLYBT_TRANSFER
        val writes = mutableListOf<Boolean>()
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SequentialPreferenceForm(client, client, false, { true }) { writes.add(it) }
            }
        } }
        rule.onNodeWithText("Copy or compare sequential download").performScrollTo().performClick()
        val report = PortableNativeSettings.export(client, mapOf("sequential" to 1L))
        assertTrue(PortableNativeSettings.parse(PortableNativeSettings.Client.QBITTORRENT_TRANSFER, report) == null)
        rule.onNode(hasText("Saved native settings text") and hasSetTextAction()).performScrollTo()
            .performTextReplacement(report)
        rule.onNodeWithText("Compare native settings").performScrollTo().performClick()
        rule.onNodeWithText("Review saved Sequential download: On").performScrollTo().performClick()
        assertTrue(writes.isEmpty())
        rule.onNodeWithText("Turn on sequential download").performScrollTo().performClick()
        assertEquals(listOf(true), writes)
    }

    @Test fun savedEdgePreferenceRequiresReviewAndCannotBeUsedOnBigly() {
        val client = PortableNativeSettings.Client.QBITTORRENT_TRANSFER
        val writes = mutableListOf<Boolean>()
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SequentialPreferenceForm(client, client, false, { true }, firstLast = true) { writes.add(it) }
            }
        } }
        rule.onNodeWithText("Copy or compare first and last piece priority").performScrollTo().performClick()
        val report = PortableNativeSettings.export(client, mapOf("first-last" to 1L))
        assertTrue(PortableNativeSettings.parse(PortableNativeSettings.Client.BIGLYBT_TRANSFER, report) == null)
        rule.onNode(hasText("Saved native settings text") and hasSetTextAction()).performScrollTo()
            .performTextReplacement(report)
        rule.onNodeWithText("Compare native settings").performScrollTo().performClick()
        rule.onNodeWithText("Review saved First and last piece priority: On").performScrollTo().performClick()
        assertTrue(writes.isEmpty())
        rule.onNodeWithText("Turn on first and last piece priority").performScrollTo().performClick()
        assertEquals(listOf(true), writes)
    }

    @Test fun validatedComparisonSurvivesRetiredControlsOnlyForTheSameTransfer() {
        val format = PortableNativeSettings.Client.TRANSMISSION_TRANSFER
        val client = Any()
        val profile = mutableStateOf("account-a")
        val hash = mutableStateOf("a".repeat(40))
        val values = mapOf("upload" to 0L, "download" to 0L, "stored-upload" to 100000L, "stored-download" to 100000L)
        val before = io.github.gamesbyian.chunks.rpc.ClientTransferLimits(client, hash.value, 1, "/data", 1, values, 1, true,
            counts = mapOf("peers" to 50L))
        val visible = mutableStateOf(true)
        val observation = mutableStateOf(before)
        val writes = mutableListOf<Pair<String, Long>>()
        rule.setContent { ChunksTheme {
            val comparison = rememberTransferComparison(client, profile.value, "generation", hash.value)
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (visible.value) androidx.compose.runtime.key(profile.value, hash.value) {
                    ClientTransferLimitsForm(observation.value, format, "Lab", { true }, {}, comparison) { key, value ->
                        writes.add(key to value)
                        visible.value = false
                    }
                }
            }
        } }
        fun click(label: String) = rule.onNodeWithText(label).performScrollTo().performClick()
        fun compare() {
            click("Copy or compare transfer settings")
            rule.onNode(hasText("Saved native settings text") and hasSetTextAction()).performScrollTo()
                .performTextReplacement(PortableNativeSettings.export(format, mapOf("peers" to 17L, "upload" to 24000L)))
            click("Compare native settings")
        }
        compare()
        click("Review saved Transfer peer limit: 17")
        click("Apply saved peers · 17")
        rule.waitForIdle()
        rule.runOnIdle {
            observation.value = requireNotNull(before.proposed("peers", 17))
            visible.value = true
        }
        click("Continue settings transfer · Transmission transfer settings")
        rule.onNodeWithText("Review saved Transfer peer limit: 17").assertDoesNotExist()
        click("Review saved Transfer upload limit: 24000 B/s")
        rule.onNodeWithText("Apply saved upload · 24 kB/s").assertExists()
        rule.runOnIdle { profile.value = "account-b" }
        rule.onNodeWithText("Continue settings transfer · Transmission transfer settings").assertDoesNotExist()
        rule.onNodeWithText("Apply saved upload · 24 kB/s").assertDoesNotExist()
        compare()
        rule.runOnIdle { hash.value = "b".repeat(40) }
        rule.onNodeWithText("Review saved Transfer upload limit: 24000 B/s").assertDoesNotExist()
        assertEquals(listOf("peers" to 17L), writes)
    }

    @Test fun stoppedTransferRestoreCanChangeDormantValueWithoutEnablingIt() {
        val format = PortableNativeSettings.Client.TRANSMISSION_TRANSFER
        val values = mapOf("upload" to 0L, "download" to 0L, "stored-upload" to 100000L, "stored-download" to 100000L)
        val shown = io.github.gamesbyian.chunks.rpc.ClientTransferLimits(Any(), "a".repeat(40), 1, "/data", 1, values, 1, true)
        val writes = mutableListOf<Pair<String, Long>>()
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ClientTransferLimitsForm(shown, format, "Lab", { true }, {}) { key, value -> writes.add(key to value) }
            }
        } }
        rule.onNodeWithText("Copy or compare transfer settings").performScrollTo().performClick()
        rule.onNode(hasText("Saved native settings text") and hasSetTextAction()).performScrollTo()
            .performTextReplacement(PortableNativeSettings.export(format, mapOf("stored-download" to 24000L)))
        rule.onNodeWithText("Compare native settings").performScrollTo().performClick()
        rule.onNodeWithText("Review saved Stored download rate: 24000 B/s").performScrollTo().performClick()
        assertTrue(writes.isEmpty())
        rule.onNodeWithText("Apply saved stored download · 24 kB/s").performScrollTo().performClick()
        assertEquals(listOf("stored-download" to 24000L), writes)
    }

    @Test fun transmissionSavedPriorityAndSessionExemptionRequireSeparateDecisions() {
        val format = PortableNativeSettings.Client.TRANSMISSION_TRANSFER
        val values = mapOf("upload" to 0L, "download" to 0L, "stored-upload" to 100000L, "stored-download" to 100000L)
        val shown = io.github.gamesbyian.chunks.rpc.ClientTransferLimits(Any(), "a".repeat(40), 1, "/data", 1,
            values, 1, true, bandwidthPriority = 0L)
        val writes = mutableListOf<Pair<String, Long>>()
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ClientTransferLimitsForm(shown, format, "Lab", { true }, {}) { key, value -> writes.add(key to value) }
            }
        } }
        rule.onNodeWithText("Review ignoring session speed limits").performScrollTo().performClick()
        rule.onNodeWithText("Cancel session limit change").performScrollTo().performClick()
        rule.onNodeWithText("Copy or compare transfer settings").performScrollTo().performClick()
        rule.onNode(hasText("Saved native settings text") and hasSetTextAction()).performScrollTo()
            .performTextReplacement(PortableNativeSettings.export(format, mapOf("session-limits" to 0L, "bandwidth-priority" to -1L)))
        rule.onNodeWithText("Compare native settings").performScrollTo().performClick()
        rule.onNodeWithText("Review saved Bandwidth priority: Low").assertExists()
        rule.onNodeWithText("Review saved Honor session speed limits: Off").performScrollTo().performClick()
        rule.onNodeWithText("speed may be unlimited", substring = true).assertExists()
        assertTrue(writes.isEmpty())
        rule.onNodeWithText("Ignore session speed limits").performScrollTo().performClick()
        assertEquals(listOf("session-limits" to 0L), writes)
    }

    @Test fun delugeEdgePriorityCanBeRestoredOnlyAfterReview() {
        val format = PortableNativeSettings.Client.DELUGE_TRANSFER
        val shown = io.github.gamesbyian.chunks.rpc.ClientTransferLimits(Any(), "a".repeat(40), 1, "/data", 32768,
            mapOf("upload" to 0L, "download" to 0L), sequentialFlag = false, normalFiles = 1, edgeFlag = true)
        val writes = mutableListOf<Pair<String, Long>>()
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ClientTransferLimitsForm(shown, format, "Lab", { true }, {}) { key, value -> writes.add(key to value) }
            }
        } }
        rule.onNodeWithText("Turn on sequential download").assertDoesNotExist()
        rule.onNodeWithText("Review first and last piece priority").performScrollTo().performClick()
        rule.onNodeWithText("Cancel priority change").performScrollTo().performClick()
        rule.onNodeWithText("Copy or compare transfer settings").performScrollTo().performClick()
        rule.onNode(hasText("Saved native settings text") and hasSetTextAction()).performScrollTo()
            .performTextReplacement(PortableNativeSettings.export(format, mapOf("first-last" to 0L)))
        rule.onNodeWithText("Compare native settings").performScrollTo().performClick()
        rule.onNodeWithText("Review saved First and last piece priority: Off").performScrollTo().performClick()
        rule.onNodeWithText("resets piece priorities", substring = true).assertExists()
        assertTrue(writes.isEmpty())
        rule.onNodeWithText("Turn off first and last piece priority").performScrollTo().performClick()
        assertEquals(listOf("first-last" to 0L), writes)
    }

    @Test fun restorePeerCountRequiresExplicitConfirmationAndKeepsNativeUnits() {
        val format = PortableNativeSettings.Client.TRANSMISSION_TRANSFER
        val values = mapOf("upload" to 0L, "download" to 0L, "stored-upload" to 100000L, "stored-download" to 100000L)
        val shown = io.github.gamesbyian.chunks.rpc.ClientTransferLimits(Any(), "a".repeat(40), 1, "/data", 1, values, 1, true,
            counts = mapOf("peers" to 50L), sequentialFlag = false)
        val writes = mutableListOf<Pair<String, Long>>()
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ClientTransferLimitsForm(shown, format, "Lab", { true }, {}) { key, value -> writes.add(key to value) }
            }
        } }
        rule.onNodeWithText("Copy or compare transfer settings").performScrollTo().performClick()
        rule.onNode(hasText("Saved native settings text") and hasSetTextAction()).performScrollTo()
            .performTextReplacement(PortableNativeSettings.export(format, mapOf("peers" to 17L, "sequential" to 1L)))
        rule.onNodeWithText("Compare native settings").performScrollTo().performClick()
        rule.onNodeWithText("Review saved Sequential download: On").performScrollTo().performClick()
        rule.onNodeWithText("Apply saved sequential download · On").assertExists()
        rule.onNodeWithText("Cancel saved change").performScrollTo().performClick()
        rule.onNodeWithText("Copy or compare transfer settings").performScrollTo().performClick()
        rule.onNode(hasText("Saved native settings text") and hasSetTextAction()).performScrollTo()
            .performTextReplacement(PortableNativeSettings.export(format, mapOf("peers" to 17L)))
        rule.onNodeWithText("Compare native settings").performScrollTo().performClick()
        rule.onNodeWithText("Review saved Transfer peer limit: 17").performScrollTo().performClick()
        assertTrue(writes.isEmpty())
        rule.onNodeWithText("Apply saved peers · 17").performScrollTo().performClick()
        assertEquals(listOf("peers" to 17L), writes)
    }

    @Test fun transferRestoreUsesOnlyTheReviewedDirectionAndRequiresApply() {
        val client = PortableNativeSettings.Client.QBITTORRENT_TRANSFER
        val review = QBittorrentClient.CapReview(0L) { error("The form cannot issue RPCs") }
        val writes = mutableListOf<Long>()
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ReportedCapForm("Lab", QBittorrentClient.CapDirection.DOWNLOAD, review, true,
                    current = { true }, close = {}) { writes.add(it) }
            }
        } }
        rule.onNodeWithText("Copy or compare this download limit").performScrollTo().performClick()
        rule.onNode(hasText("Saved native settings text") and hasSetTextAction()).performScrollTo()
            .performTextReplacement(PortableNativeSettings.export(client, mapOf("download" to 12345L, "upload" to 42L)))
        rule.onNodeWithText("Compare native settings").performScrollTo().performClick()
        rule.onNodeWithText("Review saved Transfer upload limit", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Review saved Transfer download limit: 12345 B/s").performScrollTo().performClick()
        assertTrue(writes.isEmpty())
        rule.onNodeWithText("Apply saved download limit · 12345 B/s").performScrollTo().performClick()
        assertEquals(listOf(12345L), writes)
    }

    @Test fun reviewableSavedValueOnlyOpensDraftAfterExplicitTap() {
        val client = PortableNativeSettings.Client.BIGLYBT
        val owner = Any()
        var draft: NativeSettingsDraft? = null
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                PortableNativeSettingsControls(client, owner,
                    mapOf("speed-limit-down" to 20L, "speed-limit-up" to 40L),
                    reviewable = { key, value -> key == "speed-limit-down" && value == 50L },
                    onReview = { draft = it }) { true }
            }
        } }
        rule.onNodeWithText("Transfer native settings").performClick()
        rule.onNode(hasText("Saved native settings text") and hasSetTextAction()).performScrollTo()
            .performTextReplacement(PortableNativeSettings.export(client,
                mapOf("speed-limit-down" to 50L, "speed-limit-up" to 80L)))
        rule.onNodeWithText("Compare native settings").performScrollTo().performClick()
        assertNull(draft)
        rule.onNodeWithText("Review saved Reported upload limit", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Review saved Download speed limit: 50 KiB/s").performScrollTo().performClick()
        assertEquals("speed-limit-down", draft?.key)
        assertEquals(50L, requireNotNull(draft).value)
    }

    @Test fun comparesSnapshotAndDropsPreviewWhenAuthorityIsRevoked() {
        val client = PortableNativeSettings.Client.ARIA2
        val authorized = mutableStateOf(true)
        val owner = Any()
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                PortableNativeSettingsControls(client, owner, mapOf("retry-wait" to 10L)) { authorized.value }
            }
        } }
        rule.onNodeWithText("Transfer native settings").performClick()
        rule.onNodeWithText("Copy native settings snapshot").performScrollTo().assertExists()
        rule.onNode(hasText("Saved native settings text") and hasSetTextAction())
            .performScrollTo().performTextReplacement(PortableNativeSettings.export(client, mapOf("retry-wait" to 20L)))
        rule.onNodeWithText("Compare native settings").performScrollTo().performClick()
        rule.onNodeWithText("Review each difference separately. Comparing settings makes no changes.").assertExists()
        rule.onNodeWithText("Current: 10 seconds · Saved: 20 seconds · Different", substring = true).assertExists()
        rule.runOnIdle { authorized.value = false }
        rule.onNodeWithText("Review each difference separately. Comparing settings makes no changes.").assertDoesNotExist()
        rule.runOnIdle { authorized.value = true }
        rule.onNodeWithText("Transfer native settings").assertExists()
    }
}
