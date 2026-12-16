package io.github.gamesbyian.chunks.rpc

/** Keep the exact pre-read across acquisition of the device mutation fence. */
internal interface ReviewedLocalLifecycle {
    suspend fun setStartedReviewed(hash: String, started: Boolean, registration: LocalJobRegistration?)
    suspend fun removeReviewed(hash: String, deleteData: Boolean, registration: LocalJobRegistration?)
    suspend fun recheckReviewed(hash: String, registration: LocalJobRegistration?)
}
