package io.github.gamesbyian.chunks

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/** Android owns this app-wide grant. Never infer it from a saved client or a successful connection. */
@Composable
internal fun ConnectionNetworkAccess() {
    if (Build.VERSION.SDK_INT < 37) return
    val context = LocalContext.current
    val permission = Manifest.permission.ACCESS_LOCAL_NETWORK
    fun granted() = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    var requests by remember { mutableIntStateOf(0) }
    val prompt = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        requests++
    }
    NetworkAccessControls(::granted, requests, request = { prompt.launch(permission) }, settings = {
        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null)))
    })
}

@Composable
internal fun NetworkAccessControls(
    granted: () -> Boolean,
    completedRequests: Int,
    request: () -> Unit,
    settings: () -> Unit
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val check by rememberUpdatedState(granted)
    var allowed by remember(lifecycle, completedRequests) { mutableStateOf(check()) }
    var unavailable by remember { mutableStateOf(false) }
    DisposableEffect(lifecycle, completedRequests) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) allowed = check()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    fun launch(action: () -> Unit) {
        unavailable = false
        try {
            action()
        } catch (_: ActivityNotFoundException) {
            unavailable = true
        } catch (_: SecurityException) {
            unavailable = true
        }
    }
    Column {
        Text(if (allowed) "Local network access allowed" else "Local network access off")
        Text("Android requires Nearby devices access for clients on your local network. " +
            "This permission applies to all of Chunks. Internet clients work without it.")
        if (!allowed) {
            OutlinedButton(onClick = {
                allowed = check()
                if (!allowed) launch(request)
            }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Allow local network access") }
            if (completedRequests > 0) Text("Access is still off. You can change it in Android app settings.")
        }
        TextButton(onClick = { launch(settings) }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Android app settings")
        }
        if (unavailable) Text("Open Settings on this device and check the permissions for Chunks.")
    }
}
