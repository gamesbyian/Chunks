package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacySession
import io.github.gamesbyian.chunks.privacy.TransferPrivacyVisibility
import org.junit.Assert.*
import org.junit.Test

class CombinedPrivacyEvidenceTest {
    private val local = "on-this-local"
    private val alice = "chunks-rtorrent-account-v1:" + "a".repeat(64)

    private fun evidence(
        modes: Map<String, TransferLockMode>,
        policyRevision: Int = 4
    ) = CombinedPrivacyEvidence(modes.keys, policyRevision, modes)

    @Test fun privacyEvidenceMustMatchExactRosterAndPolicyRevision() {
        val current = evidence(mapOf(local to TransferLockMode.NEVER, alice to TransferLockMode.ONCE_PER_PROCESS))
        assertTrue(current.current(setOf(local, alice), 4))
        assertFalse(current.current(setOf(local), 4))
        assertFalse(current.current(setOf(local, alice), 5))
        assertFalse(CombinedPrivacyEvidence(setOf(local, alice), 4, mapOf(local to TransferLockMode.NEVER))
            .current(setOf(local, alice), 4))
    }

    @Test fun pendingOrMissingPolicyCannotRevealOptedOutOrOtherAccount() {
        val session = TransferPrivacySession { 0L }
        val current = evidence(mapOf(local to TransferLockMode.NEVER))
        assertEquals(TransferPrivacyVisibility.LOCKED, current.decision(alice, session) { true })
        assertEquals(TransferPrivacyVisibility.LOCKED, current.decision(null, session) { true })
        assertTrue(current.decision(local, session) { error("An open scope does not ask Android for credentials") }.mayShow)
    }

    @Test fun enabledPolicyNeedsExactSessionUnlockAndSecureDevice() {
        val session = TransferPrivacySession { 0L }
        val current = evidence(mapOf(alice to TransferLockMode.ONCE_PER_PROCESS))
        val locked = current.decision(alice, session) { error("An ungranted scope cannot disclose") }
        assertFalse(locked.mayShow)
        assertTrue(locked.needsSecureWindow)
        val ticket = requireNotNull(session.beginUnlock(alice))
        assertTrue(session.finishUnlock(ticket, true))
        assertFalse(current.decision(alice, session) { false }.mayShow)
        assertTrue(current.decision(alice, session) { true }.mayShow)
        session.lockNow(alice)
        assertFalse(current.decision(alice, session) { true }.mayShow)
    }

    @Test fun inconsistentStoredPolicyNeverUsesPreviouslyAuthorizedSession() {
        val session = TransferPrivacySession { 0L }
        val protected = evidence(mapOf(local to TransferLockMode.ONCE_PER_PROCESS))
        assertFalse(protected.decision(local, session) { true }.mayShow)
        assertTrue(session.finishUnlock(requireNotNull(session.beginUnlock(local)), true))
        assertTrue(protected.decision(local, session) { true }.mayShow)
        // A separate screen's persisted disable would require fresh
        // authorization; the combined view may not silently reconfigure it.
        val stale = evidence(mapOf(local to TransferLockMode.NEVER))
        assertEquals(TransferPrivacyVisibility.LOCKED, stale.decision(local, session) { true })
    }

    @Test fun damagedPolicyOrUnavailableReadIsAlwaysLocked() {
        val session = TransferPrivacySession { 0L }
        val evidence = CombinedPrivacyEvidence(setOf(local), 3, emptyMap())
        assertEquals(TransferPrivacyVisibility.LOCKED, evidence.decision(local, session) { true })
        assertFalse(evidence.current(setOf(local), 3))
    }

    @Test fun expiredForegroundGrantIsReflectedWithoutReloadingPrivateData() {
        val session = TransferPrivacySession { 0L }
        val current = evidence(mapOf(alice to TransferLockMode.EACH_FOREGROUND_RETURN))
        assertFalse(current.decision(alice, session) { true }.mayShow)
        assertTrue(session.finishUnlock(requireNotNull(session.beginUnlock(alice)), true))
        assertTrue(current.decision(alice, session) { true }.mayShow)
        session.onBackground()
        session.onForeground()
        assertFalse(current.decision(alice, session) { true }.mayShow)
    }

    @Test fun aVisitToAnotherAppKeepsWhatIsOpenAndLocksOnlyWhatMustRelock() {
        val session = TransferPrivacySession { 0L }
        val current = evidence(mapOf(local to TransferLockMode.NEVER, alice to TransferLockMode.EACH_FOREGROUND_RETURN))
        current.decision(alice, session) { true }
        assertTrue(session.finishUnlock(requireNotNull(session.beginUnlock(alice)), true))
        session.onBackground()
        // Still the same evidence, so an editor of the open transfer is never torn down.
        assertTrue(current.current(setOf(local, alice), 4))
        assertTrue(current.decision(local, session) { true }.mayShow)
        assertFalse(current.decision(alice, session) { true }.mayShow)
    }

    @Test fun retainedListingsStayOnlyWhileTheirOwnLockIsOpen() {
        val id = io.github.gamesbyian.chunks.model.EnvironmentId("saved")
        val scope = "https://box.example/RPC2" + '\u0000' + "alice"
        val listing = mapOf(id to SavedServerListing(sourceAliasScope = scope))
        assertEquals(listing, viewableSavedListings(listing) { true })
        assertTrue(viewableSavedListings(listing) { false }.isEmpty())
        assertTrue(viewableSavedListings(mapOf(id to SavedServerListing(sourceAliasScope = "unmapped"))) { true }.isEmpty())
    }
}
