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

    @Test fun interruptedCountsAreSeparateFromReceiptsAndCannotAuthorizeHandoffs() {
        val now = 1_800_000_000_000L
        val store = LocalCompletionHistoryStore(context)
        val a = java.util.UUID.randomUUID().toString()
        val b = java.util.UUID.randomUUID().toString()
        val c = java.util.UUID.randomUUID().toString()
        val waiting = LocalCompletionHistoryStore.Checkpoint(a, now, 3)
        assertTrue(store.clear())
        assertTrue(store.append(emptyList(), now, checkpoint = waiting))
        assertTrue(store.earlierWatches(a, now).isEmpty())
        val reopened = LocalCompletionHistoryStore(context)
        assertEquals(listOf(waiting), reopened.earlierWatches(b, now))
        assertTrue(reopened.read(now).isEmpty())
        assertTrue(reopened.earlierWatches(b, now - 1).isEmpty())
        assertTrue(reopened.earlierWatches(b, now + LocalCompletionHistoryStore.RETENTION_MS + 1).isEmpty())
        val next = LocalCompletionHistoryStore.Checkpoint(b, now + 1, 1)
        assertTrue(reopened.append(emptyList(), now + 1, checkpoint = next))
        assertEquals(listOf(waiting), reopened.earlierWatches(b, now + 1))
        assertEquals(listOf(next), reopened.earlierWatches(c, now + 1))
        val done = receipt(2, now + 2, LocalCompletionWatches.Outcome.CANCELLED)
        assertTrue(reopened.append(listOf(done), now + 2, checkpoint = next.copy(count = 0)))
        assertEquals(listOf(done), reopened.read(now + 2))
        assertEquals(listOf(waiting), reopened.earlierWatches(c, now + 2))
        assertTrue(reopened.clear())
        assertTrue(store.earlierWatches(c, now + 3).isEmpty())
    }

    @Test fun protectedLocalActivityCannotRevealOrClearPersistedReceipts() {
        val store = LocalCompletionHistoryStore(context)
        val now = System.currentTimeMillis()
        val item = receipt(1, now, LocalCompletionWatches.Outcome.DELIVERY_BLOCKED)
        val privacy = TransferPrivacyPolicyStore(context)
        val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        try {
            assertTrue(store.clear())
            val mark = LocalCompletionHistoryStore.Checkpoint(java.util.UUID.randomUUID().toString(), now, 1)
            assertTrue(store.append(listOf(item), now, checkpoint = mark))
            assertEquals(listOf(mark), LocalCompletionNotices.earlierWatches(context))
            assertEquals(listOf(item), LocalCompletionNotices.readHistory(context))
            assertTrue(privacy.setMode(scope, TransferLockMode.ONCE_PER_PROCESS, authenticatedForChange = true))
            assertNull(LocalCompletionNotices.readHistory(context))
            assertTrue(LocalCompletionNotices.earlierWatches(context).isEmpty())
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

    @Test fun reservationRequiresAnExactUnexpiredReceiptAndCannotRegress() {
        val store = LocalCompletionHistoryStore(context)
        assertTrue(store.clear())
        val now = System.currentTimeMillis()
        val item = receipt(1, now, LocalCompletionWatches.Outcome.DELIVERED)
        val pending = LocalCompletionWatches.Outcome.HANDOFF_UNCERTAIN
        val sent = LocalCompletionWatches.Outcome.HANDOFF_SUBMITTED
        assertTrue(store.append(listOf(item), now))
        assertFalse(store.transition(item, sent, now))
        assertFalse(store.transition(item, pending, now - 1))
        assertFalse(store.transition(item, pending, now + LocalCompletionHistoryStore.RETENTION_MS + 1))
        assertFalse(store.transition(item.copy(recordedAt = now - 1), pending, now))
        assertTrue(store.transition(item, pending, now))
        assertFalse(store.transition(item, pending, now))
        assertTrue(store.transition(item.copy(outcome = pending), sent, now))
        assertFalse(store.transition(item.copy(outcome = sent), pending, now))
        assertFalse(store.append(listOf(item), now))
        assertEquals(listOf(item.copy(outcome = sent)), store.read(now))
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

    private fun receipt(id: Long, time: Long, outcome: LocalCompletionWatches.Outcome) =
        LocalCompletionHistoryStore.Receipt("00000000-0000-0000-0000-000000000000.$id", time, outcome)
}
