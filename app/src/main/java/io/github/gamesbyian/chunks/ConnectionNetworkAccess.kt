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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.l10n.tr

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
    var allowed by remember(lifecycle, completedRequests) { mutableStateOf(granted()) }
    var unavailable by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { allowed = granted() }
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
        Text(if (allowed) tr("connection_network_access.local_network_access_allowed", "Local network access allowed") else tr("connection_network_access.local_network_access_off",
            "Local network access off"))
        Text(tr("connection_network_access.android_requires_nearby_devices_access_for_clients",
            "Android requires Nearby devices access for clients on your local network. This permission applies to all of Chunks. " +
            "Internet clients work without it."))
        if (!allowed) {
            OutlinedButton(onClick = {
                allowed = granted()
                if (!allowed) launch(request)
            }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.allow_local_network_access", "Allow local network access")) }
            if (completedRequests > 0) Text(tr("connection_network_access.access_is_still_off_you_can_change",
                "Access is still off. You can change it in Android app settings."))
        }
        TextButton(onClick = { launch(settings) }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(tr("connection_network_access.android_app_settings", "Android app settings"))
        }
        if (unavailable) Text(tr("connection_network_access.open_settings_on_this_device_and_check",
            "Open Settings on this device and check the permissions for Chunks."))
    }
}
