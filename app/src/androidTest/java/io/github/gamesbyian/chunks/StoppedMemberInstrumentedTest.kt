package io.github.gamesbyian.chunks

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StoppedMemberInstrumentedTest {
    @get:Rule val temp = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.filesDir)

    /** These engines never feed the app's own list read, so clear what an earlier test left waiting for one. */
    @Before fun settleTheSharedFence() {
        val fence = LocalMutationFence.revision
        assertTrue("An earlier test left a command running", fence.acceptObservation(fence.snapshot(), emptyList<Any>()))
    }

    @Test fun v1() = StoppedMemberFixture.run(temp, 1)
    @Test fun pureV2() = StoppedMemberFixture.run(temp, 2)
    @Test fun activeHybridSeed() = StoppedMemberFixture.run(temp, 3, activeSeed = true)
    @Test fun hybrid() = StoppedMemberFixture.run(temp, 3)
}
