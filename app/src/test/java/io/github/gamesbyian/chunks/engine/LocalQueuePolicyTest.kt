package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.QueuePolicyDraft
import org.junit.Assert.*
import org.junit.Test

class LocalQueuePolicyTest {
    @Test fun rejectsInvalidRatesAndDelaysBeforeDispatch() {
        val draft = QueuePolicyDraft(LocalQueuePolicy())
        for (bad in listOf("", "01", "-1", "1048577", "999999999999", " 5")) {
            assertNull(draft.copy(down = bad).target())
            assertNull(draft.copy(up = bad).target())
        }
        for (bad in listOf("0", "4", "601", "5.5")) assertNull(draft.copy(delay = bad).target())
        for (bad in listOf("0", "1", "301", "02", "3.5")) assertNull(draft.copy(interval = bad).target())
        for (bad in listOf("0", "63", "1025", "064", "1.5")) assertNull(draft.copy(blocks = bad).target())
        assertEquals(1024, draft.copy(blocks = "1024").target()?.checkingBlocks)
        assertEquals(300, draft.copy(interval = "300").target()?.intervalSeconds)
        assertEquals(LocalQueuePolicy(), draft.target())
        assertEquals(LocalQueuePolicy(true, 0, 1048576, 600), QueuePolicyDraft(true, "0", "1048576", "600").target())
    }

    @Test fun startupReadsBackEachSettingAndKeepsCountPolicyIndependent() {
        DesktopLibtorrent.ensureLoaded()
        for (policy in listOf(LocalQueuePolicy(true, 0, 8192, 5, 2, 64),
            LocalQueuePolicy(checkingBlocks = 1024), LocalQueuePolicy())) {
            LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
                queuePolicy = policy, countSlowTransfers = policy.preferSeeds)).use { engine ->
                assertNull(engine.queuePolicy())
                engine.start()
                assertEquals(policy, engine.queuePolicy())
                assertEquals(!policy.preferSeeds, engine.queueActivity()?.ignoreSlow)
            }
        }
    }
}
