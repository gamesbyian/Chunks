package io.github.gamesbyian.chunks

import android.content.Context
import android.content.Intent
import android.net.Uri

/** Android grants are app-wide. Keep a read grant while either feature still owns the tree. */
internal object AndroidTreeReadGrants {
    private val active = mutableMapOf<Uri, Int>()

    fun hasRead(context: Context, tree: Uri): Boolean =
        context.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }

    inline fun <T> whileUsing(context: Context, tree: Uri, action: () -> T): T {
        synchronized(active) {
            if (!hasRead(context, tree)) try {
                context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) {
                // The caller decides how to present an unavailable grant.
            }
            active[tree] = (active[tree] ?: 0) + 1
        }
        try {
            return action()
        } finally {
            synchronized(active) {
                val count = active.getValue(tree)
                if (count == 1) active.remove(tree) else active[tree] = count - 1
                releaseUnused(context, tree)
            }
        }
    }

    /** Only a folder delivery takes write access, and it gives that back itself. */
    fun releaseUnused(context: Context, tree: Uri) = synchronized(active) {
        if (tree in active || LocalWatchedFolder(context).selected() == tree ||
            RemotePathRuleStore(context).treeInUse(tree.toString()) || context.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission }) return@synchronized
        try {
            context.contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // Android already revoked the grant.
        }
    }
}
