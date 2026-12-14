package io.github.gamesbyian.chunks

import org.junit.Assert.assertEquals
import org.junit.Test

class TypedConnectStageWitnessTest {
    private val trace = TypedConnectStageWitness.Trace()
    private fun expected(stage: String, save: String = "unavailable", prior: String = "unavailable") =
        "CHUNKS_SAFE_DIAG typed-connect stage=$stage prior=$prior save=$save"

    @Test fun missingCallbackAndUnavailableObservationDiffer() {
        val baseline = trace.baseline()
        assertEquals(expected("not-observed"), trace.receipt(baseline))
        assertEquals(expected("unavailable"), trace.receipt(null))
        trace.begin().mark(TypedConnectStageWitness.Phase.CALLBACK_REFUSED)
        assertEquals(expected("callback-refused", "not-observed", "callback"), trace.receipt(baseline))
    }

    @Test fun verifiedSaveRefusalSurvivesTransientPublication() {
        val baseline = trace.baseline()
        val attempt = trace.begin()
        attempt.mark(TypedConnectStageWitness.Phase.VERIFIED)
        attempt.mark(TypedConnectStageWitness.Phase.SAVE_REFUSED)
        attempt.mark(TypedConnectStageWitness.Phase.TRANSIENT_PUBLISHED)
        assertEquals(expected("transient-published", "save-refused", "save-refused"), trace.receipt(baseline))
    }

    @Test fun oldCallbackCannotOverwriteNewAttemptAndMultipleCallbacksAreAmbiguous() {
        val baseline = trace.baseline()
        val old = trace.begin()
        val nextBaseline = trace.baseline()
        val current = trace.begin()
        current.mark(TypedConnectStageWitness.Phase.VERIFYING)
        old.mark(TypedConnectStageWitness.Phase.SAVED_PUBLISHED)
        assertEquals(expected("ambiguous"), trace.receipt(baseline))
        assertEquals(expected("verifying", "not-observed", "callback"), trace.receipt(nextBaseline))
    }

    @Test fun acceptedSaveAndTimeoutRemainDistinct() {
        val baseline = trace.baseline()
        val attempt = trace.begin()
        attempt.mark(TypedConnectStageWitness.Phase.SAVE_ACCEPTED)
        attempt.mark(TypedConnectStageWitness.Phase.SAVED_PUBLISHED)
        assertEquals(expected("saved-published", "save-accepted", "save-accepted"), trace.receipt(baseline))
        val nextBaseline = trace.baseline()
        val timed = trace.begin()
        timed.mark(TypedConnectStageWitness.Phase.VERIFYING)
        timed.mark(TypedConnectStageWitness.Phase.TIMEOUT)
        assertEquals(expected("timeout", "not-observed", "verifying"), trace.receipt(nextBaseline))
    }
}
