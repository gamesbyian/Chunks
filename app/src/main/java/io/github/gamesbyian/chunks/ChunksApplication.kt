package io.github.gamesbyian.chunks

import android.app.Application
import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.foundation.ExperimentalFoundationApi

class ChunksApplication : Application() {
    @OptIn(ExperimentalFoundationApi::class)
    override fun onCreate() {
        super.onCreate()
        // Diagnostic source for comparing the platform toolbar at 200% system text.
        ComposeFoundationFlags.isNewContextMenuEnabled = false
    }
}
