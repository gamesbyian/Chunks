package io.github.gamesbyian.chunks.local

import kotlinx.coroutines.coroutineScope
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.ClipboardMagnetPrefill
import io.github.gamesbyian.chunks.DevicePreferences
import io.github.gamesbyian.chunks.LocalEngineHolder
import io.github.gamesbyian.chunks.l10n.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The device's own switches the screen shows. A switch moves only after the saved value is read back. */
internal class LocalDeviceSettings(private val context: Context, private val scope: () -> CoroutineScope) {
    var dht by mutableStateOf(LocalEngineHolder.dhtPreferred(context))
        private set
    var dhtSaving by mutableStateOf(false)
        private set
    var dhtError by mutableStateOf<String?>(null)
        private set
    /** Null until read; the form offers nothing until then. */
    val clipboardPrefillOnState = mutableStateOf<Boolean?>(null)
    var clipboardPrefillOn by clipboardPrefillOnState
    var clipboardPrefillSaving by mutableStateOf(false)
        private set
    var clipboardPrefillError by mutableStateOf<String?>(null)
        private set

    /** Reads the clipboard choice once, then follows device-wide preference changes until cancelled. */
    suspend fun followDeviceSettings(): Unit = coroutineScope {
        launch { clipboardPrefillOn = withContext(Dispatchers.IO) { ClipboardMagnetPrefill.enabled(context) } }
        DevicePreferences.revision.collect { dht = withContext(Dispatchers.IO) { LocalEngineHolder.dhtPreferred(context) } }
    }

    /** The Options switch and a trackerless magnet's shortcut use this one readback-gated change. */
    fun requestDht(wanted: Boolean) {
        if (dhtSaving) return
        dhtSaving = true
        dhtError = null
        scope().launch {
            if (wanted && withContext(Dispatchers.IO) { LocalEngineHolder.peerProxySaved(context) }) {
                dhtError = tr("local_engine_screen.dht_stays_off_while_a_peer_proxy",
                    "DHT stays off while a peer proxy is set, because DHT cannot go through the proxy. Stop using the proxy first.")
                dhtSaving = false
                return@launch
            }
            val confirmed = withContext(Dispatchers.IO) {
                try { LocalEngineHolder.setDhtPreferred(context, wanted) }
                catch (_: Exception) { false }
            }
            dht = LocalEngineHolder.dhtPreferred(context)
            dhtError = if (confirmed) null else
                tr("local_engine_screen.dht_setting_could_not_be_confirmed_the",
                    "DHT setting could not be confirmed. The live network state may be uncertain; do not assume discovery is enabled " +
                    "or disabled until you check again.")
            dhtSaving = false
        }
    }

    fun setClipboardPrefill(requested: Boolean) {
        if (clipboardPrefillSaving) return
        clipboardPrefillSaving = true
        clipboardPrefillError = null
        scope().launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching { ClipboardMagnetPrefill.setEnabled(context, requested) }.getOrDefault(false)
            }
            if (saved) clipboardPrefillOn = requested
            else clipboardPrefillError = tr("local_engine_screen.clipboard_preference_could_not_be_saved_your",
                "Clipboard preference could not be saved. Your setting is unchanged.")
            clipboardPrefillSaving = false
        }
    }
}
