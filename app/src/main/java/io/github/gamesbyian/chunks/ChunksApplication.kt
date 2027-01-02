package io.github.gamesbyian.chunks

import android.app.Application
import android.content.res.Configuration
import android.os.Build
import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.foundation.ExperimentalFoundationApi

class ChunksApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // The RAR and 7z decoders run isolated: Android refuses them saved preferences, so reading any
        // here would end the process before it decodes. They use no network, history or screen.
        if (android.os.Process.isIsolated()) return
        // Before any text of this process, for a screen or for a notice from background work.
        io.github.gamesbyian.chunks.l10n.LanguageStore.load(this)
        WebTraffic.initialize(this)
        HomeServices.initialize(this)
        DownloadSignInSource.shared(this)
        // Before any client connection, including one from background work.
        io.github.gamesbyian.chunks.rpc.ClientTrusts.source = PrivateCertificateStore.shared(this)
        io.github.gamesbyian.chunks.rpc.ClientTrusts.routes = ClientProxyStore.shared(this)
        io.github.gamesbyian.chunks.rpc.ProxySignIns.source = ProxySignInStore.shared(this)
        java.net.Authenticator.setDefault(io.github.gamesbyian.chunks.rpc.ProxySignIns.authenticator)
        io.github.gamesbyian.chunks.model.TransferActionLog.sink = TransferActionStore.shared(this)
        configureSelectionToolbar(resources.configuration)
        Thread { SharedSignInCopies.retire(this) }.start()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        configureSelectionToolbar(newConfig)
    }

    @OptIn(ExperimentalFoundationApi::class)
    private fun configureSelectionToolbar(configuration: Configuration) {
        // The newer Compose menu can miss a valid selection on Android 10 or
        // at 200% text. The platform toolbar displays that selection.
        ComposeFoundationFlags.isNewContextMenuEnabled =
            Build.VERSION.SDK_INT != Build.VERSION_CODES.Q && configuration.fontScale < 2f
    }
}
