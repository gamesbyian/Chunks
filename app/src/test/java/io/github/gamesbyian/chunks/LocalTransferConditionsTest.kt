package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalTransferConditionsTest {
    @Test fun conditionsUseCurrentAndroidFactsAndTheExactBatteryThreshold() {
        val selected = LocalTransferConditions(true, true, true, 25)
        assertTrue(selected.unmet(DeviceTransferConditions(true, true, true, 25)).isEmpty())
        assertEquals(listOf("an unmetered connection", "battery at 25% or higher"),
            selected.unmet(DeviceTransferConditions(true, false, true, 24)))
        assertEquals(listOf("Wi-Fi", "an unmetered connection", "charging", "battery at 25% or higher"),
            selected.unmet(DeviceTransferConditions(null, null, null, null)))
        assertTrue(LocalTransferConditions().unmet(DeviceTransferConditions(null, null, null, null)).isEmpty())
    }

    @Test fun uncertainPauseIsSentOnceUntilConditionsRecover() {
        val active = job("active", "generation-1")
        val held = active.copy(stopped = true)
        val owner = LocalConditionPauses()
        var sends = 0
        val pause: (LocalTransferStatus) -> LocalCommandOutcome = {
            sends++
            LocalCommandOutcome.UNCERTAIN
        }
        assertEquals(LocalConditionPauses.Receipt(0, 1), owner.observe(listOf(active), { false }, { active }, pause))
        owner.observe(listOf(active), { false }, { active }, pause)
        owner.observe(listOf(held), { false }, { held }, pause)
        owner.observe(listOf(active), { false }, { active }, pause)
        assertEquals(1, sends)
        owner.observe(listOf(active), { true }, { active }, pause)
        owner.observe(listOf(active), { false }, { active }, pause)
        assertEquals(2, sends)
    }

    @Test fun freshExactGenerationAndUnmetConditionAreRequiredBeforePause() {
        val active = job("active", "generation-1")
        val owner = LocalConditionPauses()
        val pause: (LocalTransferStatus) -> LocalCommandOutcome = {
            throw AssertionError("Pause must be refused before dispatch")
        }
        owner.observe(listOf(active), { false }, { active.copy(nativeReviewToken = "replacement") }, pause)
        owner.observe(listOf(active), { false }, { active.copy(stopped = true) }, pause)
        owner.observe(listOf(active.copy(stopsAfterCheck = true)), { false }, { active }, pause)
        var evaluation = 0
        owner.observe(listOf(active), { evaluation++ > 0 }, { active }, pause)
        owner.observe(listOf(active), { null }, { active }, pause)
    }

    private fun job(hash: String, generation: String) = LocalTransferStatus(
        infoHash = hash, name = "Fixture", state = LocalTransferState.DOWNLOADING, stopped = false,
        progressPpm = 123, wantedBytes = 10_000, doneBytes = 50, payloadDownloadedBytes = 50,
        payloadUploadedBytes = 0, peers = 1, savePath = "/fixture", error = null, nativeReviewToken = generation
    )
}
