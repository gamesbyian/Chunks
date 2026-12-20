package io.github.gamesbyian.chunks.engine

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalStallRecoveryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun stalledPeerPausesOnlyAfterContinuousRequestsAndFreshConsent() {
        DesktopLibtorrent.ensureLoaded()
        StalledPeerFixture.exercise(temp)
    }
}
