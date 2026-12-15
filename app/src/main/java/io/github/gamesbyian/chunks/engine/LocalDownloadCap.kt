package io.github.gamesbyian.chunks.engine

internal data class LocalDownloadCap(val owner: LocalFolderOwner, val bytes: Int, val sessionBytes: Int) {
    companion object {
        // Avoid libtorrent's unlimited sentinel and leave room for KiB conversion.
        const val MAX = 1024 * 1024 * 1024
    }
}

internal enum class LocalCapResult {
    SAVED, LIVE, UNCHANGED, REFUSED, UNKNOWN
}
