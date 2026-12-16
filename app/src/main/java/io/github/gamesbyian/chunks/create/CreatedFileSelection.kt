package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.engine.LocalResumeIdentity
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.TorrentIdentityHandoff
import org.libtorrent4j.TorrentInfo

/** Built off main, with no extra source reads. The link never contains a name or tracker. */
internal class CreatedFileSelection private constructor(
    val choices: List<TorrentMetainfoBuilder.MagnetFile>,
    val selectiveMagnet: (Set<Int>) -> String?
) {
    companion object {
        fun prepare(created: TorrentMetainfoBuilder.Created): CreatedFileSelection? {
            if (created.magnet == null) return null
            if (created is TorrentMetainfoBuilder.Result && created.infoHashV2 == null) {
                return if (created.choices.size > 1) CreatedFileSelection(created.choices, created::selectiveMagnet)
                    else null
            }
            return try {
                val identity = TorrentIdentity((created as? TorrentMetainfoBuilder.Result)?.infoHashV1,
                    created.infoHashV2 ?: return null)
                val bytes = created.torrent
                val info = TorrentInfo.bdecode(bytes)
                val definition = LocalResumeIdentity.verifyV2Definition(bytes, info) ?: return null
                if (info.isPrivate || definition.identity != identity || definition.files.size !in 2..256) return null
                // Pure v2 uses implicit padding. BEP 53 needs the actual native file
                // numbers, including gaps left by both padding and empty files.
                val files = info.files()
                val choices = (0 until files.numFiles()).mapNotNull { index ->
                    if (files.padFileAt(index) || files.fileSize(index) == 0L) null
                    else TorrentMetainfoBuilder.MagnetFile(index, files.filePath(index), files.fileSize(index))
                }
                if (choices.size < 2) return null
                val indices = choices.map { it.index }
                CreatedFileSelection(choices) { selected ->
                    if (selected.isEmpty() || selected.size >= indices.size || !indices.containsAll(selected)) null
                    else TorrentIdentityHandoff.topics(identity) + "&so=" + indices.filter { it in selected }.joinToString(",")
                }
            } catch (_: Exception) { null }
              catch (_: LinkageError) { null } // Creation itself does not require the native engine.
        }
    }
}
