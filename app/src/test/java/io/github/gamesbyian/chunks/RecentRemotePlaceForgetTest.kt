package io.github.gamesbyian.chunks

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecentRemotePlaceForgetTest {
    @Test fun forgettingOneAccountRemovesItsFoldersAndKeepsAnothers() {
        val store = RecentRemotePlaceStore(ApplicationProvider.getApplicationContext())
        for (scope in listOf("first", "second")) {
            assertTrue(store.recordVerifiedCustom(scope, "/srv/$scope"))
            assertTrue(store.replacePin(scope, null, "/srv/$scope") { true })
            assertTrue(store.setSavedDefault(scope, "/srv/default"))
        }
        assertTrue(store.forgetAccount("first"))
        assertEquals(emptyList<String>(), store.places("first"))
        assertNull(store.pinned("first"))
        assertNull(store.savedDefault("first"))
        assertEquals(listOf("/srv/second"), store.places("second"))
        assertEquals("/srv/second", store.pinned("second"))
        assertEquals("/srv/default", store.savedDefault("second"))
    }
}
