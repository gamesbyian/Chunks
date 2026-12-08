package io.github.gamesbyian.chunks

import android.content.Context
import android.util.AtomicFile
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Only the future Local listening socket is configured. Zero delegates the port to Android. */
internal class LocalPeerListenPortStore(context: Context) {
    private val app = context.applicationContext
    private val saved = AtomicFile(File(app.filesDir, "local-peer-listen-port.bin"))

    fun read(): Int? = synchronized(lock) { readSaved() }

    private fun readSaved(): Int? = try {
        DataInputStream(saved.openRead()).use { input ->
            input.readInt().takeIf { it in 0..65535 && input.read() == -1 }
        }
    } catch (_: FileNotFoundException) {
        if (saved.baseFile.exists()) null else readLegacy()
    } catch (_: IOException) {
        null
    }

    private fun readLegacy(): Int? = try {
        app.getSharedPreferences("chunks-local-listen-port-v1", Context.MODE_PRIVATE)
            .getInt("port", 0).takeIf { it in 0..65535 }
    } catch (_: ClassCastException) { null }

    fun save(reviewed: Int, port: Int): Boolean = synchronized(lock) {
        if (port !in 0..65535 || readSaved() != reviewed) return false
        val stream = try { saved.startWrite() } catch (_: IOException) { return false }
        try {
            DataOutputStream(stream).writeInt(port)
            stream.fd.sync()
        } catch (_: IOException) {
            saved.failWrite(stream)
            return false
        }
        saved.finishWrite(stream)
        readSaved() == port
    }

    companion object {
        private val lock = Any()

        fun interfaces(port: Int): String {
            require(port in 0..65535)
            return "0.0.0.0:" + port + ",[::]:" + port
        }
    }
}

@Composable
internal fun LocalPeerListenPortOptions(modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { LocalPeerListenPortStore(context) }
    val scope = rememberCoroutineScope()
    var saved by remember(context) { mutableStateOf<Int?>(null) }
    var loaded by remember(context) { mutableStateOf(false) }
    var notice by remember(context) { mutableStateOf<String?>(null) }
    var observed by remember(context) { mutableStateOf<String?>(null) }
    var busy by remember(context) { mutableStateOf(false) }
    LaunchedEffect(store) {
        saved = withContext(Dispatchers.IO) { store.read() }
        loaded = true
    }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(SettingsRegistry.localListenPort.label, style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() })
        SettingScopeNote(LOCAL_ENVIRONMENT_LABEL)
        val current = saved
        if (current == null) {
            Text(if (loaded) "The saved listening port is unavailable." else "Reading the listening port…")
            return@Column
        }
        var draft by remember(current) { mutableStateOf(current.toString()) }
        var review by remember(current) { mutableStateOf<Int?>(null) }
        val port = draft.toIntOrNull()?.takeIf { it in 0..65535 }
        Text("This setting applies when the next Local engine session starts. Use 0 for an automatic port.")
        OutlinedTextField(draft, { if (it.length <= 5 && it.all { digit -> digit in '0'..'9' }) draft = it },
            label = { Text("Listening port") }, enabled = !busy && review == null, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        OutlinedButton(onClick = { review = port; notice = null },
            enabled = !busy && review == null && port != null && port != current,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Review listening port") }
        val reviewed = review
        if (reviewed != null) {
            Text(if (reviewed == 0) "Use an automatic port for the next Local engine session?"
                else "Use port " + reviewed + " for the next Local engine session? If binding fails, the engine will leave it unavailable.")
            LocalTransferConfirmationActions(confirmLabel = "Save listening port", cancelLabel = "Cancel port review",
                enabled = !busy, onCancel = { if (!busy) review = null }, onConfirm = {
                    if (!busy && review == reviewed) {
                        busy = true
                        scope.launch {
                            try {
                                val (changed, latest) = withContext(Dispatchers.IO) {
                                    store.save(current, reviewed) to store.read()
                                }
                                saved = latest
                                review = null
                                notice = if (changed) "Listening port saved for the next session."
                                    else "The listening port could not be confirmed. Review the current setting."
                            } finally {
                                busy = false
                            }
                        }
                    }
                })
        }
        OutlinedButton(onClick = {
            if (!busy) {
                busy = true
                scope.launch {
                    try {
                        observed = withContext(Dispatchers.IO) {
                            val engine = LocalEngineHolder.current()
                            when {
                                engine == null -> "The Local engine is idle."
                                engine.peerProxy() != null -> "The peer proxy currently keeps direct incoming connections closed."
                                else -> {
                                    val bound = engine.listenPort()
                                    when {
                                        LocalEngineHolder.current() !== engine -> "The Local engine changed. Check its port again."
                                        bound in 1..65535 -> "The current Local engine listens on TCP port " + bound + "."
                                        else -> "The current Local engine has no reported TCP listening port."
                                    }
                                }
                            }
                        }
                    } finally {
                        busy = false
                    }
                }
            }
        }, enabled = !busy && reviewed == null, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Check current listening port")
        }
        listOfNotNull(notice, observed).forEach {
            Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}
