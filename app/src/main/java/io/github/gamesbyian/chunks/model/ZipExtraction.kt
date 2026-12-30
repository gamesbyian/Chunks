package io.github.gamesbyian.chunks.model

import java.io.InputStream
import java.io.OutputStream

/** Historical partial-folder name carried by interrupted-operation notices. */
internal const val LEGACY_ZIP_PARTIAL_PREFIX = ".chunks-partial-"

/**
 * A destination the user explicitly approved (an Android SAF tree, or a plain
 * directory in tests). Implementations must be conservative:
 * - [createDirectory]/[createFile] return null if the name already exists or the
 *   provider would substitute a different name. They never reuse existing nodes.
 * - [rename] returns null rather than replacing an existing sibling.
 * - [delete] removes one file or one *empty* directory, never recursively.
 */
interface ZipExtractionTarget<N : Any> {
    val root: N
    fun child(parent: N, name: String): N?
    fun isDirectory(node: N): Boolean
    fun hasChildren(directory: N): Boolean
    fun createDirectory(parent: N, name: String): N?
    fun createFile(parent: N, name: String): N?
    fun openNewOutput(file: N): OutputStream
    /** Reopen bytes physically stored by the provider for verification before publish. */
    fun openExistingInput(file: N): InputStream? = null
    fun rename(node: N, parent: N, newName: String): N?
    fun delete(node: N): Boolean
    /** Free bytes on the destination volume, or null when the provider cannot say. */
    fun availableBytes(): Long?
}

/** Write-ahead operation log in app-private storage. Lines must be durable on return. */
interface ZipExtractionJournal {
    fun append(fields: List<String>)
    fun read(): List<List<String>>
}

enum class ZipExtractionStatus {
    /** Every member was written, re-verified while writing and published in a new folder. */
    EXTRACTED,
    /** Refused before creating anything in the destination. */
    BLOCKED,
    /** User cancelled; created partial output was removed. */
    CANCELLED,
    /** Writing failed; created partial output was removed. */
    FAILED_ROLLED_BACK,
    /** Partial output could not be fully removed or publication is uncertain. Nothing is retried. */
    NEEDS_ATTENTION
}

data class ZipExtractionResult(
    val status: ZipExtractionStatus,
    val operationId: String?,
    val folderName: String?,
    val writtenFiles: Int,
    val writtenBytes: Long,
    val reason: String?
)
