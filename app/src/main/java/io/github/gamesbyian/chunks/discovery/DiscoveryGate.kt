package io.github.gamesbyian.chunks.discovery

import android.content.Context

/**
 * The single master switch for Chunks-managed torrent discovery
 * (D-DISCOVERY-20261029, docs/INTAKE-QUEUE-AND-POLICIES.md). Off until the user
 * enables it. Every discovery-triggered network request, refresh and Add
 * submission must hold a [Ticket] and re-check it immediately before acting,
 * so turning Discovery off stops work already in flight at its next step.
 *
 * This gate covers discovery only. Manual Adds, Android Open with/Share,
 * separately authorized local watched-folder intake, existing transfers and
 * Create & Share never consult it.
 */
class DiscoveryGate(private val store: Store) {
    interface Store {
        fun read(): Settings
        /** Returns false when the change could not be confirmed on disk. */
        fun write(settings: Settings): Boolean
    }

    /** Saved switches. Sub-settings stay saved while Discovery is off but have no effect. */
    data class Settings(
        val enabled: Boolean = false,
        val automaticIntake: Boolean = false,
        val autoStartAfterIntake: Boolean = false
    )

    /** Proof that Discovery was on when work began; invalid as soon as it is turned off. */
    class Ticket internal constructor(internal val authority: Any)

    private data class State(val settings: Settings, val authority: Any = Any())
    @Volatile private var current = State(store.read())

    val settings: Settings get() = current.settings
    val enabled: Boolean get() = settings.enabled

    /** Automatic intake needs Discovery AND its own consent; auto-start additionally needs intake. */
    val automaticIntakeAllowed get() = settings.let { it.enabled && it.automaticIntake }
    val autoStartAllowed get() = settings.let { it.enabled && it.automaticIntake && it.autoStartAfterIntake }

    /** Null while Discovery is off: the caller must not start discovery work. */
    fun begin(): Ticket? = current.let { if (it.settings.enabled) Ticket(it.authority) else null }

    /** Re-check right before each network request or Add submission. */
    fun stillAllowed(ticket: Ticket): Boolean =
        current.let { it.settings.enabled && ticket.authority === it.authority }

    /** Serialize background publication with an explicit Discovery switch change. */
    @Synchronized
    internal fun publishIfAllowed(ticket: Ticket, publish: () -> Unit) {
        if (stillAllowed(ticket)) publish()
    }

    /**
     * Turn off live dispatch before attempting persistence. A failed write must
     * still leave the running gate off. Enabling requires a confirmed save.
     */
    @Synchronized
    fun setEnabled(on: Boolean): Boolean {
        val next = settings.copy(enabled = on)
        if (on) return update(next)
        current = State(next)
        return store.write(next)
    }

    @Synchronized
    fun setAutomaticIntake(on: Boolean): Boolean = saveConsent(settings.copy(automaticIntake = on,
        autoStartAfterIntake = settings.autoStartAfterIntake && on), revoking = !on)

    @Synchronized
    fun setAutoStart(on: Boolean): Boolean = saveConsent(
        settings.copy(autoStartAfterIntake = on && settings.automaticIntake), revoking = !on)

    private fun saveConsent(next: Settings, revoking: Boolean): Boolean {
        if (!revoking) return update(next)
        current = current.copy(settings = next)
        return store.write(next)
    }

    private fun update(next: Settings): Boolean {
        if (!store.write(next)) return false
        current = current.copy(settings = next)
        return true
    }

    /** Device-private persistence; a missing or unreadable value means off. */
    class PreferencesStore(context: Context) : Store {
        private val app = context.applicationContext
        private val prefs = context.applicationContext.getSharedPreferences("chunks_discovery_v1", Context.MODE_PRIVATE)
        override fun read() = try {
            Settings(prefs.getBoolean("enabled", false), prefs.getBoolean("automatic_intake", false),
                prefs.getBoolean("auto_start", false))
        } catch (_: RuntimeException) { Settings() }
        override fun write(settings: Settings) = try {
            if (!settings.enabled) DiscoveryWatch.withdraw(app)
            prefs.edit().putBoolean("enabled", settings.enabled).putBoolean("automatic_intake", settings.automaticIntake)
                .putBoolean("auto_start", settings.autoStartAfterIntake).commit()
        } catch (_: RuntimeException) { false }
    }
}
