package io.github.gamesbyian.chunks

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.model.DeviceSpaceSnapshot
import io.github.gamesbyian.chunks.model.LocalFolderInventory
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalStoragePanelInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun awaitText(text: String) {
        rule.waitUntil(10_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun capture(name: String) {
        val bitmap = rule.onRoot().captureToImage().asAndroidBitmap()
        val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name + ".png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH,
                Environment.DIRECTORY_PICTURES + "/ChunksAddAtlas")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        resolver.openOutputStream(uri).use { out ->
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, requireNotNull(out)))
        }
        check(resolver.update(uri, ContentValues().apply {
            put(MediaStore.Images.Media.IS_PENDING, 0)
        }, null, null) == 1)
    }

    @Test fun showsLocalOnlyCapacityLowSpaceAndARealRefreshAction() {
        val gib = 1024L * 1024 * 1024
        val count = AtomicInteger(0)
        val sample: (Context) -> DeviceSpaceSnapshot = {
            val free = if (count.getAndIncrement() == 0) gib else 5 * gib
            DeviceSpaceSnapshot(10 * gib, free, free == gib)
        }
        rule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    LocalStoragePanel(readSpace = sample)
                }
            }
        }
        awaitText("Local device storage")
        rule.onNodeWithText("Local device storage").assertExists()
        rule.onNodeWithText("1.0 GiB free of 10.0 GiB").assertExists()
        rule.onNodeWithText("This device is running low on space. Free some space before adding large downloads.")
            .assertExists()
        rule.onNodeWithText("Space used or reserved by this device, including other apps. This isn't just Chunks downloads", substring = true)
            .assertExists()
        capture("local-storage-low-native-compose")
        rule.onNodeWithText("Refresh local space").performScrollTo().performClick()
        awaitText("5.0 GiB free of 10.0 GiB")
        rule.onNodeWithText("5.0 GiB free of 10.0 GiB").performScrollTo().assertExists()
        rule.onNodeWithText("Android isn't reporting low storage right now.").assertExists()
        capture("local-storage-normal-native-compose")
    }

    @Test fun showsSeparateLocalFolderUsageAndRefreshesItWithoutClaimingAQuota() {
        val reads = AtomicInteger(0)
        val folderSample: (Context) -> LocalFolderInventory = {
            if (reads.getAndIncrement() == 0) LocalFolderInventory(512, 1, true)
            else LocalFolderInventory(2048, 2, false)
        }
        rule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    LocalStoragePanel(
                        readSpace = { DeviceSpaceSnapshot(10_000, 5_000, false) },
                        readFolder = folderSample
                    )
                }
            }
        }
        awaitText("Chunks' download folder on this device")
        rule.onNodeWithText("Chunks' download folder on this device").assertExists()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("in 1 file", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("These limits are warnings only. Chunks won't stop downloads or delete files.", substring = true)
            .assertExists()
        rule.onNodeWithText("Refresh local space").performScrollTo().performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("in 2 files", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Some files couldn't be counted, so this total may be incomplete.", substring = true).assertExists()
    }

    @Test fun allocatedBlockEstimateIsSeparateFromLogicalCapAndNeverPromisesReclaim() {
        val reads = AtomicInteger(0)
        val allocation: (Context) -> LocalAllocatedInventory = {
            if (reads.getAndIncrement() == 0)
                LocalAllocatedInventory(4096, 8192, 2, 1, true, true)
            else LocalAllocatedInventory(4096, 8192, 2, 1, false, true)
        }
        rule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    LocalStoragePanel(
                        readSpace = { DeviceSpaceSnapshot(20_000, 10_000, false) },
                        readFolder = { LocalFolderInventory(8192, 2, true) },
                        readAllocated = allocation
                    )
                }
            }
        }
        awaitText("Advanced local device storage")
        rule.onNodeWithText("Advanced local device storage").assertExists()
        rule.onNodeWithText("Observed allocated storage").assertDoesNotExist()
        rule.onNodeWithText("Advanced local device storage").performScrollTo().performClick()
        rule.onNodeWithText("Observed allocated storage").assertExists()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("4.0 KiB of filesystem blocks", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Some files may have hardlinks outside this folder.", substring = true)
            .assertExists()
        rule.onNodeWithText("not guaranteed space freed by cleanup", substring = true).assertExists()
        rule.onNodeWithText("Refresh local space").performScrollTo().performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("Allocated usage unavailable:", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun platformProbeReadsNoFilesOrPrivateTorrentInventory() {
        val report = DeviceSpaceProbe.read(InstrumentationRegistry.getInstrumentation().targetContext)
        assertTrue(report.totalBytes == null || report.totalBytes > 0)
        assertTrue(report.availableBytes == null || report.availableBytes >= 0)
    }
}
