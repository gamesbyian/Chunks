package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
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

    private fun receipt(id: Long, time: Long, outcome: LocalCompletionWatches.Outcome) =
        LocalCompletionHistoryStore.Receipt("00000000-0000-0000-0000-000000000000.$id", time, outcome)
}
