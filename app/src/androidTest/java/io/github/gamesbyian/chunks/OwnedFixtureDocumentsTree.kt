package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import java.io.File
import java.nio.file.Files

/** An installed test owns one debug provider subtree, including its descendant document IDs. */
internal class OwnedFixtureDocumentsTree(context: Context, prefix: String) : AutoCloseable {
    private val providerRoot = FixtureDocumentsProvider.baseDir(context).also {
        check(it.mkdirs() || it.isDirectory) { "Debug fixture provider root is unavailable" }
    }
    val directory: File = Files.createTempDirectory(providerRoot.toPath(), prefix).toFile()
    private val providerRootId = DocumentsContract.getTreeDocumentId(FixtureDocumentsProvider.treeUri(context))
    private val rootId = "$providerRootId/${directory.name}"
    val tree: Uri = DocumentsContract.buildTreeDocumentUri(FixtureDocumentsProvider.authority(context), rootId)
    val root: Uri = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)

    fun childDocument(name: String): Uri {
        require(name.isNotBlank() && name != "." && name != ".." && '/' !in name)
        return DocumentsContract.buildDocumentUriUsingTree(tree, "$rootId/$name")
    }

    override fun close() {
        check(directory.deleteRecursively() && !directory.exists()) { "Owned debug fixture subtree remains" }
    }
}
