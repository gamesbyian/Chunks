package io.github.gamesbyian.chunks.create

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import io.github.gamesbyian.chunks.storage.PinnedReadOnlyShare
import io.github.gamesbyian.chunks.storage.PrivateShareFiles
import java.io.File

/** Read-only access to cached torrent shares issued before Create adopted the owned export provider. */
class CreatedTorrentProvider : ContentProvider() {
    companion object {
        internal fun authority(context: Context) = context.packageName + ".created-torrents"
        internal fun folder(context: Context) = File(context.cacheDir, "created-torrents")
    }

    private fun file(uri: Uri): File {
        val context = requireNotNull(context)
        return PrivateShareFiles.file(uri, authority(context), folder(context)) { it.endsWith(".torrent") }
    }

    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read-only")
        return PinnedReadOnlyShare.open(file(uri)).descriptor
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
        return PinnedReadOnlyShare.open(file(uri)).query(projection)
    }

    override fun getType(uri: Uri) = "application/x-bittorrent"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
