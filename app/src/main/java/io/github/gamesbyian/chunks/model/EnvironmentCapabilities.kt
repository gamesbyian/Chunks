package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.rpc.RemoteProbe
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** Engine-neutral operations whose availability can differ per environment. */
enum class EnvironmentOperation(private val labelMessage: Message) {
    LIST(message("common.transfer_list", "Transfer list")),
    ADD_MAGNET(message("model.environment_capabilities.add_a_magnet_link", "Add a magnet link")),
    ADD_TORRENT_FILE(message("model.environment_capabilities.add_a_torrent_file", "Add a .torrent file")),
    /** Optional: an Add with an explicitly chosen destination does not need it. */
    SERVER_DEFAULT_ADD_FOLDER(message("model.environment_capabilities.use_the_remote_clients_default_add_folder",
        "Use the remote client's default Add folder")),
    START_STOP(message("common.start_and_stop", "Start and stop")),
    FILE_PRIORITIES(message("common.file_list_and_priorities", "File list and priorities")),
    TRACKER_HEALTH(message("common.tracker_health", "Tracker health")),
    SESSION_REMOVE(message("model.environment_capabilities.remove_from_engine_session", "Remove from engine session")),
    COPY_TO_LOCAL(message("common.copy_files_to_this_device", "Copy files to this device")),
    FINISH_IN_ORDER(message("common.finish_in_order_2", "Finish in Order"));
    val label: String get() = labelMessage.text
}

/**
 * How Chunks knows whether an environment offers an operation. None of these
 * is proof that a particular command will succeed: every mutation keeps its
 * own readback. ADVERTISED is a server's method list, not an authorization.
 */
enum class CapabilityEvidence {
    /** Implemented by the local device engine bundled with this app build. */
    BUILT_IN,
    ADVERTISED,
    MISSING,
    /** Not pre-checked (no method list, not probed yet, or probe failed). */
    UNKNOWN,
    /** The concept does not apply to this kind of environment. */
    NOT_APPLICABLE
}

/**
 * One environment's capability evidence at one moment. Snapshots are keyed by
 * the exact environment ID; one server's probe never describes another.
 */
data class EnvironmentCapabilitySnapshot(
    val environment: EnvironmentId,
    val source: String,
    val observedAtEpochMillis: Long?,
    val evidence: Map<EnvironmentOperation, CapabilityEvidence>
) {
    fun of(operation: EnvironmentOperation): CapabilityEvidence =
        evidence[operation] ?: CapabilityEvidence.UNKNOWN

    data class Decision(val allowed: Boolean, val explanation: String)

    /**
     * Whether to offer [operation] now. MISSING and NOT_APPLICABLE refuse with
     * a reason; UNKNOWN is allowed but says it was not pre-checked, so the
     * command's own readback decides. An environment that is not LIVE refuses
     * regardless of capability.
     */
    fun decide(operation: EnvironmentOperation, availability: EnvironmentAvailability): Decision {
        when (availability) {
            EnvironmentAvailability.LOCKED -> return Decision(false, tr("common.client_is_locked", "Client is locked"))
            EnvironmentAvailability.OFFLINE -> return Decision(false, tr("common.client_is_offline", "Client is offline"))
            EnvironmentAvailability.STALE -> return Decision(false, tr("common.transfer_list_is_out_of_date_refresh",
                "Transfer list is out of date; refresh first"))
            EnvironmentAvailability.LIVE -> Unit
        }
        val proof = of(operation)
        // This DTO can be constructed by callers and must not elevate a
        // mistyped server snapshot into bundled-local command authority.
        if (proof == CapabilityEvidence.BUILT_IN &&
            (environment != EnvironmentSnapshots.LOCAL || source != "local engine")) {
            return Decision(false, tr("model.environment_capabilities.capability_evidence_belongs_to_the_wrong_engine",
                "{operationLabel}: capability evidence belongs to the wrong engine type",
                operation.label))
        }
        if (proof == CapabilityEvidence.ADVERTISED && environment == EnvironmentSnapshots.LOCAL) {
            return Decision(false, tr("model.environment_capabilities.a_remote_client_advertisement_cannot_authorize_the",
                "{operationLabel}: a remote client advertisement cannot authorize the local device engine",
                operation.label))
        }
        return when (proof) {
            CapabilityEvidence.BUILT_IN -> Decision(true, tr("model.environment_capabilities.built_into_the_local_device_engine",
                "{operationLabel}: built into the local device engine",
                operation.label))
            CapabilityEvidence.ADVERTISED -> Decision(true, tr("model.environment_capabilities.advertised_by_checked_again_when_used",
                "{operationLabel}: advertised by {source}; checked again when used",
                operation.label, source))
            CapabilityEvidence.UNKNOWN -> Decision(true, tr("model.environment_capabilities.not_pre_checked_on_the_result_is",
                "{operationLabel}: not pre-checked on {source}; the result is verified when used",
                operation.label, source))
            CapabilityEvidence.MISSING -> Decision(false, tr("model.environment_capabilities.does_not_offer_the_methods_it_needs",
                "{operationLabel}: {source} does not offer the methods it needs",
                operation.label, source))
            CapabilityEvidence.NOT_APPLICABLE -> Decision(false, tr("model.environment_capabilities.does_not_apply_here",
                "{operationLabel}: does not apply here",
                operation.label))
        }
    }
}

object EnvironmentCapabilities {
    /** The local engine's operations are part of this build, not negotiated. */
    fun local(environment: EnvironmentId = EnvironmentSnapshots.LOCAL, observedAtEpochMillis: Long? = null):
        EnvironmentCapabilitySnapshot {
        // A built-in capability is evidence about the bundled local engine, never
        // a shortcut for an arbitrary server profile with the same torrent hash.
        require(environment == EnvironmentSnapshots.LOCAL) {
            tr("model.environment_capabilities.local_engine_capabilities_cannot_be_attached_to",
                "Local engine capabilities cannot be attached to a remote client")
        }
        return EnvironmentCapabilitySnapshot(environment, "local engine", observedAtEpochMillis,
            EnvironmentOperation.entries.associateWith {
                when (it) {
                    // Server-side concepts with no local-engine counterpart.
                    EnvironmentOperation.COPY_TO_LOCAL,
                    EnvironmentOperation.SERVER_DEFAULT_ADD_FOLDER -> CapabilityEvidence.NOT_APPLICABLE
                    else -> CapabilityEvidence.BUILT_IN
                }
            })
    }

    /** Grades one server's own read-only probe. */
    fun fromProbe(environment: EnvironmentId, probe: RemoteProbe, observedAtEpochMillis: Long?): EnvironmentCapabilitySnapshot {
        require(environment != EnvironmentSnapshots.LOCAL) { tr("model.environment_capabilities.a_server_probe_cannot_describe_the_local",
            "A server probe cannot describe the local device") }
        val graded = RemoteCapabilities.grade(probe)
        val evidence = HashMap<EnvironmentOperation, CapabilityEvidence>()
        for (g in graded) {
            val operation = g.feature.operation ?: continue
            evidence[operation] = when (g.status) {
                RemoteCapabilities.Status.ADVERTISED -> CapabilityEvidence.ADVERTISED
                RemoteCapabilities.Status.MISSING -> CapabilityEvidence.MISSING
                RemoteCapabilities.Status.UNKNOWN -> CapabilityEvidence.UNKNOWN
            }
        }
        return EnvironmentCapabilitySnapshot(environment, tr("model.environment_capabilities.rtorrent", "rTorrent {version}", probe.version), observedAtEpochMillis, evidence)
    }

    /** A server whose probe has not run or did not answer: everything UNKNOWN, nothing MISSING. */
    fun unprobed(environment: EnvironmentId) =
        EnvironmentCapabilitySnapshot(environment, tr("common.this_remote_client", "this remote client"), null, emptyMap())
}
