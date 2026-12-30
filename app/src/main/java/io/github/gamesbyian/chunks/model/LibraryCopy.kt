package io.github.gamesbyian.chunks.model

import java.io.File

/** One finished payload file to copy; [outputPath] is relative to the new folder. */
data class LibraryCopyFile(val source: File, val outputPath: String, val sizeBytes: Long)
