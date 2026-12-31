package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.TorrentLinkTransport
import io.github.gamesbyian.chunks.TorrentLinkTransportRefusal
import io.github.gamesbyian.chunks.WebTraffic
import io.github.gamesbyian.chunks.create.PublicReleaseListing.Result
import io.github.gamesbyian.chunks.defaultTorrentLinkRoute
import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import java.net.InetAddress
import java.net.URI
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * One reviewed release write to root-hosted Gitea or GitHub.com. The access token is used for this call only and
 * never stored. Every write is preceded by an anonymous state check and a signed account check, sent once, and
 * followed by an anonymous readback. A lost reply is reported as uncertain and is never replayed.
 */
internal class PublicReleasePublisher(
    resolve: ((String) -> List<InetAddress>)? = null,
    transport: TorrentLinkTransport? = null
) {
    private val route = defaultTorrentLinkRoute(WebTraffic.PUBLISHING, resolve = resolve, transport = transport)
    private val listing = PublicReleaseListing(route)

    enum class Action { PUBLISH, REVISE, WITHDRAW }

    enum class Outcome(private val descriptionMessage: Message) {
        INVALID(message("create.public_release_publisher.check_the_repository_url_login_tag_access",
            "Check the repository URL, login, tag, access token and text length. Nothing was sent.")),
        NOT_READY(message("create.public_release_publisher.the_release_state_changed_a_draft_already",
            "The release state changed, a draft already uses this tag or the site could not be reached. Check the listing again. " +
            "Nothing was sent.")),
        WRONG_ACCOUNT(message("create.public_release_publisher.the_token_did_not_sign_in_as",
            "The token did not sign in as the release author. Nothing was sent.")),
        REFUSED(message("create.public_release_publisher.the_site_refused_the_change_check_the",
            "The site refused the change. Check the token permissions and repository, then check the listing.")),
        UNCERTAIN(message("create.public_release_publisher.the_reply_was_lost_or_unexpected_the",
            "The reply was lost or unexpected. The change may have happened. Check the listing before trying again.")),
        PUBLISHED(message("create.public_release_publisher.published_the_public_listing_and_release_matched",
            "Published. The public listing and release matched at last check. Seeding is unverified.")),
        REVISED(message("create.public_release_publisher.updated_the_public_title_and_text_now",
            "Updated. The public title and text now match this share. Earlier text may remain in caches and feeds.")),
        WITHDRAWN(message("create.public_release_publisher.converted_to_a_draft_the_page_omits",
            "Converted to a draft. The page omits it and the anonymous tag lookup returned 404. This does not prove deletion or " +
            "remove copies."));
        val description: String get() = descriptionMessage.text
    }

    class Report(val outcome: Outcome, val listing: Result?)

    /** The action history keeps the torrent, the kind of change and the result. It never holds the site, account or token. */
    fun run(action: Action, repo: String, author: String, tag: String, entry: PublicShareManifest, page: Int, token: String,
            reviewed: PublicReleaseListing.Received? = null, current: () -> Boolean): Report =
        TransferActionLog.blocking(EnvironmentSnapshots.LOCAL.value, TransferActionKind.RELEASE, entry::recordIdentity,
            { report: Report -> when (report.outcome) {
                Outcome.PUBLISHED, Outcome.REVISED, Outcome.WITHDRAWN -> TransferActionResult.VERIFIED
                Outcome.UNCERTAIN -> TransferActionResult.UNCERTAIN
                else -> TransferActionResult.REFUSED
            } }) { send(action, repo, author, tag, entry, page, token, reviewed, current) }

    private fun send(action: Action, repo: String, author: String, tag: String, entry: PublicShareManifest, page: Int, token: String,
            reviewed: PublicReleaseListing.Received?,
            current: () -> Boolean): Report {
        val uri = PublicReleaseListing.repository(repo)
        if (uri == null || !PublicReleaseListing.segment.matches(author) || !PublicReleaseListing.segment.matches(tag) ||
            page !in 1..100 || !TOKEN.matches(token))
            return Report(Outcome.INVALID, null)
        val draft = PublicReleaseListing.Draft(entry)
        if (PublicReleaseListing.topic(draft.title, draft.body) != entry.magnet) return Report(Outcome.INVALID, null)
        val github = repo.startsWith("https://github.com/")
        fun stillReviewed(observed: PublicReleaseListing.Observation?): Boolean =
            reviewed != null && observed != null && reviewed.id == observed.id &&
                reviewed.revision == observed.preview()?.revision
        val inspection = try {
            listing.inspect(repo, author, tag, draft, if (action == Action.PUBLISH) 1 else page,
                checkMissingTag = action == Action.PUBLISH, current = current)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return Report(Outcome.NOT_READY, null)
        }
        val before = inspection.outcome
        val id = inspection.release?.id
        val ready = when (action) {
            Action.PUBLISH -> before == Result.TAG_NOT_FOUND
            Action.REVISE -> before in setOf(Result.TITLE, Result.BODY, Result.BOTH) && id != null
            Action.WITHDRAW -> before == Result.MATCH && id != null
        }
        if (!ready || (action != Action.PUBLISH && !stillReviewed(inspection.release))) return Report(Outcome.NOT_READY, before)
        val signIn = if (github) mapOf("Authorization" to "Bearer $token", "Accept" to "application/vnd.github+json",
            "X-GitHub-Api-Version" to "2022-11-28") else mapOf("Authorization" to "token $token")
        val self = if (github) URI("https://api.github.com/user") else uri.resolve("/api/v1/user")
        val login = try {
            listing.read(self, "", current, signIn)?.let { ExactRpcJson.objectBody(it).opt("login") }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
        if (login != author || !current()) return Report(Outcome.WRONG_ACCOUNT, before)

        val releases = listing.api(uri, github)
        if (action == Action.PUBLISH) {
            // An anonymous 404 cannot see a draft. Ask the signed-in author before creating a second release.
            val signedList = try {
                listing.read(releases, if (github) "?per_page=100&page=1" else "?limit=50&page=1", current, signIn)
                    ?.let(ExactRpcJson::arrayBody)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
            if (signedList == null || !current() ||
                (0 until signedList.length()).any { signedList.optJSONObject(it)?.opt("tag_name") == tag })
                return Report(Outcome.NOT_READY, before)
        }
        // Account verification may have taken time. Re-read the anonymous listing and detail.
        // These APIs do not guarantee a conditional PATCH. Another editor can still race the write.
        if (action != Action.PUBLISH) {
            val fresh = try {
                listing.inspect(repo, author, tag, draft, page, current = current)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                PublicReleaseListing.Inspection(Result.UNCONFIRMED)
            }
            if (!current() || fresh.outcome != before || !stillReviewed(fresh.release))
                return Report(Outcome.NOT_READY, fresh.outcome)
        }
        val (target, body) = when (action) {
            Action.PUBLISH -> URI("$releases") to JSONObject().put("tag_name", tag).put("name", draft.title)
                .put("body", draft.body).put("draft", false).put("prerelease", false)
            Action.REVISE -> URI("$releases/$id") to JSONObject().put("name", draft.title).put("body", draft.body)
            Action.WITHDRAW -> URI("$releases/$id") to JSONObject().put("draft", true)
        }
        val bytes = body.toString().encodeToByteArray()
        if (bytes.size > 16 * 1024) return Report(Outcome.INVALID, before)
        val headers = signIn + ("Content-Type" to "application/json")
        val status = try {
            val pins = route.publicPins(target.host, current) ?: return Report(Outcome.NOT_READY, before)
            val hop = if (action == Action.PUBLISH) route.transport.postJsonSigned(target, pins, 15000, headers, bytes, current)
                else route.transport.patchJsonSigned(target, pins, 15000, headers, bytes, current)
            hop.use { it.status }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: TorrentLinkTransportRefusal) {
            // Raised by the pinned route checks before any request byte is written.
            return Report(Outcome.NOT_READY, before)
        } catch (_: Exception) {
            null
        }
        // Read back without the token whatever the reply said. The write is never repeated here.
        val readback = try {
            listing.inspect(repo, author, tag, draft, if (action == Action.PUBLISH) 1 else page,
                checkMissingTag = action == Action.WITHDRAW, current = current)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            PublicReleaseListing.Inspection(Result.UNCONFIRMED)
        }
        val after = readback.outcome
        val done = when (action) {
            Action.PUBLISH -> after == Result.MATCH
            Action.REVISE -> after == Result.MATCH && readback.release?.id == id
            Action.WITHDRAW -> after == Result.TAG_NOT_FOUND
        }
        val unchanged = when (action) {
            Action.PUBLISH -> after == Result.ABSENT
            Action.REVISE -> after == before
            Action.WITHDRAW -> after == Result.MATCH
        }
        val outcome = when {
            done -> when (action) {
                Action.PUBLISH -> Outcome.PUBLISHED
                Action.REVISE -> Outcome.REVISED
                Action.WITHDRAW -> Outcome.WITHDRAWN
            }
            status != null && status in 400..499 && status != 408 && unchanged -> Outcome.REFUSED
            else -> Outcome.UNCERTAIN
        }
        return Report(outcome, after)
    }

    private companion object {
        val TOKEN = Regex("[A-Za-z0-9_.-]{20,255}")
    }
}
