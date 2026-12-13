package io.github.gamesbyian.chunks

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class RobolectricSdkDefaultTest {
    @Test fun anUnconfiguredTestUsesThePinnedRuntime() {
        assertEquals(35, Build.VERSION.SDK_INT)
    }

    @Test
    @Config(sdk = [29])
    fun anExplicitSdkStillSelectsTheIndependentOlderRuntime() {
        assertEquals(29, Build.VERSION.SDK_INT)
    }
}
