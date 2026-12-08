package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalPeerListenPortStoreTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val file = File(context.filesDir, "local-peer-listen-port.bin")
    private val staging = File(context.filesDir, "${file.name}.new")
    private val legacy = context.getSharedPreferences("chunks-local-listen-port-v1", Context.MODE_PRIVATE)

    @After fun removeFixture() {
        staging.deleteRecursively()
        file.delete()
        legacy.edit().clear().commit()
    }

    @Test fun retainsTheConfirmedPortWhenTheNextWriteCannotBeStaged() {
        assertTrue(legacy.edit().putInt("port", 40123).commit())
        val store = LocalPeerListenPortStore(context)
        assertEquals(40123, store.read())
        assertTrue(store.save(40123, 40124))
        assertTrue(staging.mkdir())
        val blocker = File(staging, "blocker").apply { writeText("fixture") }

        assertFalse(store.save(40124, 40125))
        assertEquals(40124, LocalPeerListenPortStore(context).read())
        assertTrue(blocker.delete())
        assertTrue(staging.delete())

        assertFalse(store.save(40123, 40125))
        assertTrue(store.save(40124, 40125))
        assertEquals(40125, LocalPeerListenPortStore(context).read())
    }
}
