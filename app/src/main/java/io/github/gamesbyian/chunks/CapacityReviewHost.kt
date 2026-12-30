package io.github.gamesbyian.chunks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A queue decision belongs to one visible review host and can only be offered once at a time. */
internal class CapacityReviewHost<Request : Any, Approval : Any> {
    private class Pending<Request, Approval>(val request: Request, val decision: CompletableDeferred<Approval?>)

    private var pending by mutableStateOf<Pending<Request, Approval>?>(null)
    @Volatile var lease: Any? = null
        private set

    suspend fun review(request: Request, owner: Any? = lease): Approval? = withContext(Dispatchers.Main.immediate) {
        if (owner == null || lease !== owner || pending != null) return@withContext null
        val prompt = Pending<Request, Approval>(request, CompletableDeferred())
        pending = prompt
        try {
            prompt.decision.await().takeIf { lease === owner }
        } finally {
            if (pending === prompt) pending = null
        }
    }

    @Composable
    fun Host(visible: Boolean = true, content: @Composable (Request, (Approval?) -> Unit) -> Unit) {
        if (!visible) return
        DisposableEffect(this) {
            lease = Any()
            onDispose {
                lease = null
                val abandoned = pending
                pending = null
                abandoned?.decision?.complete(null)
            }
        }
        pending?.let { prompt -> content(prompt.request) { prompt.decision.complete(it) } }
    }
}
