package io.github.gamesbyian.chunks

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StoppedMemberInstrumentedTest {
    @get:Rule val temp = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.filesDir)

    @Test fun v1() = StoppedMemberFixture.run(temp, 1)
    @Test fun pureV2() = StoppedMemberFixture.run(temp, 2)
    @Test fun activeHybridSeed() = StoppedMemberFixture.run(temp, 3, activeSeed = true)
    @Test fun hybrid() = StoppedMemberFixture.run(temp, 3)
}
