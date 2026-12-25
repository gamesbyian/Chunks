package io.github.gamesbyian.chunks.rpc

/** Which files a job-only Copy skips or ranks at its destination. Payload is never involved. */
internal object JobFileChoices {
    class Plan(
        val skipped: Map<Int, String> = emptyMap(), val levels: Map<Int, ReviewedFilePriority> = emptyMap(),
        val note: String? = null, val skipsLost: Boolean = false,
        /** What the destination said it can do, or null when it was not read. */
        val capabilities: Set<ClientCapability>? = null, val directory: String? = null
    )

    /**
     * [files] is null when the source could not list them. Without [known] metadata there is nothing to choose yet.
     * The copy must stay stopped when a skipped file could otherwise download.
     */
    fun plan(form: ClientAddSource, files: List<ClientFile>?, known: Boolean, target: ClientSessionInfo): Plan {
        fun plan(skipped: Map<Int, String> = emptyMap(), levels: Map<Int, ReviewedFilePriority> = emptyMap(),
                 note: String? = null, skipsLost: Boolean = false) =
            Plan(skipped, levels, note, skipsLost, target.capabilities, target.defaultDownloadDirectory)
        if (files == null) return if (known) plan(note = "Its file choices could not be read, so check them there", skipsLost = true) else plan()
        val chosen = files.filter { it.priority != ClientFilePriority.NORMAL }
        if (chosen.isEmpty()) return plan()
        val skips = chosen.filter { it.priority == ClientFilePriority.SKIP }
        val lost = if (skips.isEmpty()) "Its file priorities could not be copied"
            else "Its ${skips.size} skipped files could not be copied, so choose files there before you start it"
        val declared = (form as? ClientAddSource.TorrentFile)?.let { declared(it.preview, files) }
        if (declared == null || !target.canSelectFilesAtAdd) return plan(note = lost, skipsLost = skips.isNotEmpty())
        val levels = chosen.filter { it.priority != ClientFilePriority.SKIP && it.priority in target.filePriorities }
        return plan(skips.associate { it.index to declared[it.index].path },
            levels.associate { it.index to ReviewedFilePriority(declared[it.index].path, it.priority) },
            "The destination has no such level for ${chosen.size - skips.size - levels.size} files, so they are Normal there"
                .takeIf { levels.size + skips.size < chosen.size })
    }

    /** The definition's own files, only when the client's list is that same list. A renamed file is still known by its place. */
    private fun declared(preview: TorrentMetainfoPreview, files: List<ClientFile>): List<TorrentMetainfoFile>? {
        val expected = preview.files.ifEmpty { listOf(TorrentMetainfoFile(preview.name, preview.sizeBytes, false)) }
        val same = ClientFileLayout.match(files, preview, emptyMap()) != null || expected.none { it.padding } &&
            files.map { it.index }.sorted() == expected.indices.toList() &&
            files.all { it.sizeBytes == expected[it.index].sizeBytes }
        return expected.takeIf { same }
    }
}
