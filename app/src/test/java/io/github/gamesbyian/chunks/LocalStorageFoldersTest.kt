package io.github.gamesbyian.chunks

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import io.github.gamesbyian.chunks.model.DeviceSpaceSnapshot
import io.github.gamesbyian.chunks.model.LocalFolderInventory
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-mdpi")
class LocalStorageFoldersTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temp = TemporaryFolder()

    @Test fun volumeIdentityCombinesDisjointRootsWithoutInheritingFolderOrOtherVolumeLimits() {
        val first = temp.newFolder()
        val second = temp.newFolder()
        val other = temp.newFolder()
        val nested = first.resolve("child").apply { check(mkdir()) }
        val a = java.util.UUID.randomUUID()
        val b = java.util.UUID.randomUUID()
        val roots = listOf(nested, second, first, other, first)
        val queries = mutableListOf<File>()
        val group = requireNotNull(LocalVolumeFolders.select(nested, roots) {
            queries += it
            if (it == other) b else a
        })
        assertEquals(roots.distinct(), queries)
        queries.clear()
        val grouped = LocalVolumeFolders.group(roots) {
            queries += it
            if (it == other) b else a
        }
        assertEquals(roots.distinct(), queries)
        assertEquals(listOf(group, LocalVolumeFolders(b, listOf(other))), grouped)
        assertEquals(a, group.id)
        assertEquals(setOf(first, second), group.roots.toSet())
        assertEquals(2, group.roots.size)
        assertNull(LocalVolumeFolders.select(first, roots) { null })
        assertNull(LocalVolumeFolders.select(first, listOf(other)) { a })
        val store = LocalCapPreferenceStore(rule.activity)
        assertTrue(store.set(first, 1000))
        assertTrue(store.setVolume(a, 100))
        val reopened = LocalCapPreferenceStore(rule.activity)
        assertEquals(100L, reopened.volume(a))
        assertNull(reopened.volume(b))
        assertNotNull(reopened.observeVolume(a, 100, 85, 50))
        assertNull(store.observeVolume(a, 100, 85, 50))
        assertTrue(store.setVolume(a, null))
        assertNull(reopened.volume(a))
        assertNull(reopened.observeVolume(a, 100, 98, 10))
        assertEquals(1000L, reopened.get(first))
    }

    @Test fun reviewedLimitCannotOverwriteAnEditToTheSavedWarningPercent() {
        val first = LocalCapPreferenceStore(rule.activity)
        val other = LocalCapPreferenceStore(rule.activity)
        val root = temp.newFolder("exact-limit")
        val initial = LocalCapPreferenceStore.Limit(10_000, 60)
        val newer = initial.copy(warningPercent = 82)
        assertTrue(first.replaceFolderLimit(root, first.folderLimit(root), initial))
        val reviewed = first.folderLimit(root)
        assertTrue(other.replaceFolderLimit(root, reviewed, newer))
        assertFalse(first.replaceFolderLimit(root, reviewed, initial.copy(bytes = 11_000)))
        assertEquals(newer, first.folderLimit(root))
        assertTrue(first.replaceFolderLimit(root, newer, newer.copy(bytes = 11_000)))
        assertEquals(LocalCapPreferenceStore.Limit(11_000, 82), other.folderLimit(root))
    }

    @Test fun refreshKeepsTheOpenSectionAndATypedLimit() {
        val surveys = java.util.concurrent.atomic.AtomicInteger()
        rule.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            LocalStoragePanel(readSpace = { DeviceSpaceSnapshot(20_000, 10_000, false) },
                readFolder = { LocalFolderInventory(8192, 2, true) },
                readAllocated = { LocalAllocatedInventory(4096, 8192, 2, 1, surveys.getAndIncrement() == 0, true) })
        } } }
        fun await(text: String) = rule.waitUntil(10_000) {
            rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        await("Advanced local device storage")
        rule.onNodeWithText("Advanced local device storage").performScrollTo().performClick()
        await("of filesystem blocks across")
        rule.onNodeWithTag("local-advisory-cap-input").performScrollTo().performTextInput("7")
        rule.onNodeWithText("Refresh local space").performScrollTo().performClick()
        await("Allocated usage unavailable")
        rule.onNodeWithTag("local-advisory-cap-input").assert(hasText("7"))
    }

    @Test fun noProbesOrCreationAndNoLinkedFolderCap() {
        val first = temp.newFolder("one")
        val second = temp.newFolder("two")
        val link = File(temp.root, "link")
        Files.createSymbolicLink(link.toPath(), first.toPath())
        val missing = File(temp.root, "absent")
        val choices = LocalDownloadPlaces.existingStorageFolders(second, missing, listOf(first, second, link, first))
        assertEquals(listOf(second, first), choices.map { it.root })
        for (invalid in listOf(link, missing)) {
            assertNull(LocalVolumeSpace.read(invalid) { throw AssertionError("Unexpected volume probe") })
        }
        assertNull(LocalVolumeSpace.read(first) { LocalVolumeSpace(100, 101) })
        assertNull(LocalVolumeSpace.read(second) {
            check(it.renameTo(File(temp.root, "old")))
            check(it.mkdir())
            LocalVolumeSpace(100, 10)
        })
        assertFalse(missing.exists())
        assertFalse(LocalCapPreferenceStore(rule.activity).set(link, 1L))
        assertTrue(first.listFiles()!!.isEmpty())
    }

    @Test fun switchingFoldersChangesUsageAndLimitWithoutChangingAddDestination() {
        val primary = temp.newFolder("primary")
        val other = temp.newFolder("card")
        val a = File(primary, "Downloads").apply { check(mkdir()) }
        val b = File(other, "Downloads").apply { check(mkdir()) }
        File(a, "one").writeBytes(ByteArray(1024))
        File(b, "two").writeBytes(ByteArray(4096))
        val context = object : ContextWrapper(rule.activity) {
            override fun getApplicationContext(): Context = this
            override fun getExternalFilesDirs(type: String?) = arrayOf(primary, other)
        }
        val prefs = context.getSharedPreferences("local-download-place", Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putString("resolved-root", a.path).commit())
        val store = LocalCapPreferenceStore(context)
        val gib = 1024L * 1024 * 1024
        assertTrue(store.set(a, gib))
        assertTrue(store.set(b, 2 * gib))
        val allocationReads = java.util.concurrent.atomic.AtomicInteger()
        rule.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                MaterialTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        LocalStoragePanel(readSpace = { DeviceSpaceSnapshot(10000, 5000, false) },
                            readVolume = { LocalVolumeSpace(65536, if (it == a) 32768 else 8192) },
                            readAllocated = {
                                allocationReads.incrementAndGet()
                                LocalAllocatedInventory(null, null, 0, 0, false, false)
                            })
                    }
                }
            }
        }
        fun await(label: String) = rule.waitUntil(10000) {
            rule.onAllNodesWithText(label, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        await("Selected volume · 32.0 KiB available")
        await("1.0 KiB in 1 file")
        await("Current advisory limit: 1.0 GiB")
        rule.onNodeWithText("Review External app folder 1").performScrollTo().performClick()
        await("Selected volume · 8.0 KiB available")
        await("available volume space · 8.0 KiB")
        await("4.0 KiB in 1 file")
        await("Current advisory limit: 2.0 GiB")
        assertEquals(0, allocationReads.get())
        rule.onNodeWithText("Advanced local device storage").performScrollTo().performClick()
        await("Allocated usage unavailable")
        assertEquals(1, allocationReads.get())
        rule.onNodeWithText("Clear advisory limit").performScrollTo().performClick()
        await("Advisory limit cleared")
        assertEquals(gib, store.get(a))
        assertNull(store.get(b))
        assertEquals(a.path, prefs.getString("resolved-root", null))
        assertEquals(4096L, File(b, "two").length())
    }
}
