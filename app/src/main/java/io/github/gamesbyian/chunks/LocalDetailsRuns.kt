package io.github.gamesbyian.chunks

import androidx.compose.runtime.mutableStateMapOf
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalCommandResult
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Local Details work survives the row leaving composition during removal or a native file check. */
internal object LocalDetailsRuns {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val running = mutableStateMapOf<String, Boolean>()
    val outcomes = mutableStateMapOf<String, String>()
    /** Locators trigger fresh reads only. Results and running state belong to the complete key. */
    val revisions = mutableStateMapOf<String, Int>()

    private sealed interface Check {
        data object Running : Check
        data class Finished(val text: String) : Check
    }

    private val checks = mutableStateMapOf<LocalFolderOwner, Check>()
    private val completedChecks = LinkedHashSet<LocalFolderOwner>()

    const val ENGINE_UNAVAILABLE = "The local engine is not running. Nothing was changed."
    const val LOCKED = "Another change to this device's transfers is in progress. Nothing was changed."

    private const val RECENT_CHECKS = 64
    private const val CHECKING = "Checking every piece. The transfer stops again by itself when the check ends."

    /** False when another local change holds the shared fence. */
    fun run(infoHash: String, outcomeKey: String = infoHash, block: suspend () -> String?): Boolean {
        synchronized(this) {
            if (running[outcomeKey] == true) return false
            if (!LocalMutationFence.revision.beginMutation()) {
                outcomes[outcomeKey] = LOCKED
                return false
            }
            outcomes.remove(outcomeKey)
            running[outcomeKey] = true
        }
        execute(settled = {
            running.remove(outcomeKey)
            revisions[infoHash] = (revisions[infoHash] ?: 0) + 1
        }) {
            val text = try {
                block()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                "The result could not be confirmed. Refresh before another change; nothing was retried."
            }
            if (text != null) outcomes[outcomeKey] = text
        }
        return true
    }

    fun checking(owner: LocalFolderOwner) = checks[owner] == Check.Running

    fun checkFeedback(owner: LocalFolderOwner): String? = when (val check = checks[owner]) {
        Check.Running -> CHECKING
        is Check.Finished -> check.text
        null -> null
    }

    fun recheck(owner: LocalFolderOwner, block: () -> LocalCommandResult?) {
        synchronized(this) {
            if (checking(owner)) return
            if (!LocalMutationFence.revision.beginMutation()) {
                recordCheck(owner, recheckOutcomeText(false, null))
                return
            }
            completedChecks.remove(owner)
            checks[owner] = Check.Running
        }
        var text: String? = null
        execute(settled = {
            val result = text
            if (result == null) checks.remove(owner) else recordCheck(owner, result)
        }) {
            val result = try {
                block()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
            text = recheckOutcomeText(true, result)
        }
    }

    /** Only display feedback is bounded here, never a running check or deletion outcome. */
    private fun recordCheck(owner: LocalFolderOwner, text: String) {
        completedChecks.remove(owner)
        completedChecks.add(owner)
        checks[owner] = Check.Finished(text)
        if (completedChecks.size > RECENT_CHECKS) {
            val first = completedChecks.first()
            completedChecks.remove(first)
            checks.remove(first)
        }
    }

    private fun execute(settled: () -> Unit, work: suspend () -> Unit) {
        scope.launch {
            try {
                work()
            } finally {
                LocalMutationFence.revision.settledMutation()
                synchronized(this@LocalDetailsRuns) { settled() }
            }
        }
    }
}

internal fun recheckOutcomeText(fenced: Boolean, result: LocalCommandResult?): String {
    if (!fenced) return "Another change to this device's transfers is in progress. Nothing was checked."
    val status = result?.status
    return when (result?.outcome) {
        LocalCommandOutcome.VERIFIED -> {
            val percent = (status?.progressPpm ?: 0) / 10_000.0
            "Check finished: " + String.format(java.util.Locale.ROOT, "%.1f", percent) +
                "% verified on this device. The transfer is still stopped."
        }
        LocalCommandOutcome.UNCERTAIN ->
            "The check is still running. The transfer stops again by itself when it finishes, or you can Stop it now."
        LocalCommandOutcome.REFUSED ->
            "This transfer can be rechecked only while it is stopped with known files."
        LocalCommandOutcome.NOT_FOUND, null ->
            "This transfer is no longer on this device. Nothing was checked."
    }
}

/** The card and Details use the same full registration and Place for check feedback. */
internal fun localRecheckOwner(row: UnifiedTransferObservation): LocalFolderOwner? {
    if (row.key.environment != EnvironmentSnapshots.LOCAL || row.localIdentityUnresolved || row.metadataPending != false)
        return null
    val token = row.localRegistration?.takeIf { it.isNotBlank() } ?: return null
    val place = row.reportedSaveFolder?.takeIf { it.isNotBlank() } ?: return null
    return LocalFolderOwner(row.key.identity, token, place)
}
