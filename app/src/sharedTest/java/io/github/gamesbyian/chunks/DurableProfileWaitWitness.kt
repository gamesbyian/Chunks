package io.github.gamesbyian.chunks

/** Test-only, bounded evidence from the existing profile wait; never stores a credential or ID. */
internal object DurableProfileWaitWitness {
    enum class Journey(val label: String, val logTag: String) {
        STOP("stop", "ChunksStopDeath"), REMOVE("remove", "ChunksRemoveDeath"),
        ADD_FAULT("add-fault", "ChunksAddFault")
    }

    data class Counts(val total: Int, val backend: Int, val endpoint: Int) {
        init {
            require(total >= 0 && backend in 0..total && endpoint in 0..backend)
        }
    }

    fun receipt(journey: Journey, counts: Counts?, remembering: Boolean?, rosterPresent: Boolean?): String {
        fun bounded(count: Int?): String = count?.coerceAtMost(13)?.toString() ?: "unavailable"
        return "CHUNKS_SAFE_DIAG durable-profile journey=${journey.label} " +
            "lastRows=${bounded(counts?.total)} lastBackend=${bounded(counts?.backend)} " +
            "lastEndpoint=${bounded(counts?.endpoint)} " +
            "rememberingAtFailure=${remembering ?: "unavailable"} " +
            "rosterPresentAtFailure=${rosterPresent ?: "unavailable"}"
    }
}
