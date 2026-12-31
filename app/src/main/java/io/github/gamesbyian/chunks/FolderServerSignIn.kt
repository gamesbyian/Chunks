package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.storage.FolderDelivery
import io.github.gamesbyian.chunks.storage.FtpsFolderDelivery
import io.github.gamesbyian.chunks.storage.FtpsPlace
import io.github.gamesbyian.chunks.storage.ServerPlace
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery
import io.github.gamesbyian.chunks.storage.WebDavFolderDelivery
import io.github.gamesbyian.chunks.storage.WebDavPlace
import java.io.Closeable

internal class FolderDeliveryWriter(
    val run: (List<FolderDelivery.Member>, FolderDelivery.State, (Long) -> Unit) -> FolderDelivery.State,
    val discard: (FolderDelivery.State) -> Unit
)

/** One exact server destination and its in-memory authorization for a delivery. */
internal sealed class FolderServerSignIn(val route: String) : Closeable {
    abstract fun live(): Boolean
    abstract fun writer(
        folder: String, current: () -> Boolean, record: (FolderDelivery.State) -> Unit
    ): FolderDeliveryWriter

    class Sftp(route: String, private val root: String, private val session: SftpSession) : FolderServerSignIn(route) {
        override fun live() = session.live()
        override fun close() = session.close()
        override fun writer(folder: String, current: () -> Boolean, record: (FolderDelivery.State) -> Unit): FolderDeliveryWriter {
            fun allowed() = live() && current()
            val writer = SftpFolderDelivery({ session.connect(::allowed) }, root, folder, ::allowed, record)
            return FolderDeliveryWriter(writer::run, writer::discard)
        }
    }

    class Web(route: String, private val place: ServerPlace) : FolderServerSignIn(route) {
        @Volatile private var open = true
        override fun live() = open
        override fun close() { open = false }
        override fun writer(folder: String, current: () -> Boolean, record: (FolderDelivery.State) -> Unit): FolderDeliveryWriter {
            fun allowed() = live() && current()
            return when (place) {
                is WebDavPlace -> WebDavFolderDelivery(LocalFolderDeliveries.dav(), place, folder, ::allowed, record)
                    .let { FolderDeliveryWriter(it::run, it::discard) }
                is FtpsPlace -> FtpsFolderDelivery({ LocalFolderDeliveries.ftps(place, ::allowed) }, place.root, folder, ::allowed, record)
                    .let { FolderDeliveryWriter(it::run, it::discard) }
            }
        }
    }

    companion object {
        fun open(route: String, password: String): FolderServerSignIn? {
            val sftp = SftpReadRoutes.place(route)
            if (sftp != null) return Sftp(route, sftp.root, LocalFolderDeliveries.open(sftp, password))
            return LocalFolderDeliveries.DavRoute.of(route)?.place(password)?.let { Web(route, it) }
        }
    }
}
