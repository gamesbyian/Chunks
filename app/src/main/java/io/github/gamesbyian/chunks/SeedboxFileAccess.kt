package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteProviderCatalog
import java.net.URI
import java.util.Locale

/** A documented candidate for the saved profile, carrying no sign-in authority. */
internal data class SeedboxFileAccess(
    val root: String,
    val folder: WebFolder,
    val provider: RemoteProviderCatalog.Provider,
    val sameLoginOrigin: Boolean,
    val requiresProtectedLinks: Boolean = false
) {
    companion object {
        private val accountName = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
        private val homeVolume = Regex("home[0-9]*")
        private val rapidPremium = Regex("(?:rt|dg|tr)-([0-9]{1,3}(?:-[0-9]{1,3}){3})\\.a\\.seedbox\\.vip")
        private val seedhostRpc = Regex("(?:rutorrent[0-9]*|RPC[0-9]+)", RegexOption.IGNORE_CASE)

        fun provider(endpoint: String): RemoteProviderCatalog.Provider? =
            endpointUri(endpoint)?.let { RemoteProviderCatalog.match(it.host) }

        val autoHttpsProviders = setOf("seedhost", "whatbox", "ultra", "feral")

        fun derive(login: RemoteCredentials, reportedPath: String): SeedboxFileAccess? {
            val endpoint = endpointUri(login.endpoint) ?: return null
            val host = endpoint.host.lowercase(Locale.ROOT)
            val provider = RemoteProviderCatalog.match(host) ?: return null
            if (provider.id == "feral") return feral(endpoint, reportedPath, provider)
            val account = login.username.takeIf(accountName::matches) ?: return null
            val path = RemotePaths.segments(reportedPath.trimEnd('/')) ?: return null
            if (path.size < 3 || !homeVolume.matches(path[0]) || path[1] != account) return null

            val address = when (provider.id) {
                "seedhost" -> {
                    val labels = host.removeSuffix(".seedhost.eu").split('.')
                    val server = when {
                        host == "seedhost.eu" -> return null
                        labels.size == 1 -> host
                        labels.size == 2 && labels.first().equals(account, ignoreCase = true) ->
                            "${labels.last()}.seedhost.eu"
                        else -> return null
                    }
                    val route = endpoint.path.trim('/').split('/')
                    val app = if (labels.size == 1) {
                        if (route.size < 2 || route[0] != account) return null
                        route[1]
                    } else route.first()
                    if (path[2] != "downloads" || !seedhostRpc.matches(app)) return null
                    "https://$server/$account/downloads/"
                }
                "whatbox" -> {
                    if (path[0] != "home" || path[2] != "files" ||
                        host.removeSuffix(".whatbox.ca").contains('.')) return null
                    "https://$host/private/files/"
                }
                "ultra" -> {
                    if (!ultraHost(host, account) || path[0] != "home" || path[2] != "downloads") return null
                    // Ultra's documented downloads link from ~/www. Only a matching torrent proves it exists.
                    "https://$host/downloads/"
                }
                else -> return null
            }
            val folder = (WebFolder.review(address, account) as? WebFolder.Review.Folder)?.folder ?: return null
            return SeedboxFileAccess("/" + path.take(3).joinToString("/"), folder, provider, sameServer(login, folder))
        }

        /** Feral's optional link tree is public until the slot owner protects it. */
        private fun feral(endpoint: URI, reportedPath: String, provider: RemoteProviderCatalog.Provider): SeedboxFileAccess? {
            val host = endpoint.host.lowercase(Locale.ROOT)
            if (!host.matches(Regex("[a-z0-9-]+\\.feralhosting\\.com"))) return null
            val route = endpoint.path.trim('/').split('/')
            val account = route.first().takeIf(accountName::matches) ?: return null
            if (route.getOrNull(1) != "rutorrent") return null
            val path = RemotePaths.segments(reportedPath.trimEnd('/')) ?: return null
            if (path.size < 6 || path[0] != "media" || path[2] != account ||
                path.subList(3, 6) != listOf("private", "rtorrent", "data")) return null
            val address = "https://$host/$account/links/rtorrent_data/"
            val folder = (WebFolder.review(address, account) as? WebFolder.Review.Folder)?.folder ?: return null
            return SeedboxFileAccess("/" + path.take(6).joinToString("/"), folder, provider,
                sameLoginOrigin = false, requiresProtectedLinks = true)
        }

        data class Sftp(val server: String, val user: String, val needsPort: Boolean = false)

        fun sftp(login: RemoteCredentials, root: String): Sftp? {
            val endpoint = endpointUri(login.endpoint) ?: return null
            val host = endpoint.host.lowercase(Locale.ROOT)
            val account = login.username.takeIf(accountName::matches) ?: return null
            val path = RemotePaths.segments(root) ?: return null
            val documented = derive(login, root)
            return when {
                documented?.provider?.id in setOf("seedhost", "whatbox") -> {
                    val provenHost = URI(requireNotNull(documented).folder.base).host
                    Sftp("$provenHost:22", account)
                }
                ultraHost(host, account) && path.take(2) == listOf("home", account) && path.size > 2 ->
                    Sftp("$host:22", account)
                host == "$account.cloud.seedboxes.cc" && path.take(3) == listOf("home", account, "files") ->
                    Sftp(host, account, needsPort = true)
                host.matches(Regex("[a-z0-9-]+\\.feralhosting\\.com")) -> {
                    // The HTTP RPC login may be literally "rutorrent". The exact slot is in the authenticated URL.
                    val route = endpoint.path.trim('/').split('/')
                    val slot = route.first().takeIf(accountName::matches) ?: return null
                    if (route.getOrNull(1) != "rutorrent" ||
                        path.size < 6 || path[0] != "media" || path[2] != slot ||
                        path.subList(3, 6) != listOf("private", "rtorrent", "data")) return null
                    Sftp("$host:22", slot)
                }
                else -> null
            }
        }

        /** Where a moved-file search would read over SFTP, as the provider documents it for this account. */
        class RecoveryRoute(val roots: List<String>, val sftp: Sftp, val provider: String, val sharesClientSignIn: Boolean) {
            /** The provider's download folder, the widest that may be authorized here. */
            val root get() = roots.first()
        }

        /**
         * The highest documented folder above [directory] that this provider serves over SFTP. Only SeedHost and
         * Whatbox document one sign-in for the client and its files; elsewhere the file password is asked for.
         */
        fun recoveryRoute(login: RemoteCredentials, directory: String): RecoveryRoute? {
            val endpoint = endpointUri(login.endpoint) ?: return null
            val provider = RemoteProviderCatalog.match(endpoint.host.lowercase(Locale.ROOT)) ?: return null
            val path = RemotePaths.segments(directory.trimEnd('/')) ?: return null
            for (depth in 3..path.size) {
                val root = "/" + path.take(depth).joinToString("/")
                val sftp = sftp(login, root) ?: continue
                // Or only a folder further down, never the transfer's own: moved files would be outside it.
                val narrower = (depth + 1 until path.size).take(3).map { "/" + path.take(it).joinToString("/") }
                return RecoveryRoute(listOf(root) + narrower.filter { sftp(login, it) == sftp }, sftp, provider.name,
                    sharesClientSignIn = provider.id in setOf("seedhost", "whatbox") && sftp.user == login.username)
            }
            return null
        }

        fun webDav(login: RemoteCredentials): Pair<String, String>? {
            val host = endpointUri(login.endpoint, alternatePort = 1443)?.host?.lowercase(Locale.ROOT) ?: return null
            if (ultraHost(host, login.username) && endpointUri(login.endpoint) != null)
                return "https://$host/webdav/" to login.username
            val encodedIp = rapidPremium.matchEntire(host)?.groupValues?.get(1) ?: return null
            if (encodedIp.split('-').any { part -> part.toInt().let { it > 255 || it.toString() != part } }) return null
            // RapidSeedbox documents the same dedicated IP in these Premium app and WebDAV hosts.
            // Its WebDAV login may be different. Leave it blank and never forward the application's password.
            return "https://dav-$encodedIp.a.seedbox.vip/" to ""
        }

        private fun ultraHost(host: String, account: String) = accountName.matches(account) &&
            host.endsWith(".usbx.me") &&
            host.removeSuffix(".usbx.me").split('.').let { it.size == 2 && it.first() == account && it.last().isNotEmpty() }

        private fun endpointUri(value: String, alternatePort: Int = 443): URI? = try {
            URI(value.trim()).takeIf { it.scheme.equals("https", true) && it.port in setOf(-1, 443, alternatePort) &&
                !it.host.isNullOrBlank() && it.rawUserInfo == null && it.rawQuery == null && it.rawFragment == null &&
                '%' !in it.rawPath.orEmpty() }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: java.net.URISyntaxException) {
            null
        }
    }
}
