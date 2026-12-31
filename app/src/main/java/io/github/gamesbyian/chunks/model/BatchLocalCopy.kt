package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.engine.LocalAddResult
import java.util.Locale
import kotlinx.coroutines.CancellationException

/**
 * Batch **Copy Transfer to the local device**: add each selected server transfer to the
 * local engine as a new magnet job in metadata-only mode at the local device's
 * verified default Place. Job-only: no payload is fetched until the user
 * starts it, and the server transfers are never changed. Magnets carry the
 * v1 identity and only *public* tracker URLs (private transfers: identity
 * only). Stops at the first Add whose outcome is unknown; nothing retried.
 */
internal object BatchLocalCopy {
    const val MAX_ITEMS = 100

    data class Item(val infoHash: String, val name: String, val sourceDirectory: String? = null)

    enum class Result(val label: String) {
        ADDED("added to the local device (metadata only; start it when ready)"),
        ALREADY_ON_LOCAL("already on the local device (not added again)"),
        REFUSED("not added (the local device refused it)"),
        NO_MAGNET("skipped: no matching v1-only magnet"),
        UNCONFIRMED("not confirmed — check the local device list; not retried"),
        NOT_RUN("not attempted (the batch stopped earlier)")
    }

    /** A positive local Add/duplicate classification is insufficient on its
     * own for source-job retirement or portable preferences. Require an
     * independent exact-hash inventory observation on the local device. */
    fun observedDestinationForMove(result: Result, seen: TransferMove.Observation): Boolean =
        (result == Result.ADDED || result == Result.ALREADY_ON_LOCAL) &&
            seen == TransferMove.Observation.Present

    data class Report(val results: List<Pair<Item, Result>>) {
        fun count(r: Result) = results.count { it.second == r }
        fun summary(): String = "${count(Result.ADDED)} added to the local device, ${count(Result.ALREADY_ON_LOCAL)} " +
            "already there" + listOf(Result.REFUSED, Result.NO_MAGNET, Result.UNCONFIRMED, Result.NOT_RUN)
                .filter { count(it) > 0 }.joinToString("") { ", ${count(it)} ${it.name.lowercase(Locale.ROOT).replace('_', ' ')}" } +
            ". Remote transfers were not changed; local jobs wait for metadata and download only after you start them."
    }

    fun validate(items: List<Item>): String? = when {
        items.isEmpty() -> "Select at least one transfer."
        items.size > MAX_ITEMS -> "Copy at most $MAX_ITEMS transfers at a time."
        items.map { it.infoHash.lowercase(Locale.ROOT) }.toSet().size != items.size ->
            "The selection contains a duplicate transfer."
        else -> null
    }

    suspend fun run(
        items: List<Item>,
        /** The handoff magnet for one item, or null when it has no v1 identity. Read-only. */
        magnetFor: suspend (Item) -> String?,
        addMetadataOnly: suspend (String) -> LocalAddResult
    ): Report {
        require(validate(items) == null) { validate(items)!! }
        val results = ArrayList<Pair<Item, Result>>()
        var stopped = false
        for (item in items) {
            if (stopped) { results += item to Result.NOT_RUN; continue }
            val magnet = try { magnetFor(item) } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { null }
            val topics = try { magnet?.let { TorrentMagnetTopics.parse(it) } }
                catch (_: IllegalArgumentException) { null }
            val expected = item.infoHash.lowercase(Locale.ROOT)
            if (magnet == null || topics?.btih != expected || topics.btmh != null) {
                results += item to Result.NO_MAGNET
                continue
            }
            val outcome = try { addMetadataOnly(magnet) } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { null }
            results += item to when (outcome) {
                is LocalAddResult.FetchingMetadata, is LocalAddResult.AddedStopped -> {
                    val row = if (outcome is LocalAddResult.FetchingMetadata) outcome.status
                        else (outcome as LocalAddResult.AddedStopped).status
                    if (row.infoHash == expected && row.nativeReviewToken.isNotBlank() &&
                        (row.verifiedV2Identity == null || row.verifiedV2Identity.v1 == expected)) Result.ADDED
                    else { stopped = true; Result.UNCONFIRMED }
                }
                is LocalAddResult.Refused ->
                    if (outcome.reason.contains("already", ignoreCase = true)) Result.ALREADY_ON_LOCAL
                    else Result.REFUSED
                null -> { stopped = true; Result.UNCONFIRMED }
            }
        }
        return Report(results)
    }
}
