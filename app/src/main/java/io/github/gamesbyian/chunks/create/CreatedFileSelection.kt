package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.engine.LocalResumeIdentity
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.TorrentIdentityHandoff
import io.github.gamesbyian.chunks.engine.withDecodedNativeDefinition

/** Built off main, with no extra source reads. The link never contains a name or tracker. */
internal class CreatedFileSelection private constructor(
    val choices: List<TorrentMetainfoBuilder.MagnetFile>,
    identity: TorrentIdentity
) {
    private val topics = TorrentIdentityHandoff.topics(identity)

    fun selectiveMagnet(selected: Set<Int>): String? {
        if (selected.isEmpty() || selected.size >= choices.size) return null
        val indices = choices.mapNotNull { it.index.takeIf(selected::contains) }
        if (indices.size != selected.size) return null
        return topics + "&so=" + indices.joinToString(",")
    }

    companion object {
        fun prepare(created: TorrentMetainfoBuilder.Created): CreatedFileSelection? {
            if (created.magnet == null) return null
            val identity = TorrentIdentity((created as? TorrentMetainfoBuilder.Result)?.infoHashV1, created.infoHashV2)
            if (created is TorrentMetainfoBuilder.Result && created.infoHashV2 == null) {
                return if (created.choices.size > 1) CreatedFileSelection(created.choices, identity)
                    else null
            }
            return try {
                val bytes = created.torrent
                val choices = withDecodedNativeDefinition(bytes) { info ->
                    val definition = LocalResumeIdentity.verifyV2Definition(bytes, info) ?: return null
                    if (info.isPrivate || definition.identity != identity || definition.files.size !in 2..256) return null
                    // BEP 53 uses native file numbers including gaps from padding and empty files.
                    val files = info.files()
                    buildList {
                        for (index in 0 until files.numFiles()) {
                            if (files.padFileAt(index)) continue
                            val size = files.fileSize(index)
                            if (size != 0L) add(TorrentMetainfoBuilder.MagnetFile(index, files.filePath(index), size))
                        }
                    }
                }
                if (choices.size < 2) return null
                CreatedFileSelection(choices, identity)
            } catch (_: Exception) { null }
              catch (_: LinkageError) { null } // Creation itself does not require the native engine.
        }
    }
}
