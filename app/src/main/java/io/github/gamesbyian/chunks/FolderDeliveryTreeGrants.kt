package io.github.gamesbyian.chunks

import android.content.Context
import android.content.Intent
import android.net.Uri
import io.github.gamesbyian.chunks.storage.SafRoute

/** Owns the app-wide write grant while a folder delivery is being confirmed or has a saved owner. */
internal object FolderDeliveryTreeGrants {
    private val confirming = mutableMapOf<Uri, Int>()

    /** Each roster stays responsible for its own persisted rules and restart decisions. */
    fun loadOwners(context: Context) {
        LocalFolderDeliveries.load(context)
        StandingFolderDeliveries.load(context)
        RemoteFolderCopies.load(context)
        RemoteStandingCopies.load(context)
    }

    fun keep(context: Context, chosen: SafRoute): Boolean = try {
        context.contentResolver.takePersistableUriPermission(Uri.parse(chosen.tree), SafRoute.FLAGS)
        true
    } catch (_: SecurityException) { false }

    /** Keep the grant between acquisition and publishing the new delivery. */
    fun confirm(context: Context, chosen: SafRoute?, commit: () -> Boolean): Boolean {
        if (chosen == null) return commit()
        val tree = Uri.parse(chosen.tree)
        synchronized(confirming) { confirming[tree] = (confirming[tree] ?: 0) + 1 }
        var retained = false
        var confirmed = false
        try {
            retained = keep(context, chosen)
            confirmed = retained && commit()
            return confirmed
        } finally {
            val releasedWrite = synchronized(confirming) {
                val active = confirming.getValue(tree)
                if (active == 1) confirming.remove(tree) else confirming[tree] = active - 1
                retained && !confirmed && releaseWriteIfUnused(context, tree)
            }
            if (releasedWrite) AndroidTreeReadGrants.releaseUnused(context, tree)
        }
    }

    fun release(context: Context, route: String) {
        val tree = SafRoute.of(route)?.tree?.let(Uri::parse) ?: return
        val releasedWrite = synchronized(confirming) { releaseWriteIfUnused(context, tree) }
        if (releasedWrite) AndroidTreeReadGrants.releaseUnused(context, tree)
    }

    /** Caller holds the confirmation monitor. Read-grant owners are consulted after releasing it. */
    private fun releaseWriteIfUnused(context: Context, tree: Uri): Boolean {
        val key = tree.toString()
        if (tree in confirming || LocalFolderDeliveries.usesTree(key) || StandingFolderDeliveries.usesTree(key) ||
            RemoteFolderCopies.usesTree(key) || RemoteStandingCopies.usesTree(key)) return false
        try {
            context.contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (_: SecurityException) {
            // Android already took the access back.
        }
        return true
    }
}
