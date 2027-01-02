package io.github.gamesbyian.chunks

import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/**
 * A v1 definition of the files directly in [folder], in name order and without padding. libtorrent's own builder takes
 * them in the order the disk lists them, which differs between machines, so a test that depends on which file comes
 * first, or on where a file's pieces start, uses this.
 */
internal fun v1FolderDefinition(folder: File, pieceSize: Int): ByteArray {
    val files = requireNotNull(folder.listFiles()).sortedBy { it.name }
    val hashes = ByteArrayOutputStream()
    val piece = ByteArray(pieceSize)
    var filled = 0
    fun finishPiece() {
        hashes.write(MessageDigest.getInstance("SHA-1").apply { update(piece, 0, filled) }.digest())
        filled = 0
    }
    for (file in files) file.inputStream().use { input ->
        while (true) {
            val read = input.read(piece, filled, pieceSize - filled)
            if (read < 0) break
            filled += read
            if (filled == pieceSize) finishPiece()
        }
    }
    if (filled > 0) finishPiece()
    fun text(value: String) = "${value.toByteArray().size}:$value"
    val listed = files.joinToString("") { "d6:lengthi${it.length()}e4:pathl${text(it.name)}ee" }
    return ("d4:infod5:filesl${listed}e4:name${text(folder.name)}12:piece lengthi${pieceSize}e6:pieces${hashes.size()}:")
        .toByteArray() + hashes.toByteArray() + "ee".toByteArray()
}
