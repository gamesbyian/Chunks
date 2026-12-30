package io.github.gamesbyian.chunks

import android.content.Context
import java.io.File

/** Older generic provider journals remain visible, without interpreting them as recovery authority. */
internal object LegacyFileOperationJournals {
    const val notice = "Needs attention: An interrupted operation needs review; its destination and journal were left unchanged" +
        ". Chunks did not change the destination during this check. Look for a folder starting with \".chunks-partial-\" in the destination."

    private val journalName = Regex("[a-f0-9]{32}\\.log")

    fun unresolvedCount(context: Context): Int =
        count(context, "zip-extractions") + count(context, "library-copies")

    private fun count(context: Context, directory: String): Int =
        File(context.filesDir, directory).listFiles().orEmpty()
            .count { journalName.matches(it.name) && it.isFile }
}
