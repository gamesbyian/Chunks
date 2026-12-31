package io.github.gamesbyian.chunks

import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView

private class ScreenWakeRequests(val original: Boolean, var count: Int = 0)
private val screenWakeRequests = mutableMapOf<View, ScreenWakeRequests>()

/** Hold this view awake until the last active foreground copy or review releases it. */
@Composable
internal fun KeepScreenOnWhile(busy: Boolean) {
    if (!busy) return
    val view = LocalView.current
    DisposableEffect(view) {
        val requests = screenWakeRequests.getOrPut(view) {
            ScreenWakeRequests(view.keepScreenOn).also { view.keepScreenOn = true }
        }
        requests.count++
        onDispose {
            if (--requests.count == 0) {
                screenWakeRequests.remove(view)
                view.keepScreenOn = requests.original
            }
        }
    }
}
