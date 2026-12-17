package io.github.gamesbyian.chunks

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith

/** O108 on the installed Android native library: WebRTC bytes through WSS signaling on loopback. */
@RunWith(AndroidJUnit4::class)
class LocalBrowserSharingInstrumentedTest {
    @Test fun runningPublicTransferReachesAWebRtcPeerThroughWssSignaling() {
        val parent = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val temp = org.junit.rules.TemporaryFolder.builder().parentFolder(parent).assureDeletion().build()
        temp.create()
        try {
            io.github.gamesbyian.chunks.engine.BrowserSharingFixture.run(temp)
        } finally {
            temp.delete()
        }
    }
}
