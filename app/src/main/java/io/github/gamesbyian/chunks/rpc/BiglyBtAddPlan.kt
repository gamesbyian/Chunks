package io.github.gamesbyian.chunks.rpc

internal class BiglyBtAddPlan private constructor(
    val name: String, val size: Long, val parent: String, val reportedFolder: String,
    val files: List<TorrentMetainfoFile>, private val root: String
) {
    fun overlaps(directory: String): Boolean {
        return directory.equals(root, true) || directory.startsWith("$root/", true)
    }

    companion object {
        /**
         * What BiglyBT 4.2.0.0 on Linux keeps unchanged, checked against a running one: any ordinary Unicode name of one
         * path part. It turns a double quote into a single one, so such a name could not be confirmed after the Add.
         */
        private fun safe(value: String) = value.isNotBlank() && value != "." && value != ".." &&
            value.toByteArray(Charsets.UTF_8).let { it.size <= 255 && it.decodeToString() == value } &&
            value.none { it.isISOControl() || it in "/\\\"\uFFFD\u2028\u2029" || Character.getType(it) == Character.FORMAT.toInt() }

        /** A server without a Unicode locale writes one "?" for each other character. Two files must differ even there. */
        private fun placeKey(path: String) = java.text.Normalizer.normalize(path, java.text.Normalizer.Form.NFC)
            .lowercase(java.util.Locale.ROOT).map { if (it.code < 128) it else '?' }.joinToString("")

        /** The size of the list BiglyBT answers with, at most. It is read back before the Add counts as confirmed. */
        private fun reportBytes(files: List<TorrentMetainfoFile>) =
            files.sumOf { file -> 400L + file.path.sumOf { if (it.code < 128) 1L else 6L } }

        /** The folders an Add here can name. Suggestions use the same check. */
        fun usableFolder(folder: String) = folder.startsWith('/') && folder.length <= 1024 && folder == folder.trim() &&
            folder.drop(1).split('/').all(::safe)

        fun review(file: ClientAddSource.TorrentFile, folder: String?) = document(file)?.invoke(folder)

        fun document(file: ClientAddSource.TorrentFile): ((String?) -> BiglyBtAddPlan?)? {
            val preview = file.preview
            if (preview.isPrivate || preview.fileCount !in 1..BiglyBtRpc.MAX_FILES ||
                preview.sizeBytes <= 0 || !safe(preview.name) ||
                !TorrentMetainfoReader.ordinaryBiglyDocument(file.bytes)) return null
            val multi = preview.files.isNotEmpty()
            val files = if (multi) preview.files.map {
                if (it.padding || !it.path.startsWith(preview.name + "/")) return null
                it.copy(path = it.path.substringAfter('/'))
            } else listOf(TorrentMetainfoFile(preview.name, preview.sizeBytes, false))
            if (files.any { file -> file.path.split('/').any { !safe(it) } } ||
                files.distinctBy { placeKey(it.path) }.size != files.size ||
                reportBytes(files) > TransmissionReadOnlyRpc.MAX_BODY) return null
            return { folder ->
                if (folder == null || !usableFolder(folder)) null else {
                    // BiglyBT adds no second folder inside one that already has the job's name.
                    val root = if (multi && folder.substringAfterLast('/') == preview.name) folder else "$folder/${preview.name}"
                    BiglyBtAddPlan(preview.name, preview.sizeBytes, folder, if (multi) root else folder, files, root)
                }
            }
        }
    }
}
