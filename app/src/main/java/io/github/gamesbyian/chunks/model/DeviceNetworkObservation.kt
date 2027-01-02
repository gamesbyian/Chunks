package io.github.gamesbyian.chunks.model

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** A fresh Android observation of the current default route. No transport or VPN proof. */
internal fun Context.defaultNetworkCapabilities(): NetworkCapabilities? = try {
    val connectivity = getSystemService(ConnectivityManager::class.java)
    connectivity?.let { manager -> manager.activeNetwork?.let(manager::getNetworkCapabilities) }
} catch (_: RuntimeException) { null }
