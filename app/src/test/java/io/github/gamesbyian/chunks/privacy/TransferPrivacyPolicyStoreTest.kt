package io.github.gamesbyian.chunks.privacy

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TransferPrivacyPolicyStoreTest {
    @Test fun failedEditNeverPublishesTheAttemptedGrantToOtherStoreReaders() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val scope = "privacy-recovery-fixture"
        val confirmed = TransferPrivacyPolicyStore(app)
        assertTrue(confirmed.setMode(scope, TransferLockMode.EVERY_ENTRY, authenticatedForChange = false))
        assertTrue(confirmed.setMethod(scope, TransferUnlockMethod.SCREEN_LOCK_ONLY, authenticatedForChange = true))
        val before = TransferPrivacyPolicyStore.revision

        fun failingStore(): TransferPrivacyPolicyStore {
            val context = object : ContextWrapper(app) {
                private var first = true

                override fun getApplicationContext(): Context = this

                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                    val preferences = app.getSharedPreferences(name, mode)
                    return object : SharedPreferences by preferences {
                        override fun edit(): SharedPreferences.Editor {
                            val delegate = preferences.edit()
                            return object : SharedPreferences.Editor by delegate {
                                override fun commit(): Boolean {
                                    // The first failed commit changes memory. The rollback also fails without restoring it.
                                    if (first) {
                                        first = false
                                        delegate.apply()
                                    }
                                    return false
                                }
                            }
                        }
                    }
                }
            }
            return TransferPrivacyPolicyStore(context)
        }

        try {
            assertFalse(failingStore().setMode(scope, TransferLockMode.NEVER, authenticatedForChange = true))
            assertEquals(TransferLockMode.EVERY_ENTRY, confirmed.mode(scope))
            assertEquals(TransferUnlockMethod.SCREEN_LOCK_ONLY, confirmed.method(scope))
            assertTrue(confirmed.confirmsSensitive(scope))
            assertEquals(setOf(TransferUnlockMethod.SCREEN_LOCK_ONLY), confirmed.sensitiveMethods(null))
            assertEquals(before, TransferPrivacyPolicyStore.revision)

            // Successful later edits recover the confirmed image before committing any new value.
            assertTrue(confirmed.setMode(scope, TransferLockMode.ONCE_PER_PROCESS, authenticatedForChange = true))
            assertFalse(failingStore().setConfirmsSensitive(scope, false, authenticatedForChange = true))
            assertTrue(confirmed.confirmsSensitive(scope))
            assertEquals(setOf(TransferUnlockMethod.SCREEN_LOCK_ONLY), confirmed.sensitiveMethods(scope))
        } finally {
            assertTrue(confirmed.setMode(scope, TransferLockMode.NEVER, authenticatedForChange = true))
        }
    }
}
