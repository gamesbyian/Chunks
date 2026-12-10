package io.github.gamesbyian.chunks

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalCompletionHistoryStoreTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test fun terminalReceiptsSurviveReopeningAndStayUniqueBoundedAndRedacted() {
        val now = 1_800_000_000_000L
        val store = LocalCompletionHistoryStore(context)
        assertTrue(store.clear())
        val active = (1L..40L).map { number ->
            receipt(number, now - (40L - number) * 1000L, LocalCompletionWatches.Outcome.DELIVERED)
        }
        val expired = receipt(41, now - LocalCompletionHistoryStore.RETENTION_MS - 1,
            LocalCompletionWatches.Outcome.STOPPED)
        assertTrue(store.append(active + expired, now))
        val reopened = LocalCompletionHistoryStore(context)
        val kept = reopened.read(now)
        assertEquals(active.takeLast(32).reversed(), kept)
        assertFalse(reopened.append(active, now))
        val preference = context.getSharedPreferences("chunks_local_completion_history_v1", Context.MODE_PRIVATE)
        val raw = preference.getString("history", null).orEmpty()
        assertTrue(raw.contains("DELIVERED"))
        listOf("hash", "path", "password", "generation", "selected", "WATCHING").forEach { forbidden ->
            assertFalse(raw.contains(forbidden, ignoreCase = true))
        }
        assertTrue(reopened.read(now + LocalCompletionHistoryStore.RETENTION_MS + 1).isEmpty())
        assertTrue(reopened.clear())
        assertTrue(LocalCompletionHistoryStore(context).read(now).isEmpty())
    }

    @Test fun protectedLocalActivityCannotRevealOrClearPersistedReceipts() {
        val store = LocalCompletionHistoryStore(context)
        val now = System.currentTimeMillis()
        val item = receipt(1, now, LocalCompletionWatches.Outcome.DELIVERY_BLOCKED)
        val privacy = TransferPrivacyPolicyStore(context)
        val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        try {
            assertTrue(store.clear())
            assertTrue(store.append(listOf(item), now))
            assertEquals(listOf(item), LocalCompletionNotices.readHistory(context))
            assertTrue(privacy.setMode(scope, TransferLockMode.ONCE_PER_PROCESS, authenticatedForChange = true))
            assertNull(LocalCompletionNotices.readHistory(context))
            assertFalse(LocalCompletionNotices.clearHistory(context))
            assertTrue(privacy.setMode(scope, TransferLockMode.NEVER, authenticatedForChange = true))
            assertEquals(listOf(item), LocalCompletionNotices.readHistory(context))
            assertTrue(LocalCompletionNotices.clearHistory(context))
            assertTrue(store.read(now).isEmpty())
        } finally {
            privacy.setMode(scope, TransferLockMode.NEVER, authenticatedForChange = true)
            store.clear()
        }
    }

    @Test fun cachedReceiptStillRequiresAWriteAfterAnUnconfirmedCommit() {
        val backing = context.getSharedPreferences("completion-history-retry-test", Context.MODE_PRIVATE)
        assertTrue(backing.edit().clear().commit())
        var attempts = 0
        val simulated = object : SharedPreferences by backing {
            override fun edit(): SharedPreferences.Editor {
                val delegate = backing.edit()
                return object : SharedPreferences.Editor by delegate {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        delegate.putString(key, value)
                        return this
                    }

                    override fun commit(): Boolean {
                        attempts++
                        val saved = delegate.commit()
                        return saved && attempts > 1
                    }
                }
            }
        }
        val wrapped = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = simulated
        }
        val store = LocalCompletionHistoryStore(wrapped)
        val now = System.currentTimeMillis()
        val item = receipt(1, now, LocalCompletionWatches.Outcome.DELIVERED)
        assertThrows(java.io.IOException::class.java) { store.append(listOf(item), now) }
        assertEquals(listOf(item), store.read(now))
        assertTrue(store.append(listOf(item), now, retryUnconfirmedWrite = true))
        assertEquals(2, attempts)
        assertEquals(listOf(item), store.read(now))
    }

    @Test fun interruptedSubmissionIsReadableAndItsAcknowledgementReplacesOnlyThatReceipt() {
        val now = 1_800_000_000_000L
        val store = LocalCompletionHistoryStore(context)
        assertTrue(store.clear())
        val completed = receipt(1L, now, LocalCompletionWatches.Outcome.DELIVERED)
        val interrupted = receipt(2L, now, LocalCompletionWatches.Outcome.SUBMISSION_UNVERIFIED)
        assertTrue(store.append(listOf(completed, interrupted), now))
        val reopened = LocalCompletionHistoryStore(context)
        assertEquals(listOf(completed, interrupted), reopened.read(now))
        val acknowledged = interrupted.copy(recordedAt = now + 1, outcome = LocalCompletionWatches.Outcome.DELIVERED)
        assertTrue(reopened.append(listOf(acknowledged), now + 1))
        assertFalse(reopened.append(listOf(interrupted), now + 1))
        assertEquals(listOf(acknowledged, completed), reopened.read(now + 1))
    }

    @Test fun savedTemplateRetainsConditionsAndCarriesNoActiveWatchAcrossReload() {
        val store = LocalCompletionHistoryStore(context)
        val rule = LocalCompletionWatches.Rule("Charging or Wi-Fi", requireCharging = true, requireWifi = true,
            match = LocalCompletionWatches.Rule.Match.ANY, minimumBatteryPercent = 30, offerAndroidApp = true)
        assertTrue(store.saveTemplate(rule))
        assertTrue(store.saveTemplate(rule))
        val reopened = LocalCompletionHistoryStore(context)
        val template = reopened.templates().single()
        assertEquals(rule, template.rule)
        assertTrue(LocalCompletionWatches().centre.value.isEmpty())
        val raw = context.getSharedPreferences("chunks_local_completion_history_v1", Context.MODE_PRIVATE)
            .getString("templates", null).orEmpty()
        assertFalse(listOf("path", "nativeReviewToken", "infoHash", "WATCHING").any { it in raw })
        assertTrue(reopened.clear())
        assertEquals(listOf(template), reopened.templates())
        assertTrue(reopened.deleteTemplate(template))
        assertFalse(reopened.deleteTemplate(template))
        assertTrue(LocalCompletionHistoryStore(context).templates().isEmpty())
    }

    @Test fun portableTemplateCommitRequiresTheReviewedRosterAndCurrentPrivacyPermission() {
        val store = LocalCompletionHistoryStore(context)
        val incoming = PortableSetupRuleTemplate.from(LocalCompletionWatches.Rule.DEFAULT)
        val before = store.templates()
        assertFalse(LocalCompletionNotices.importTemplates(context, before, listOf(incoming)) { false })
        val other = LocalCompletionWatches.Rule("Added after review", requireWifi = true)
        assertTrue(LocalCompletionNotices.saveTemplate(context, other))
        assertFalse(LocalCompletionNotices.importTemplates(context, before, listOf(incoming)) { true })
        assertEquals(listOf(other), store.templates().map { it.rule })
        val current = store.templates()
        assertTrue(LocalCompletionNotices.importTemplates(context, current, listOf(incoming)) { true })
        assertEquals(listOf(other, incoming.disabledTemplate()), LocalCompletionHistoryStore(context).templates().map { it.rule })
        assertTrue(LocalCompletionNotices.watches.centre.value.isEmpty())
    }

    private fun receipt(id: Long, time: Long, outcome: LocalCompletionWatches.Outcome) =
        LocalCompletionHistoryStore.Receipt("00000000-0000-0000-0000-000000000000.$id", time, outcome)
}
