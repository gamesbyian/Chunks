package io.github.gamesbyian.chunks

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.model.DeviceSpaceSnapshot
import io.github.gamesbyian.chunks.model.LocalFolderInventory
import io.github.gamesbyian.chunks.model.StorageWarning
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.runners.model.MultipleFailureException
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalStorageCapInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun nativeCapSaveAndClearNeverPretendToEnforceQuota() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = Files.createTempDirectory(target.cacheDir.toPath(), "local-cap-").toFile()
        val placePrefs = "${owner.name}-place"
        val capPrefs = "${owner.name}-cap"
        val panelMounted = mutableStateOf(true)
        var contentRequested = false
        var primary: Throwable? = null
        try {
            val downloads = File(owner, "downloads").apply { assertTrue(mkdir()) }
            val other = File(owner, "other").apply { assertTrue(mkdir()) }
            val context = object : ContextWrapper(target) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                    when (name) {
                        "local-download-place" -> target.getSharedPreferences(placePrefs, mode)
                        "chunks-local-cap-v1" -> target.getSharedPreferences(capPrefs, mode)
                        else -> super.getSharedPreferences(name, mode)
                    }
            }
            assertTrue(target.getSharedPreferences(placePrefs, Context.MODE_PRIVATE).edit()
                .putString("resolved-root", downloads.absolutePath).commit())
            val root = requireNotNull(LocalDownloadPlaces.measuredRoot(context))
            assertEquals(downloads, root)
            val store = LocalCapPreferenceStore(context)
            val gib = 1024L * 1024 * 1024
            assertNull(store.get(root))
            assertTrue(store.set(other, 2 * gib))
            val otherUsage = 18 * gib / 10
            assertEquals(StorageWarning.EIGHTY_FIVE, store.observe(other, 2 * gib, otherUsage, null))
            val capFile = target.getSharedPreferences(capPrefs, Context.MODE_PRIVATE)
            val otherLatch = capFile.all.entries.single { it.key.startsWith("latch_") }
            assertEquals(StorageWarning.EIGHTY_FIVE.name, otherLatch.value)
            val used: (Context) -> LocalFolderInventory = {
                LocalFolderInventory(90L * gib / 100L, 2, true)
            }
            contentRequested = true
            rule.setContent {
                if (panelMounted.value) CompositionLocalProvider(LocalContext provides context) {
                    MaterialTheme {
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                            LocalStoragePanel(
                                readSpace = { DeviceSpaceSnapshot(2 * gib, gib, false) },
                                readFolder = used
                            )
                        }
                    }
                }
            }
            // The cap editor is optional; disclose it without changing the saved policy.
            rule.waitUntil(10_000) {
                rule.onAllNodesWithText("Advanced local device storage").fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithText("Advanced local device storage").performScrollTo().performClick()
            val field = rule.onNodeWithTag("local-advisory-cap-input")
            field.performScrollTo().performTextInput("1")
            val save = hasText("Save advisory limit") and hasClickAction() and isEnabled()
            rule.onNodeWithText("Save advisory limit").performScrollTo()
            val draftMatches = field.fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text == "1"
            val saveReady = rule.onAllNodes(save).fetchSemanticsNodes().size == 1
            report("before-save draft=$draftMatches ready=$saveReady")
            assertTrue("The exact advisory draft must be ready for its single Save", draftMatches && saveReady)
            rule.onNode(save).performClick()
            fun hasOneText(label: String, substring: Boolean = false) =
                rule.onAllNodesWithText(label, substring = substring).fetchSemanticsNodes().size == 1
            val currentLabel = "Current advisory limit: 1.0 GiB"
            val warningLabel = "Warning: download-folder logical sizes reached 85%"
            // The bounded folder survey is asynchronous. Keep the original
            // 90% sample and share its existing bound with persistence/readback.
            var persisted = false
            var refused = false
            var limitRendered = false
            var warningRendered = false
            try {
                rule.waitUntil(10_000) {
                    persisted = store.get(root) == gib
                    refused = hasOneText("Could not save that limit. Nothing changed.")
                    limitRendered = hasOneText(currentLabel)
                    warningRendered = hasOneText(warningLabel, substring = true)
                    refused || (persisted && limitRendered && warningRendered)
                }
            } finally {
                report("after-save persisted=$persisted refused=$refused")
                report("rendered limit=$limitRendered warning=$warningRendered")
            }
            assertTrue("Save must commit 1.0 GiB for the measured folder", persisted)
            assertFalse("The panel must not refuse the verified advisory draft", refused)
            rule.onNodeWithText(currentLabel).assertExists()
            rule.onNodeWithText("These limits are warnings only. Chunks won't stop downloads or delete files.", substring = true)
                .assertExists()
            assertEquals(gib, LocalCapPreferenceStore(context).get(root))
            rule.onNodeWithText("Clear advisory limit").performScrollTo().performClick()
            rule.waitUntil(10_000) {
                store.get(root) == null && hasOneText("Advisory limit cleared.", substring = true)
            }
            assertNull(LocalCapPreferenceStore(context).get(root))
            rule.onNodeWithText("Advisory limit cleared.", substring = true).assertExists()
            assertEquals(2 * gib, store.get(other))
            assertEquals("Clear must leave another folder's persisted warning tier intact",
                otherLatch.value, capFile.all[otherLatch.key])
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            val failures = mutableListOf<Throwable>()
            val detach = runCatching {
                if (contentRequested) {
                    rule.runOnUiThread { panelMounted.value = false }
                    rule.waitForIdle()
                }
            }
            detach.exceptionOrNull()?.let(failures::add)
            if (detach.isSuccess) {
                runCatching { assertTrue(target.deleteSharedPreferences(capPrefs)) }.exceptionOrNull()?.let(failures::add)
                runCatching { assertTrue(target.deleteSharedPreferences(placePrefs)) }.exceptionOrNull()?.let(failures::add)
                runCatching {
                    assertTrue(owner.deleteRecursively())
                    assertFalse(owner.exists())
                }.exceptionOrNull()?.let(failures::add)
            }
            if (primary != null) failures.forEach(primary::addSuppressed)
            else MultipleFailureException.assertEmpty(failures)
        }
    }

    private fun report(stage: String) {
        Log.i("ChunksStorageWitness", "CHUNKS_SAFE_DIAG storage-cap stage=$stage")
    }
}
