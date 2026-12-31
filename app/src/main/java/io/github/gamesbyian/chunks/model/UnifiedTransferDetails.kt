package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Read-only identity-bound detail evidence. It deliberately has no command callbacks,
 * no cached global "current server", and no implied permission to execute a mutation.
 */
enum class TransferDetailReadState(private val explanationMessage: Message) {
    ENVIRONMENT_MISSING(message("model.unified_transfer_details.this_client_is_no_longer_in_the",
        "This client is no longer in the observed list.")),
    LOCKED(message("model.unified_transfer_details.this_client_is_locked_transfer_details_are",
        "This client is locked. Transfer details are hidden.")),
    OFFLINE(message("model.unified_transfer_details.this_client_is_offline_its_transfer_state",
        "This client is offline. Its transfer state cannot be verified.")),
    STALE(message("model.unified_transfer_details.the_last_transfer_observation_is_out_of",
        "The last transfer observation is out of date. Refresh the owning client.")),
    INCOMPLETE(message("model.unified_transfer_details.the_owning_clients_inventory_is_incomplete_or",
        "The owning client's inventory is incomplete or unconfirmed.")),
    NOT_IN_CURRENT_LIST(message("model.unified_transfer_details.this_transfer_was_not_found_in_the",
        "This transfer was not found in the latest complete list. No removal is inferred.")),
    CURRENT(message("model.unified_transfer_details.transfer_found_in_a_complete_current_observation",
        "Transfer found in a complete, current observation of its owning client."));
    val explanation: String get() = explanationMessage.text
}

data class TransferDetailOperation(
    val operation: EnvironmentOperation,
    val evidence: CapabilityEvidence,
    /** Permission only to PRESENT an attempt for review; not a successful command. */
    val mayOfferAttempt: Boolean,
    val explanation: String
)

data class UnifiedTransferDetail(
    val key: UnifiedTransferKey,
    val readState: TransferDetailReadState,
    val observation: UnifiedTransferObservation?,
    val observedAtEpochMillis: Long?,
    val operations: List<TransferDetailOperation>,
    val readContinuity: InventoryReadContinuity? = null
)

/**
 * Project one exact environment+hash against its own observation and probe.
 *
 * A source's LIVE flag is insufficient without a timestamp and complete inventory;
 * a capability probe must belong to this same environment and be fresh. Unknown
 * capabilities are displayed as unknown, not as actionable promises. This screen
 * model never sends, queues, replays, or reconciles commands.
 */
object UnifiedTransferDetails {
    fun resolve(
        key: UnifiedTransferKey,
        sources: List<EnvironmentTransferSnapshot>,
        capability: EnvironmentCapabilitySnapshot?,
        nowEpochMillis: Long
    ): UnifiedTransferDetail {
        require(nowEpochMillis >= 0L) { tr("model.unified_transfer_details.observation_time_cannot_be_negative",
            "Observation time cannot be negative") }
        require(sources.map { it.environment }.toSet().size == sources.size) {
            tr("model.unified_transfer_details.cannot_resolve_duplicate_client_inventories", "Cannot resolve duplicate client inventories")
        }

        val source = sources.firstOrNull { it.environment == key.environment }
        val timestamp = source?.observedAtEpochMillis
        val currentTime = timestamp != null && timestamp >= 0L &&
            timestamp <= nowEpochMillis &&
            nowEpochMillis - timestamp <= EnvironmentSnapshots.SERVER_INVENTORY_FRESH_MS
        val observed = source?.transfers?.firstOrNull { it.key == key }
        val state = when {
            source == null -> TransferDetailReadState.ENVIRONMENT_MISSING
            source.availability == EnvironmentAvailability.LOCKED -> TransferDetailReadState.LOCKED
            source.availability == EnvironmentAvailability.OFFLINE -> TransferDetailReadState.OFFLINE
            source.availability == EnvironmentAvailability.STALE ||
                (timestamp != null && !currentTime) -> TransferDetailReadState.STALE
            !source.inventoryComplete || !currentTime -> TransferDetailReadState.INCOMPLETE
            observed == null -> TransferDetailReadState.NOT_IN_CURRENT_LIST
            else -> TransferDetailReadState.CURRENT
        }

        val matching = capability?.takeIf { it.environment == key.environment }
        val capabilityFresh = matching?.let { snapshot ->
            // Bundled local-engine features are build facts, not an expiring remote probe.
            (snapshot.environment == EnvironmentSnapshots.LOCAL &&
                snapshot.source == "local engine") ||
                (snapshot.observedAtEpochMillis?.let { it >= 0L && it <= nowEpochMillis &&
                    nowEpochMillis - it <= EnvironmentSnapshots.SERVER_INVENTORY_FRESH_MS } == true)
        } == true
        val operations = EnvironmentOperation.entries.map { operation ->
            val candidate = if (capabilityFresh) matching!!.of(operation) else CapabilityEvidence.UNKNOWN
            // A same-ID DTO can still carry a capability from the wrong engine
            // family. Local build facts must never become remote authorization,
            // and an rTorrent advertisement cannot describe a local operation.
            val wrongProvenance = (candidate == CapabilityEvidence.BUILT_IN &&
                (key.environment != EnvironmentSnapshots.LOCAL ||
                    matching?.source != "local engine")) ||
                (candidate == CapabilityEvidence.ADVERTISED &&
                    key.environment == EnvironmentSnapshots.LOCAL)
            val evidence = if (wrongProvenance) CapabilityEvidence.UNKNOWN else candidate
            val ready = state == TransferDetailReadState.CURRENT &&
                (evidence == CapabilityEvidence.BUILT_IN ||
                    evidence == CapabilityEvidence.ADVERTISED)
            val explanation = when {
                state != TransferDetailReadState.CURRENT ->
                    tr("model.unified_transfer_details.unavailable", "Unavailable: {explanation}", state.explanation)
                !capabilityFresh ->
                    tr("model.unified_transfer_details.capability_has_not_been_checked_recently_for",
                        "Capability has not been checked recently for this exact client.")
                wrongProvenance ->
                    tr("model.unified_transfer_details.capability_evidence_belongs_to_the_wrong_engine",
                        "Capability evidence belongs to the wrong engine type; check this client again.")
                evidence == CapabilityEvidence.BUILT_IN ->
                    tr("model.unified_transfer_details.built_into_the_local_device_engine_any",
                        "Built into the local device engine. Any change still needs an observed result.")
                evidence == CapabilityEvidence.ADVERTISED ->
                    tr("model.unified_transfer_details.advertised_by_authorization_and_command_results_remain",
                        "Advertised by {source}. Authorization and command results remain unverified.",
                        matching!!.source)
                evidence == CapabilityEvidence.MISSING ->
                    tr("model.unified_transfer_details.not_advertised_by", "Not advertised by {source}.", matching!!.source)
                evidence == CapabilityEvidence.NOT_APPLICABLE ->
                    tr("model.unified_transfer_details.this_operation_does_not_apply_to_this",
                        "This operation does not apply to this client.")
                else -> tr("model.unified_transfer_details.capability_unknown_check_this_client_before_offering",
                    "Capability unknown. Check this client before offering an action.")
            }
            TransferDetailOperation(operation, evidence, ready, explanation)
        }
        // The locked environment is a privacy boundary: never leak cached names or
        // rates even if a bad caller accidentally supplies rows alongside LOCKED.
        return UnifiedTransferDetail(
            key = key,
            readState = state,
            observation = if (state == TransferDetailReadState.LOCKED ||
                state == TransferDetailReadState.ENVIRONMENT_MISSING ||
                state == TransferDetailReadState.OFFLINE ||
                state == TransferDetailReadState.NOT_IN_CURRENT_LIST) null else observed,
            observedAtEpochMillis = if (state == TransferDetailReadState.LOCKED) null else timestamp,
            operations = operations,
            readContinuity = source?.readContinuity?.takeIf { observed != null &&
                (state == TransferDetailReadState.CURRENT || state == TransferDetailReadState.STALE && currentTime) }
        )
    }
}
