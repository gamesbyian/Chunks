package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.RemotePeerBans.Result
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.rpc.ClientLabelRefusedException
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Sends one reviewed change and confirms its exact result against a fresh observation. */
internal object ReviewedRemoteMetadataEdit {
    suspend fun <T : Any> send(
        environment: String?, hash: String, action: TransferActionKind, ownerCurrent: (() -> Boolean)?,
        before: T, wanted: T, waitMs: Long, read: suspend () -> T?, write: suspend () -> Unit
    ): Result {
        val inherited = currentCoroutineContext()[RemoteWriteOwnerFence]
        val fence = RemoteWriteOwnerFence {
            inherited?.ensureCurrent()
            ownerCurrent?.invoke() != false
        }
        return withContext(fence) {
            TransferActionLog.remote(environment, hash, action, ::recorded) { beforeWrite ->
                var attempted = false
                try {
                    RemoteWriteOwnerFence.check()
                    beforeWrite()
                    attempted = true
                    val lost = try {
                        write()
                        false
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (refused: ClientLabelRefusedException) {
                        return@remote Result.Refused(refused.reason)
                    } catch (_: ClientRefusedException) {
                        return@remote Result.Refused(tr("common.the_remote_client_refused_the_change",
                            "The remote client refused the change."))
                    } catch (_: Exception) {
                        true
                    }
                    confirm(before, wanted, labels = action == TransferActionKind.LABELS, lost, waitMs, read)
                } catch (_: RemoteWriteOwnerFence.OwnerChanged) {
                    if (attempted) Result.Uncertain
                    else Result.Refused(tr("reviewed_remote_metadata_edit.the_connection_or_this_view_changed_nothing",
                        "The connection or this view changed. Nothing was sent."))
                }
            }
        }
    }

    private suspend fun <T : Any> confirm(
        before: T, wanted: T, labels: Boolean, lost: Boolean, waitMs: Long, read: suspend () -> T?
    ): Result {
        var last: T? = null
        repeat(8) { attempt ->
            if (attempt > 0) delay(waitMs)
            RemoteWriteOwnerFence.check()
            last = try {
                read() ?: last
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                last
            }
            RemoteWriteOwnerFence.check()
            if (last == wanted) return Result.Verified
        }
        return when {
            last == null || lost && last == before -> Result.Uncertain
            last == before -> {
                val unchanged = if (labels) tr("reviewed_remote_metadata_edit.labels_have_not_changed", "labels have not changed") else tr("reviewed_remote_metadata_edit.list_has_not_changed",
                    "list has not changed")
                Result.NotConfirmed(tr("reviewed_remote_metadata_edit.the_remote_client_answered_but_its",
                    "The remote client answered, but its {unchanged}.",
                    unchanged))
            }
            else -> {
                val noun = if (labels) tr("reviewed_remote_metadata_edit.labels", "labels") else tr("reviewed_remote_metadata_edit.list", "list")
                val pronoun = if (labels) tr("common.them", "them") else tr("common.it", "it")
                Result.NotConfirmed(tr("reviewed_remote_metadata_edit.the_changed_but_not_in_exactly_the",
                    "The {noun} changed, but not in exactly the way that was asked. Check {pronoun} again.",
                    noun, pronoun))
            }
        }
    }

    private fun recorded(result: Result) = when (result) {
        Result.Verified -> TransferActionResult.VERIFIED
        is Result.NotConfirmed -> TransferActionResult.ACCEPTED
        Result.Uncertain -> TransferActionResult.UNCERTAIN
        is Result.Refused -> TransferActionResult.REFUSED
    }
}
