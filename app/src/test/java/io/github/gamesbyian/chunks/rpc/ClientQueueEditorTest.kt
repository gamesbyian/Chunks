package io.github.gamesbyian.chunks.rpc

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Queue limits through the shared edit workflow; native wire shapes are covered by real-daemon interop. */
class ClientQueueEditorTest {
    private val transmission = NativeQueue(null, NativeQueue.Limit(true, 5), NativeQueue.Limit(false, 10), null)
    private val qbittorrent = NativeQueue(true, NativeQueue.Limit(true, 3), NativeQueue.Limit(true, 3), NativeQueue.Limit(true, 5))

    private class Daemon(var value: NativeQueue, val sideEffect: ((NativeQueue) -> NativeQueue)? = null) : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        val writes = mutableListOf<Pair<QueueField, QueueTarget>>()
        override suspend fun nativeQueue() = value
        override suspend fun setNativeQueue(reviewed: NativeQueue, field: QueueField, target: QueueTarget) {
            writes += field to target
            if (target is QueueTarget.Switch) {
                value = (if (field == QueueField.EXEMPT_SLOW) value.copy(exemptSlow = target.on) else value.copy(queueing = target.on)).let { sideEffect?.invoke(it) ?: it }
                return
            }
            val limit = when (target) {
                QueueTarget.Unlimited -> NativeQueue.Limit(false, -1)
                is QueueTarget.Slots -> NativeQueue.Limit(true, target.count)
                is QueueTarget.StoredSlots, is QueueTarget.Threshold, is QueueTarget.Minutes, is QueueTarget.Switch -> error("handled above")
            }
            value = when (field) {
                QueueField.DOWNLOADS -> value.copy(downloads = limit)
                QueueField.SEEDS -> value.copy(seeds = limit)
                QueueField.TOTAL -> value.copy(total = limit)
                QueueField.CHECKING -> value.copy(checking = limit)
                QueueField.SLOW_DOWNLOAD, QueueField.SLOW_UPLOAD, QueueField.SLOW_SECONDS -> error("unexpected threshold")
                QueueField.STALLED_MINUTES, QueueField.QUEUEING, QueueField.EXEMPT_SLOW -> error("handled above")
            }.let { sideEffect?.invoke(it) ?: it }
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

    @Test fun exemptionRequiresFreshIntervalAndAnIndependentSwitch() = runBlocking {
        val field = QueueField.EXEMPT_SLOW
        val before = transmission.copy(exemptSlow = false, stalledMinutes = 30L)
        val daemon = Daemon(before)
        val editor = ClientQueueEditor(daemon, 1, 0)
        val on = QueueTarget.Switch(true)
        assertTrue(editor.apply(transmission, field, on) is SettingEditOutcome.Refused)
        assertTrue(editor.apply(before, field, QueueTarget.Slots(1)) is SettingEditOutcome.Refused)
        daemon.value = before.copy(stalledMinutes = 15L)
        assertTrue(editor.apply(before, field, on) is SettingEditOutcome.ChangedSinceReview)
        assertTrue(daemon.writes.isEmpty())
        assertTrue(editor.apply(daemon.value, field, on) is SettingEditOutcome.Verified)
        assertEquals(before.copy(exemptSlow = true, stalledMinutes = 15L), daemon.value)
        assertFalse(ClientQueueEditor.unchangedExcept(before, daemon.value, field))
    }

    @Test fun representabilityFollowsEachClientsQueueShape() {
        // Transmission has per-queue switches: off instead of zero, and no overall limit.
        assertNotNull(ClientQueueEditor.representable(transmission, QueueField.DOWNLOADS, QueueTarget.Slots(0)))
        assertNull(ClientQueueEditor.representable(transmission, QueueField.DOWNLOADS, QueueTarget.Slots(1)))
        assertNotNull(ClientQueueEditor.representable(transmission, QueueField.TOTAL, QueueTarget.Slots(4)))
        assertNull(ClientQueueEditor.representable(qbittorrent, QueueField.TOTAL, QueueTarget.Slots(0)))
        assertNotNull(ClientQueueEditor.representable(qbittorrent, QueueField.SEEDS,
            QueueTarget.Slots(ClientQueueEditor.MAX_SLOTS + 1)))
        assertNull(ClientQueueEditor.representable(qbittorrent, QueueField.SEEDS, QueueTarget.Unlimited))
    }

    @Test fun theCheckingLimitTakesOnlyCountsItsClientAcceptsAndOnlyWhereItExists() = runBlocking {
        val checking = qbittorrent.copy(checking = NativeQueue.Limit(true, 1))
        assertNotNull(ClientQueueEditor.representable(qbittorrent, QueueField.CHECKING, QueueTarget.Slots(2)))
        assertNotNull(ClientQueueEditor.representable(transmission, QueueField.CHECKING, QueueTarget.Slots(2)))
        assertNull(ClientQueueEditor.representable(checking, QueueField.CHECKING, QueueTarget.Slots(2)))
        assertNotNull(ClientQueueEditor.representable(checking, QueueField.CHECKING, QueueTarget.Slots(0)))
        assertNotNull(ClientQueueEditor.representable(checking, QueueField.CHECKING, QueueTarget.Unlimited))
        assertNotNull(ClientQueueEditor.representable(checking, QueueField.CHECKING,
            QueueTarget.Slots(ClientQueueEditor.MAX_SLOTS + 1)))
        assertFalse(ClientQueueEditor.present(qbittorrent, QueueField.CHECKING))
        assertTrue(ClientQueueEditor.present(checking, QueueField.CHECKING))
        // Another limit's edit must not move the checking limit, nor make it appear or vanish.
        assertFalse(ClientQueueEditor.unchangedExcept(checking,
            checking.copy(checking = NativeQueue.Limit(true, 4)), QueueField.TOTAL))
        assertFalse(ClientQueueEditor.unchangedExcept(checking, qbittorrent, QueueField.TOTAL))
        val daemon = Daemon(checking)
        val outcome = ClientQueueEditor(daemon, readbackAttempts = 2, readbackDelayMillis = 0)
            .apply(checking, QueueField.CHECKING, QueueTarget.Slots(3))
        assertEquals(SettingEditOutcome.Verified(checking.copy(checking = NativeQueue.Limit(true, 3))), outcome)
        assertEquals(listOf(QueueField.CHECKING to QueueTarget.Slots(3)), daemon.writes)
        val refused = ClientQueueEditor(Daemon(checking), readbackAttempts = 2, readbackDelayMillis = 0)
            .apply(checking, QueueField.CHECKING, QueueTarget.Unlimited)
        assertTrue(refused is SettingEditOutcome.Refused)
    }

    @Test fun theMasterSwitchTakesOnlyOnOrOffAndOnlyWhereTheClientHasOne() {
        assertNull(ClientQueueEditor.representable(qbittorrent, QueueField.QUEUEING, QueueTarget.Switch(false)))
        assertNotNull(ClientQueueEditor.representable(qbittorrent, QueueField.QUEUEING, QueueTarget.Slots(3)))
        assertNotNull(ClientQueueEditor.representable(qbittorrent, QueueField.DOWNLOADS, QueueTarget.Switch(true)))
        assertNotNull(ClientQueueEditor.representable(transmission, QueueField.QUEUEING, QueueTarget.Switch(true)))
        assertTrue(ClientQueueEditor.satisfies(qbittorrent, QueueField.QUEUEING, QueueTarget.Switch(true)))
        assertFalse(ClientQueueEditor.unchangedExcept(qbittorrent, qbittorrent.copy(queueing = false), QueueField.DOWNLOADS))
        assertTrue(ClientQueueEditor.unchangedExcept(qbittorrent, qbittorrent.copy(queueing = false), QueueField.QUEUEING))
    }

    @Test fun unlimitedIsSatisfiedByAnOffQueueAndKeepsTheSavedSize() {
        assertTrue(ClientQueueEditor.satisfies(transmission, QueueField.SEEDS, QueueTarget.Unlimited))
        assertFalse(ClientQueueEditor.satisfies(transmission, QueueField.SEEDS, QueueTarget.Slots(10)))
        assertTrue(ClientQueueEditor.satisfies(transmission, QueueField.DOWNLOADS, QueueTarget.Slots(5)))
    }

    @Test fun oneVerifiedWriteAndNoWriteWhenAlreadySatisfied() = runBlocking {
        val daemon = Daemon(qbittorrent)
        val editor = ClientQueueEditor(daemon, readbackAttempts = 2, readbackDelayMillis = 0)
        val outcome = editor.apply(qbittorrent, QueueField.TOTAL, QueueTarget.Slots(9))
        assertEquals(SettingEditOutcome.Verified(qbittorrent.copy(total = NativeQueue.Limit(true, 9))), outcome)
        assertEquals(SettingEditOutcome.Unchanged(daemon.value),
            editor.apply(daemon.value, QueueField.TOTAL, QueueTarget.Slots(9)))
        assertEquals(1, daemon.writes.size)
    }

    @Test fun aSideEffectOnTheMasterSwitchIsPendingNotVerified() = runBlocking {
        val daemon = Daemon(qbittorrent) { it.copy(queueing = false) }
        val outcome = ClientQueueEditor(daemon, readbackAttempts = 2, readbackDelayMillis = 0)
            .apply(qbittorrent, QueueField.DOWNLOADS, QueueTarget.Slots(4))
        assertTrue(outcome is SettingEditOutcome.Pending)
    }

    @Test fun aChangedClientIsNotWritten() = runBlocking {
        val daemon = Daemon(qbittorrent.copy(seeds = NativeQueue.Limit(true, 1)))
        val outcome = ClientQueueEditor(daemon).apply(qbittorrent, QueueField.DOWNLOADS, QueueTarget.Slots(4))
        assertEquals(SettingEditOutcome.ChangedSinceReview(daemon.value), outcome)
        assertTrue(daemon.writes.isEmpty())
    }
}
