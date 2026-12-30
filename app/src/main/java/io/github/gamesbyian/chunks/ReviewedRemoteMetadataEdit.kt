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
                        return@remote Result.Refused("The remote client refused the change.")
                    } catch (_: Exception) {
                        true
                    }
                    confirm(before, wanted, labels = action == TransferActionKind.LABELS, lost, waitMs, read)
                } catch (_: RemoteWriteOwnerFence.OwnerChanged) {
                    if (attempted) Result.Uncertain
                    else Result.Refused("The connection or this view changed. Nothing was sent.")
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
                val unchanged = if (labels) "labels have not changed" else "list has not changed"
                Result.NotConfirmed("The remote client answered, but its $unchanged.")
            }
            else -> {
                val noun = if (labels) "labels" else "list"
                val pronoun = if (labels) "them" else "it"
                Result.NotConfirmed("The $noun changed, but not in exactly the way that was asked. Check $pronoun again.")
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
