package io.github.gamesbyian.chunks

import android.app.Application
import android.os.Build
import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.foundation.ExperimentalFoundationApi

class ChunksApplication : Application() {
    @OptIn(ExperimentalFoundationApi::class)
    override fun onCreate() {
        super.onCreate()
        // On Android 10, Compose can select text without opening its newer menu.
        // Use the platform floating toolbar for all Compose selections on that release.
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
            ComposeFoundationFlags.isNewContextMenuEnabled = false
        }
    }
}
