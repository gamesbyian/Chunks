package io.github.gamesbyian.chunks.rpc

internal class BiglyBtAddPlan private constructor(
    val name: String, val size: Long, val parent: String, val reportedFolder: String,
    val files: List<TorrentMetainfoFile>
) {
    fun overlaps(directory: String): Boolean {
        val root = "$parent/$name"
        return directory.equals(root, true) || directory.startsWith("$root/", true)
    }

    companion object {
        private val component = Regex("[A-Za-z0-9_(-][A-Za-z0-9_ .()-]{0,119}")
        private fun safe(value: String) = component.matches(value) && value.last() !in " ."

        /** The folders an Add here can name. Suggestions use the same check. */
        fun usableFolder(folder: String) = folder.startsWith('/') && folder.length <= 1024 &&
            folder.drop(1).split('/').all(::safe)

        fun review(file: ClientAddSource.TorrentFile, folder: String?) = document(file)?.invoke(folder)

        fun document(file: ClientAddSource.TorrentFile): ((String?) -> BiglyBtAddPlan?)? {
            val preview = file.preview
            if (file.sizeBytes > 1_048_576 || preview.isPrivate || preview.fileCount !in 1..BiglyBtRpc.MAX_FILES ||
                preview.sizeBytes <= 0 || !safe(preview.name) ||
                !TorrentMetainfoReader.ordinaryBiglyDocument(file.bytes)) return null
            val multi = preview.files.isNotEmpty()
            val files = if (multi) preview.files.map {
                if (it.padding || !it.path.startsWith(preview.name + "/")) return null
                it.copy(path = it.path.substringAfter('/'))
            } else listOf(TorrentMetainfoFile(preview.name, preview.sizeBytes, false))
            if (files.any { file -> file.path.split('/').any { !safe(it) } } ||
                files.distinctBy { it.path.lowercase() }.size != files.size) return null
            return { folder ->
                if (folder == null || !usableFolder(folder)) null
                else BiglyBtAddPlan(preview.name, preview.sizeBytes, folder,
                    if (multi) "$folder/${preview.name}" else folder, files)
            }
        }
    }
}
