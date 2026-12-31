package io.github.gamesbyian.chunks

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/** Exposes test-owned files through Android’s real descriptor-based provider API. */
class FixtureFileProvider : ContentProvider() {
    var metadata: () -> Cursor? = { null }
    var beforeWrite: () -> Unit = {}
    var beforeRead: (File) -> Unit = {}
    override fun onCreate() = true
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val file = File(requireNotNull(uri.path))
        if (!file.exists() || file.name == "refuses" && mode != "r") throw FileNotFoundException()
        if (mode == "r") beforeRead(file) else beforeWrite()
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
    }
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = metadata()
    override fun getType(uri: Uri) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?) = 0
}
