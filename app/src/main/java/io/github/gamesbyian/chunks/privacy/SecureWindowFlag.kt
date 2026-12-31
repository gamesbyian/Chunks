package io.github.gamesbyian.chunks.privacy

import android.app.Activity
import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import java.util.WeakHashMap

/** Overlapping privacy surfaces borrow the platform window flag for their visible lifetime. */
internal object SecureWindowFlag {
    private const val FLAG = WindowManager.LayoutParams.FLAG_SECURE
    private class Lease(val wasSecure: Boolean, var owners: Int = 1)
    private val leases = WeakHashMap<Window, Lease>()

    // Compose effects and platform Window access are main-thread only.
    fun acquire(window: Window) {
        val lease = leases[window]
        if (lease != null) {
            lease.owners++
            return
        }
        val wasSecure = window.attributes.flags and FLAG != 0
        leases[window] = Lease(wasSecure)
        if (!wasSecure) window.addFlags(FLAG)
    }

    fun release(window: Window) {
        val lease = leases[window] ?: return
        if (--lease.owners != 0) return
        leases.remove(window)
        if (!lease.wasSecure) window.clearFlags(FLAG)
    }

    @Composable
    fun Protect(activity: Activity?, enabled: Boolean = true) {
        val window = activity?.window
        if (enabled && window != null) {
            DisposableEffect(window) {
                acquire(window)
                onDispose { release(window) }
            }
        }
    }
}
