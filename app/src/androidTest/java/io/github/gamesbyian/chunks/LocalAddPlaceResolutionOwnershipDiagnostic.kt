package io.github.gamesbyian.chunks

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** A controlled negative for the former Local Add caller's withContext(IO) boundary. */
@RunWith(AndroidJUnit4::class)
class LocalAddPlaceResolutionOwnershipDiagnostic {
    @Test fun cancelledResolverCannotPublishAResolvedPlace() = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val name = "local-place-resolver-owner-${UUID.randomUUID()}"
        val keys = target.getSharedPreferences(name, Context.MODE_PRIVATE)
        val sentinel = "preexisting-resolution"
        assertTrue(keys.edit().putString("default-kind", LocalPlaceKind.APP_STORAGE.key)
            .putString("resolved-root", sentinel).commit())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val guarded = object : SharedPreferences by keys {
            override fun getString(key: String?, defValue: String?): String? {
                val value = keys.getString(key, defValue)
                if (key == "default-kind") {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS)) { "Owner did not release the held resolution" }
                }
                return value
            }
        }
        val context = object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                check(name == "local-download-place")
                return guarded
            }
        }
        try {
            val owner = launch {
                withContext(Dispatchers.IO) { LocalDownloadPlaces.resolve(context) }
            }
            try {
                val held = withContext(Dispatchers.IO) { entered.await(10, TimeUnit.SECONDS) }
                assertTrue("The real resolver must read its saved choice before retirement", held)
                owner.cancel()
            } finally {
                release.countDown()
            }
            withTimeout(10_000) { owner.join() }
            assertTrue("The resolver owner must be retired", owner.isCancelled)
            val retiredValue = keys.getString("resolved-root", null)
            val exactPlace = requireNotNull(target.getExternalFilesDir("Downloads")).absolutePath
            val active = withContext(Dispatchers.IO) { LocalDownloadPlaces.resolve(context) }
            assertTrue("The active resolver must verify and publish the exact app-folder Place",
                active.selected?.root?.absolutePath == exactPlace && keys.getString("resolved-root", null) == exactPlace)
            assertTrue("Inspect only an unchanged or exact app-folder resolution",
                retiredValue == sentinel || retiredValue == exactPlace)
            assertTrue("A retired Local Add resolver published its exact resolved Place", retiredValue == sentinel)
        } finally {
            release.countDown()
            target.deleteSharedPreferences(name)
        }
    }
}
