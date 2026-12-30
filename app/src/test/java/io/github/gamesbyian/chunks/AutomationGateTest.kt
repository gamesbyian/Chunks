package io.github.gamesbyian.chunks

import org.junit.Assert.assertNull
import org.junit.Test

class AutomationGateTest {
    @Test fun contentionIsScopedAndAnOldReleaseCannotEndNewWork() {
        val exact = "test-exact-profile"
        val first = requireNotNull(AutomationGate.tryAcquire(exact))
        first.use {
            assertNull(AutomationGate.tryAcquire(exact))
            requireNotNull(AutomationGate.tryAcquire("test-other-profile")).close()
        }
        requireNotNull(AutomationGate.tryAcquire(exact)).use {
            first.close()
            assertNull(AutomationGate.tryAcquire(exact))
        }
        requireNotNull(AutomationGate.tryAcquire(exact)).close()
    }
}
