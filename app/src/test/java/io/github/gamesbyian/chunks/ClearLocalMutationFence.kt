package io.github.gamesbyian.chunks

/**
 * The fence is process-wide, and a settled change keeps it raised until the next list is accepted. A test that raises it
 * ends with this, and one that reads local data starts with it: otherwise its result depends on which class ran before.
 */
internal fun clearLocalMutationFence() = LocalMutationFence.revision.let {
    it.settledMutation()
    it.acceptObservation(it.snapshot(), emptyList<Any>())
}
