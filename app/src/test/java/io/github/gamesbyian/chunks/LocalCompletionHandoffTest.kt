package io.github.gamesbyian.chunks

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import org.robolectric.Shadows.shadowOf
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.LocalCompletionWatches.Outcome
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalCompletionHandoffTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val notices = LocalCompletionNotices
    private val target = CompletionRecipient(ComponentName("example.app", "example.app.Editor"), 123, 456, 2, setOf("key"))

    private fun finish(optIn: Boolean = true, posted: Boolean = true): LocalCompletionHistoryStore.Receipt {
        assertTrue(notices.clearHistory(context))
        val row = LocalTransferStatus(
            infoHash = "b".repeat(40), name = "private fixture", state = LocalTransferState.DOWNLOADING,
            stopped = false, progressPpm = 250_000, wantedBytes = 32, doneBytes = 8,
            payloadDownloadedBytes = 8, payloadUploadedBytes = 0, peers = 1, savePath = "/private-fixture",
            error = null, nativeReviewToken = "private-token"
        )
        val files = listOf(1)
        assertTrue(notices.watches.watch(row, files, LocalCompletionWatches.Rule("Private name", offerHandoff = optIn)))
        val ready = row.copy(state = LocalTransferState.SEEDING, progressPpm = 1_000_000, doneBytes = 32)
        notices.watches.observe(listOf(ready), { LocalCompletionObservation(ready, files, true) }) { posted }
        notices.publishHistory(context)
        return LocalCompletionHistoryStore(context).read().single()
    }

    @Test fun discoveryRejectsPrivateUnsignedPermissionGatedAndWrongTypeActivities() {
        installCompletionRecipient(context, "private", exported = false)
        installCompletionRecipient(context, "unsigned", signed = false)
        installCompletionRecipient(context, "protected", permission = "some.permission")
        installCompletionRecipient(context, "media", type = "image/png")
        val valid = installCompletionRecipient(context, "valid")
        assertEquals(listOf(valid), completionRecipients(context).map { it.component })
    }

    @Test fun exactExplicitRedactedTextAfterReservationOnlyOnce() = runBlocking {
        val receipt = finish()
        val intents = mutableListOf<Intent>()
        repeat(2) {
            submitCompletionHandoff(context, receipt, target, { true }, { listOf(target) }) {
                assertEquals(Outcome.HANDOFF_UNCERTAIN, LocalCompletionHistoryStore(context).read().single().outcome)
                intents.add(it)
            }
        }
        val intent = intents.single()
        assertEquals(target.component, intent.component)
        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals("text/plain", intent.type)
        assertEquals(setOf(Intent.EXTRA_TEXT), intent.extras!!.keySet())
        assertEquals("Selected files verified complete on this device. Notice time: ${java.time.Instant.ofEpochMilli(receipt.recordedAt)}",
            intent.getStringExtra(Intent.EXTRA_TEXT))
        assertNull(intent.data)
        assertNull(intent.clipData)
        assertEquals(0, intent.flags)
        notices.publishHistory(context)
        assertEquals(Outcome.HANDOFF_SUBMITTED, LocalCompletionHistoryStore(context).read().single().outcome)
        assertFalse(notices.pendingHandoff(receipt))
    }

    @Test fun noAuthorityFromHistoryOrBlockedNoticeOrRevokedOffer() = runBlocking {
        val ordinary = finish(optIn = false)
        val blocked = finish(posted = false)
        assertFalse(notices.pendingHandoff(blocked))
        val revoked = finish()
        assertTrue(notices.transitionHandoff(context, revoked, Outcome.HANDOFF_REVOKED))
        assertEquals(Outcome.HANDOFF_REVOKED, LocalCompletionHistoryStore(context).read().single().outcome)
        val old = finish()
        notices.watches.clearHistory()
        listOf(ordinary, blocked, revoked, old).forEach {
            submitCompletionHandoff(context, it, target, { true }, { error("No discovery") }) { error("No send") }
        }
        assertEquals(old, LocalCompletionHistoryStore(context).read().single())
    }

    @Test fun changeDuringResolutionBlocksLaunch() = runBlocking {
        for (replacement in listOf(null, target.copy(signers = setOf("other")), target.copy(updated = 999),
            target.copy(uid = 789), target.copy(version = 3))) {
            val receipt = finish()
            submitCompletionHandoff(context, receipt, target, { true }, { listOfNotNull(replacement) }) { error("Wrong app") }
            assertEquals(Outcome.HANDOFF_BLOCKED, LocalCompletionHistoryStore(context).read().single().outcome)
        }
        var current = true
        submitCompletionHandoff(context, finish(), target, { current }, { current = false; listOf(target) }) { error("Stale") }
        assertEquals(Outcome.HANDOFF_BLOCKED, LocalCompletionHistoryStore(context).read().single().outcome)
        submitCompletionHandoff(context, finish(), target, { true }, {
            assertTrue(notices.clearHistory(context))
            listOf(target)
        }) { error("Cleared") }
        assertTrue(LocalCompletionHistoryStore(context).read().isEmpty())
    }

    @Test fun expiryClockRollbackAndLostReservationDuringResolutionPreventLaunch() = runBlocking {
        for (delta in listOf(-1L, LocalCompletionHistoryStore.RETENTION_MS + 1L)) {
            val receipt = finish()
            var clock = receipt.recordedAt
            submitCompletionHandoff(context, receipt, target, { true }, {
                clock += delta
                listOf(target)
            }, now = { clock }) { error("Outside retention") }
            assertEquals(Outcome.HANDOFF_BLOCKED, LocalCompletionHistoryStore(context).read().single().outcome)
            assertFalse(notices.pendingHandoff(receipt))
        }
        val receipt = finish()
        val store = LocalCompletionHistoryStore(context)
        submitCompletionHandoff(context, receipt, target, { true }, {
            assertTrue(notices.reservedHandoff(receipt))
            assertTrue(store.clear())
            listOf(target)
        }) { error("Only the in-memory reservation survived") }
        assertTrue(store.read().isEmpty())
    }

    @Test fun unreadableStoragePreventsAnyDispatchAndPreservesBytes() = runBlocking {
        val receipt = finish()
        val prefs = context.getSharedPreferences("chunks_local_completion_history_v1", Context.MODE_PRIVATE)
        try {
            assertTrue(prefs.edit().putString("history", "corrupt").commit())
            submitCompletionHandoff(context, receipt, target, { true }, { error("No discovery") }) { error("No send") }
            assertFalse(notices.pendingHandoff(receipt))
            assertEquals("corrupt", prefs.getString("history", null))
        } finally {
            assertTrue(notices.clearHistory(context))
        }
    }

    @Test fun competingApprovalsHaveOneDispatchOwner() = runBlocking {
        val receipt = finish()
        val launches = java.util.concurrent.atomic.AtomicInteger()
        List(8) {
            async(Dispatchers.Default) {
                submitCompletionHandoff(context, receipt, target, { true }, { listOf(target) }) {
                    launches.incrementAndGet()
                }
            }
        }.awaitAll()
        assertEquals(1, launches.get())
        assertEquals(Outcome.HANDOFF_SUBMITTED, LocalCompletionHistoryStore(context).read().single().outcome)
    }

    @Test fun privacyLockAndUncertainLaunchNeverReplay() = runBlocking {
        val privacy = TransferPrivacyPolicyStore(context)
        val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val first = finish()
        try {
            submitCompletionHandoff(context, first, target, { true }, {
                assertTrue(privacy.setMode(scope, TransferLockMode.ONCE_PER_PROCESS, authenticatedForChange = true))
                listOf(target)
            }) { error("Locked") }
        } finally {
            privacy.setMode(scope, TransferLockMode.NEVER, authenticatedForChange = true)
        }
        assertEquals(Outcome.HANDOFF_BLOCKED, LocalCompletionHistoryStore(context).read().single().outcome)
        val second = finish()
        var count = 0
        repeat(2) {
            submitCompletionHandoff(context, second, target, { true }, { listOf(target) }) {
                count++
                throw SecurityException()
            }
        }
        assertEquals(1, count)
        assertEquals(Outcome.HANDOFF_UNCERTAIN, LocalCompletionHistoryStore(context).read().single().outcome)
    }
}

internal fun installCompletionRecipient(context: Context, name: String, exported: Boolean = true, signed: Boolean = true, permission: String? = null,
    type: String = "text/plain"): ComponentName {
    val manager = shadowOf(context.packageManager)
    val component = ComponentName("fixture.$name", "fixture.$name.Editor")
    val app = ApplicationInfo().apply {
        packageName = component.packageName
        uid = 12345
        enabled = true
    }
    val activity = ActivityInfo().apply {
        this.name = component.className
        packageName = app.packageName
        applicationInfo = app
        this.exported = exported
        this.permission = permission
        enabled = true
    }
    manager.installPackage(PackageInfo().apply {
        packageName = app.packageName
        applicationInfo = app
        if (signed) signingInfo = SigningInfo().also {
            shadowOf(it).setSignatures(arrayOf(Signature(byteArrayOf(1, 2, 3))))
        }
    })
    manager.addOrUpdateActivity(activity)
    manager.addIntentFilterForActivity(component, IntentFilter(Intent.ACTION_SEND).apply {
        addCategory(Intent.CATEGORY_DEFAULT)
        addDataType(type)
    })
    return component
}
