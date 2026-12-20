package io.github.gamesbyian.chunks

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientDiskCacheEditor
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.DiskCacheField
import io.github.gamesbyian.chunks.rpc.DiskCacheTarget
import io.github.gamesbyian.chunks.rpc.NativeDiskCache
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O070 Disk & cache section: one reviewed field, nothing sent before Apply, engine-ignored cache shown only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class NativeDiskCacheEditTest {
    @get:Rule val rule = createComposeRule()

    private class Daemon(var value: NativeDiskCache) : TorrentClient {
        override val kind = TorrentClientKind.TRANSMISSION
        val writes = mutableListOf<Pair<DiskCacheField, DiskCacheTarget>>()
        /** When set, a read takes its observation and then waits: a fresh read held in flight. */
        @Volatile var hold: CompletableDeferred<Unit>? = null
        override suspend fun nativeDiskCache(): NativeDiskCache {
            val observed = value
            hold?.await()
            return observed
        }
        override suspend fun setNativeDiskCache(reviewed: NativeDiskCache, field: DiskCacheField, target: DiskCacheTarget) {
            writes += field to target
            value = value.copy(values = value.values + (field to ClientDiskCacheEditor.wire(target)))
        }
        override suspend fun session() = error("unused")
        override suspend fun torrents() = error("unused")
        override suspend fun torrent(hash: String) = error("unused")
        override suspend fun files(hash: String) = error("unused")
        override suspend fun add(request: ClientAddRequest) = error("unused")
        override suspend fun setStarted(hash: String, started: Boolean) = error("unused")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("unused")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = error("unused")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("unused")
        override suspend fun recheck(hash: String) = error("unused")
    }

    private fun waitForText(text: String) = rule.waitUntil(10_000) {
        rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun independentDiskPresetsRestoreOnlyTheReviewedField() {
        val pool = DiskCacheField.FILE_POOL
        val queue = DiskCacheField.DISK_QUEUE
        val daemon = Daemon(NativeDiskCache(mapOf(pool to 100L, queue to 1024L,
            DiskCacheField.CHECKING_MEMORY to 32768L, DiskCacheField.CACHE_SIZE to -1L), 1024,
            cacheIgnoredReason = "Ignored"))
        val editor = ClientDiskCacheEditor(daemon, 2, 0)
        rule.setContent { ChunksTheme {
            androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(
                androidx.compose.foundation.rememberScrollState())) {
                NativeDiskCacheSettings("Box", "qBittorrent", editor, cacheOwner = "disk") { daemon.nativeDiskCache() }
            }
        } }
        fun change(label: String, count: Int) {
            waitForText(label)
            rule.onNodeWithText(label).performScrollTo().performClick()
            assertEquals(count, daemon.writes.size)
            rule.onNodeWithText("Apply change").performScrollTo().performClick()
        }
        waitForText("Review memory for checking files · 16 MiB")
        rule.onNodeWithText("Disk cache presets").assertDoesNotExist()
        change("Review open-file limit · 40", 0)
        change("Review disk write queue · 512 KiB", 1)
        change("Review previous open-file limit · 100", 2)
        waitForText("Review previous disk write queue · 1 MiB")
        assertEquals(listOf(pool to DiskCacheTarget.Value(40), queue to DiskCacheTarget.Value(512),
            pool to DiskCacheTarget.Value(100)), daemon.writes)
        assertEquals(512L, daemon.value.values.getValue(queue))
    }

    @Test fun cachePresetAndReturnAreSeparateReviewsForOneVerifiedAccount() {
        val field = DiskCacheField.CACHE_SIZE
        val daemon = Daemon(NativeDiskCache(mapOf(field to 0L), 1024))
        val owner = androidx.compose.runtime.mutableStateOf("one")
        rule.setContent {
            ChunksTheme {
                androidx.compose.runtime.key(owner.value) {
                    val editor = androidx.compose.runtime.remember { ClientDiskCacheEditor(daemon, 2, 0) }
                    NativeDiskCacheSettings("Studio", "Transmission", editor, cacheOwner = owner.value) {
                        daemon.nativeDiskCache()
                    }
                }
            }
        }
        waitForText("Review 32 MiB cache")
        rule.onNodeWithText("Review 32 MiB cache").performClick()
        assertTrue(daemon.writes.isEmpty())
        rule.onNodeWithText("Apply change").performClick()
        val back = "Review previous cache · off"
        waitForText(back)
        assertEquals(listOf(field to DiskCacheTarget.Value(32768)), daemon.writes)
        rule.runOnIdle { owner.value = "two" }
        waitForText("Review 4 MiB cache")
        rule.onNodeWithText(back).assertDoesNotExist()
        rule.runOnIdle { owner.value = "one" }
        waitForText(back)
        rule.onNodeWithText(back).performClick()
        assertEquals(1, daemon.writes.size)
        rule.onNodeWithText("Apply change").performClick()
        waitForText("Disk cache · off")
        assertEquals(listOf(field to DiskCacheTarget.Value(32768), field to DiskCacheTarget.Value(0)), daemon.writes)
        daemon.value = NativeDiskCache(mapOf(field to 8192L), 1024)
        rule.onNodeWithText("Refresh disk and cache settings").performClick()
        waitForText("Disk cache · 8 MiB")
        rule.onNodeWithText("Review previous cache · 32 MiB").assertDoesNotExist()
    }

    @Test fun restoreOpensOneConfirmationAndBackRetiresItsApplyAction() {
        val daemon = Daemon(NativeDiskCache(mapOf(DiskCacheField.CACHE_SIZE to 4096L), 1024))
        val editor = ClientDiskCacheEditor(daemon, 2, 0)
        rule.setContent {
            ChunksTheme { NativeDiskCacheSettings("Studio", "Transmission", editor) { daemon.nativeDiskCache() } }
        }
        waitForText("Disk cache · 4 MiB")
        rule.onNodeWithText("Transfer disk and cache settings").performClick()
        rule.onNodeWithText("Saved native settings text").performTextInput(
            PortableNativeSettings.export(PortableNativeSettings.Client.TRANSMISSION_DISK, mapOf("cache_size" to 8192L)))
        rule.onNodeWithText("Compare native settings").performClick()
        rule.onNodeWithText("Review saved disk cache: 8 MiB").performClick()
        // Deliver both accessibility actions before Compose detaches the old confirmation.
        waitForText("Apply change")
        fun action(label: String) = requireNotNull(
            rule.onNodeWithText(label).fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        val back = action("Back")
        val apply = action("Apply change")
        rule.runOnIdle {
            back()
            apply()
        }
        rule.waitForIdle()
        assertTrue(daemon.writes.isEmpty())
        rule.onNodeWithText("New disk cache (MiB)").performTextInput("16")
        rule.onNodeWithText("Review value").performClick()
        rule.onNodeWithText("Apply change").performClick()
        waitForText("Disk cache · 16 MiB")
        assertEquals(listOf(DiskCacheField.CACHE_SIZE to DiskCacheTarget.Value(16384)), daemon.writes)
    }

    @Test fun diskSnapshotsRequireExactClientUnitsAndActivePreferences() {
        val client = PortableNativeSettings.Client.DELUGE_DISK
        val disk = NativeDiskCache(mapOf(DiskCacheField.CACHE_SIZE to 48L), 16)
        val snapshot = PortableNativeSettings.export(client, PortableDiskSettings.capture(client, disk))
        assertEquals(mapOf("cache_size" to 48L), PortableNativeSettings.parse(client, snapshot))
        assertEquals(null, PortableNativeSettings.parse(PortableNativeSettings.Client.TRANSMISSION_DISK, snapshot))
        assertEquals(null, PortableNativeSettings.parse(client, snapshot.replace("=48", "=47")))
        assertEquals(null, PortableNativeSettings.parse(client, snapshot.replace("=48", "=-1")))
        assertEquals(null, PortableDiskSettings.review(client, disk, "cache_size", 48L))
        assertEquals(null, PortableDiskSettings.review(client, disk.copy(cacheIgnoredReason = "ignored"), "cache_size", 64L))
        assertEquals(DiskCacheTarget.Value(64L), PortableDiskSettings.review(client, disk, "cache_size", 64L)?.second)
    }

    @Test fun cacheSizeIsReviewedInMiBAndSentOnceAfterApply() {
        val daemon = Daemon(NativeDiskCache(mapOf(DiskCacheField.CACHE_SIZE to 4 * 1024L), sizeStepKiB = 1024))
        rule.setContent {
            ChunksTheme { NativeDiskCacheSettings("Studio", "Transmission", ClientDiskCacheEditor(daemon, 2, 0)) { daemon.nativeDiskCache() } }
        }
        waitForText("Disk cache · 4 MiB")
        rule.onNodeWithText(DISK_CACHE_MEMORY_NOTE).assertExists()
        rule.onNodeWithText("Change disk cache").assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithText("New disk cache (MiB)").performTextInput("32")
        rule.onNodeWithText("Review value").performClick()
        assertTrue(daemon.writes.isEmpty())
        rule.onNodeWithText("Set disk cache on Studio to 32 MiB? This changes the client itself and applies to every " +
            "transfer on it, not only those added with Chunks.").assertExists()
        rule.onNodeWithText("Apply change").performClick()
        waitForText("Disk cache · 32 MiB")
        waitForText("Changed: the client now reports the new disk cache.")
        assertEquals(listOf(DiskCacheField.CACHE_SIZE to DiskCacheTarget.Value(32 * 1024L)), daemon.writes)
    }

    @Test fun cacheTheEngineIgnoresIsShownReadOnlyWithItsReason() {
        val daemon = Daemon(NativeDiskCache(mapOf(DiskCacheField.CACHE_SIZE to 512 * 16L, DiskCacheField.CACHE_EXPIRY to 60L),
            sizeStepKiB = 16, cacheIgnoredReason = "Deluge runs libtorrent 2.0.11.0, which ignores these cache settings"))
        rule.setContent {
            ChunksTheme { NativeDiskCacheSettings("Box", "Deluge", ClientDiskCacheEditor(daemon, 2, 0), cacheOwner = "ignored") { daemon.nativeDiskCache() } }
        }
        waitForText("Disk cache · 8 MiB (read-only here)")
        rule.onNodeWithText("Disk cache presets").assertDoesNotExist()
        rule.onNodeWithText("Disk cache expiry · 60 s (read-only here)").assertExists()
        rule.onNodeWithText("Deluge runs libtorrent 2.0.11.0, which ignores these cache settings. They are shown only.").assertExists()
        rule.onNodeWithText("Change disk cache").assertDoesNotExist()
        assertTrue(daemon.writes.isEmpty())
    }

    private fun reviewThirtyTwoMiB(daemon: Daemon) {
        rule.setContent {
            ChunksTheme { NativeDiskCacheSettings("Studio", "Transmission", ClientDiskCacheEditor(daemon, 2, 0)) { daemon.nativeDiskCache() } }
        }
        waitForText("Disk cache · 4 MiB")
        rule.onNodeWithText("Change disk cache").performClick()
        rule.onNodeWithText("New disk cache (MiB)").performTextInput("32")
        rule.onNodeWithText("Review value").performClick()
        rule.onNodeWithText("Apply change").assertExists()
    }

    @Test fun twoActivationsOfOneConfirmationSendOneWrite() {
        val daemon = Daemon(NativeDiskCache(mapOf(DiskCacheField.CACHE_SIZE to 4 * 1024L), sizeStepKiB = 1024))
        reviewThirtyTwoMiB(daemon)
        val held = CompletableDeferred<Unit>()
        daemon.hold = held
        // No frame between the two activations (as with TalkBack or keyboard activation): both
        // invoke the same, not yet recomposed, confirmation.
        rule.mainClock.autoAdvance = false
        val apply = rule.onNodeWithText("Apply change")
        apply.performSemanticsAction(SemanticsActions.OnClick)
        apply.performSemanticsAction(SemanticsActions.OnClick)
        rule.mainClock.autoAdvance = true
        daemon.hold = null
        held.complete(Unit)
        waitForText("Changed: the client now reports the new disk cache.")
        waitForText("Disk cache · 32 MiB")
        assertEquals(listOf(DiskCacheField.CACHE_SIZE to DiskCacheTarget.Value(32 * 1024L)), daemon.writes)
    }

    @Test fun aCredentialChangeDuringTheHeldFreshReadRefusesTheWrite() {
        val daemon = Daemon(NativeDiskCache(mapOf(DiskCacheField.CACHE_SIZE to 4 * 1024L), sizeStepKiB = 1024))
        reviewThirtyTwoMiB(daemon)
        val held = CompletableDeferred<Unit>()
        daemon.hold = held
        rule.onNodeWithText("Apply change").performClick()
        RemoteCredentialLock.invalidate() // another Connect, Forget or account change
        daemon.hold = null
        held.complete(Unit)
        waitForText("No change sent: The selected connection changed; nothing was written.")
        assertTrue(daemon.writes.isEmpty())
        waitForText("Disk cache · 4 MiB")
    }

    @Test fun aCredentialChangeBeforeTheRenderedConfirmationIsInvokedRefusesTheWrite() {
        val daemon = Daemon(NativeDiskCache(mapOf(DiskCacheField.CACHE_SIZE to 4 * 1024L), sizeStepKiB = 1024))
        reviewThirtyTwoMiB(daemon)
        // No recomposition between the change and the activation: the old confirmation's callback runs.
        rule.mainClock.autoAdvance = false
        val apply = rule.onNodeWithText("Apply change")
        RemoteCredentialLock.invalidate()
        apply.performSemanticsAction(SemanticsActions.OnClick)
        rule.mainClock.autoAdvance = true
        waitForText("No change sent: The selected connection changed; nothing was written.")
        assertTrue(daemon.writes.isEmpty())
    }
}
