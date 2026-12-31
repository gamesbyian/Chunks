package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.rpc.readAtMost
import java.io.File
import io.github.gamesbyian.chunks.l10n.tr

/** Explicit opt-outs are independent of the evictable assignment/artwork caches. Call off main. */
interface MediaAutomationPreferences {
    fun isExcluded(key: MediaTransferKey): Boolean
    fun setExcluded(key: MediaTransferKey, excluded: Boolean)
}

/** An explicit enable can lift a legacy block only for this exact verified identity.
 * Another opt-out at the pending magnet locator revokes any earlier exceptions. */
private class LookupRules(
    val excluded: MutableSet<MediaTransferKey> = linkedSetOf(),
    val exceptions: MutableSet<MediaTransferKey> = linkedSetOf()
) {
    fun blocked(key: MediaTransferKey): Boolean =
        key in excluded || key !in exceptions && key.earlierExclusions().any { it in excluded }

    fun change(key: MediaTransferKey, block: Boolean) {
        exceptions.remove(key)
        exceptions.removeAll { key in it.earlierExclusions() }
        if (block) {
            excluded.add(key)
        } else {
            excluded.remove(key)
            if (key.earlierExclusions().any { it in excluded }) exceptions.add(key)
        }
    }
}

class InMemoryMediaAutomationPreferences : MediaAutomationPreferences {
    private val rules = LookupRules()
    @Synchronized override fun isExcluded(key: MediaTransferKey) = rules.blocked(key)
    @Synchronized override fun setExcluded(key: MediaTransferKey, excluded: Boolean) = rules.change(key, excluded)
}

/** No automatic eviction: forgetting an opt-out must never silently restart provider requests. */
class FileMediaAutomationPreferences(private val file: File) : MediaAutomationPreferences {
    private var rules = LookupRules()
    private var readable = true
    init {
        try {
            if (file.exists()) {
                require(file.isFile)
                val bytes = file.inputStream().use { it.readAtMost(MAX_BYTES + 1) }
                require(bytes.size <= MAX_BYTES)
                val json = Json.parse(bytes.toString(Charsets.UTF_8))
                val version = json["v"]?.int
                require(version == 1 || version == 2)
                val items = requireNotNull(json["excluded"]?.array)
                items.forEach { rules.excluded.add(MediaTransferKey(requireNotNull(it.string))) }
                json["exceptions"]?.let { saved ->
                    requireNotNull(saved.array).forEach {
                        val key = MediaTransferKey(requireNotNull(it.string))
                        require(key !in rules.excluded && key.earlierExclusions().any { it in rules.excluded })
                        // A v1 file could grant a Local hybrid exception only against
                        // its btih. It cannot waive a newly recognized btmh opt-out.
                        val local = key.localOwner()
                        if (version == 1 && local?.identity?.v1 != null && local.identity.v2 != null) {
                            val original = MediaTransferKey("${local.environment.value}|${local.identity.v1}")
                            require(original in rules.excluded)
                            if (key.earlierExclusions().any { it != original && it in rules.excluded }) return@forEach
                        }
                        rules.exceptions.add(key)
                    }
                }
            }
        } catch (_: Exception) { readable = false }
    }
    @Synchronized override fun isExcluded(key: MediaTransferKey) = !readable || rules.blocked(key)
    @Synchronized override fun setExcluded(key: MediaTransferKey, excluded: Boolean) {
        try {
            check(readable) { tr("media.media_automation_preferences.automatic_lookup_preferences_need_recovery",
                "Automatic lookup preferences need recovery") }
            val next = LookupRules(rules.excluded.toMutableSet(), rules.exceptions.toMutableSet())
            next.change(key, excluded)
            val text = Json.obj("v" to Json.num(2),
                "excluded" to Json.arr(next.excluded.map { Json.Str(it.value) }),
                "exceptions" to Json.arr(next.exceptions.map { Json.Str(it.value) })).encode()
            val bytes = text.encodeToByteArray()
            require(bytes.size <= MAX_BYTES)
            MediaFiles.writeVerified(file, bytes)
            rules = next
        } catch (failure: Exception) {
            // Includes failures before temp creation: the reported pause must actually stop lookup.
            readable = false
            throw failure
        }
    }
    private companion object {
        const val MAX_BYTES = 1_000_000
    }
}
