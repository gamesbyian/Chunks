package io.github.gamesbyian.chunks.routing

import io.github.gamesbyian.chunks.media.MediaConfidence
import io.github.gamesbyian.chunks.media.MediaFileHint
import io.github.gamesbyian.chunks.media.MediaKind
import io.github.gamesbyian.chunks.media.MediaRecognizer
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.fileLabelExtension
import java.util.Locale
import java.util.TreeSet

private val routingExtension = Regex("[a-zA-Z0-9]{1,16}")

sealed interface RoutingCondition {
    data class Extension(val value: String) : RoutingCondition {
        init { require(value.removePrefix(".").matches(routingExtension)) }
    }
    data class EveryExtension(val value: String) : RoutingCondition {
        init { require(value.removePrefix(".").matches(routingExtension)) }
    }
    data class FileCount(val value: Int) : RoutingCondition { init { require(value in 1..2000) } }
    data class MinimumFiles(val value: Int) : RoutingCondition { init { require(value in 1..2000) } }
    data class MaximumFiles(val value: Int) : RoutingCondition { init { require(value in 1..2000) } }
    /** One of several values of the same kind is enough. The rule's own conditions must still all match. */
    data class AnyOf(val options: List<RoutingCondition>) : RoutingCondition {
        init {
            require(options.size in 2..16 && options.distinct().size == options.size)
            require(options.all { it is NameContains } || options.all { it is Extension } || options.all { it is TrackerHost })
        }
    }
    data class DisplayName(val value: String) : RoutingCondition {
        init { require(io.github.gamesbyian.chunks.model.TransferDisplayNames.validateAlias(value) == value) }
    }
    data class NameContains(val value: String) : RoutingCondition {
        init { require(value.isNotBlank() && value.length <= 256 && value.none(Char::isISOControl)) }
    }
    data class NameExcludes(val value: String) : RoutingCondition {
        init { require(value.isNotBlank() && value.length <= 256 && value.none(Char::isISOControl)) }
    }
    data class PrivateTorrent(val value: Boolean) : RoutingCondition
    data class Folder(val value: String) : RoutingCondition {
        init { require(value.isNotBlank() && value !in setOf(".", "..") && value.none { it == '/' || it == '\\' || it.isISOControl() }) }
    }
    data class TrackerHost(val value: String) : RoutingCondition {
        internal val canonical = requireNotNull(canonicalHost(value))
    }
    data class Kind(val value: MediaKind) : RoutingCondition {
        init { require(value != MediaKind.UNKNOWN) }
    }
    data class MinimumBytes(val value: Long) : RoutingCondition { init { require(value > 0) } }
    data class MaximumBytes(val value: Long) : RoutingCondition { init { require(value > 0) } }
}

sealed interface RoutingFallback {
    data object Ask : RoutingFallback
    data class Target(val environment: EnvironmentId) : RoutingFallback
}

enum class RoutingEvidenceField { FILES, TRACKERS, CLASSIFICATION, SIZE, ALIAS, NAME, PRIVACY }
internal enum class RoutingRuleStatus { NOT_MATCHED, MISSING_EVIDENCE, LOW_CONFIDENCE, MATCHED }

/** Facts shared during one routing decision. A null inventory has not been observed. */
internal class SmartRoutingEvaluator(
    private val name: String,
    private val files: List<String>?,
    trackerHosts: Set<String>?,
    private val sizeBytes: Long?,
    private val displayName: String?,
    private val privateTorrent: Boolean?,
) {
    init { require(sizeBytes == null || sizeBytes >= 0) }

    private val normalizedName by lazy(LazyThreadSafetyMode.NONE) { name.lowercase(Locale.ROOT) }
    private val extensions by lazy(LazyThreadSafetyMode.NONE) {
        files?.mapTo(TreeSet(String.CASE_INSENSITIVE_ORDER), String::fileLabelExtension)
    }
    private val folders by lazy(LazyThreadSafetyMode.NONE) {
        files?.let {
            val segments = TreeSet(String.CASE_INSENSITIVE_ORDER)
            for (path in it) {
                var start = 0
                for (index in path.indices) {
                    if (path[index] == '/' || path[index] == '\\') {
                        segments.add(path.substring(start, index))
                        start = index + 1
                    }
                }
            }
            segments
        }
    }
    private val hosts = trackerHosts?.mapTo(HashSet()) { requireNotNull(canonicalHost(it)) }
    private val classification by lazy(LazyThreadSafetyMode.NONE) {
        MediaRecognizer.recognize(name, files.orEmpty().map { MediaFileHint(it) })
    }

    data class Result(val status: RoutingRuleStatus, val missing: Set<RoutingEvidenceField> = emptySet())

    fun evaluate(conditions: List<RoutingCondition>, minimumConfidence: MediaConfidence): Result {
        val missing = linkedSetOf<RoutingEvidenceField>()
        var confidence = MediaConfidence.HIGH
        for (condition in conditions) {
            val fact = match(condition)
            if (fact.matched == false) return Result(RoutingRuleStatus.NOT_MATCHED)
            fact.missing?.let(missing::add)
            confidence = minOf(confidence, fact.confidence)
        }
        return when {
            missing.isNotEmpty() -> Result(RoutingRuleStatus.MISSING_EVIDENCE, missing)
            confidence < minimumConfidence -> Result(RoutingRuleStatus.LOW_CONFIDENCE)
            else -> Result(RoutingRuleStatus.MATCHED)
        }
    }

    private fun matchAny(options: List<RoutingCondition>): Match {
        var unknown: Match? = null
        for (option in options) {
            val result = match(option)
            // All options in a group use the same condition type and confidence.
            if (result.matched == true) return result
            if (result.matched == null && unknown == null) unknown = result
        }
        return unknown ?: Match(false)
    }

    private fun match(condition: RoutingCondition): Match = when (condition) {
        is RoutingCondition.AnyOf -> matchAny(condition.options)
        is RoutingCondition.Extension -> extensions?.let { Match(condition.value.removePrefix(".") in it, MediaConfidence.HIGH) }
            ?: Match(null, missing = RoutingEvidenceField.FILES)
        is RoutingCondition.EveryExtension -> extensions?.takeIf { it.isNotEmpty() }?.let {
            Match(it.size == 1 && condition.value.removePrefix(".") in it, MediaConfidence.HIGH)
        } ?: Match(null, missing = RoutingEvidenceField.FILES)
        is RoutingCondition.FileCount -> files?.takeIf { it.isNotEmpty() }?.let { files ->
            Match(files.size == condition.value, MediaConfidence.HIGH)
        } ?: Match(null, missing = RoutingEvidenceField.FILES)
        is RoutingCondition.MinimumFiles -> files?.takeIf { it.isNotEmpty() }?.let { files ->
            Match(files.size >= condition.value, MediaConfidence.HIGH)
        } ?: Match(null, missing = RoutingEvidenceField.FILES)
        is RoutingCondition.MaximumFiles -> files?.takeIf { it.isNotEmpty() }?.let { files ->
            Match(files.size <= condition.value, MediaConfidence.HIGH)
        } ?: Match(null, missing = RoutingEvidenceField.FILES)
        is RoutingCondition.Folder -> folders?.let { Match(condition.value in it, MediaConfidence.HIGH) }
            ?: Match(null, missing = RoutingEvidenceField.FILES)
        is RoutingCondition.DisplayName -> displayName?.let {
            Match(it == condition.value, MediaConfidence.HIGH)
        } ?: Match(null, missing = RoutingEvidenceField.ALIAS)
        is RoutingCondition.NameContains -> Match(normalizedName
            .contains(condition.value.lowercase(Locale.ROOT)), MediaConfidence.MEDIUM)
        // An unknown name has not been shown to leave anything out.
        is RoutingCondition.NameExcludes -> if (name.isBlank()) Match(null, missing = RoutingEvidenceField.NAME)
            else Match(!normalizedName.contains(condition.value.lowercase(Locale.ROOT)), MediaConfidence.MEDIUM)
        is RoutingCondition.PrivateTorrent -> privateTorrent?.let { Match(it == condition.value, MediaConfidence.HIGH) }
            ?: Match(null, missing = RoutingEvidenceField.PRIVACY)
        is RoutingCondition.TrackerHost -> hosts?.let { Match(condition.canonical in it, MediaConfidence.HIGH) }
            ?: Match(null, missing = RoutingEvidenceField.TRACKERS)
        is RoutingCondition.Kind -> when {
            classification.kind == MediaKind.UNKNOWN -> Match(null, missing = RoutingEvidenceField.CLASSIFICATION)
            else -> Match(classification.kind == condition.value, classification.confidence)
        }
        is RoutingCondition.MinimumBytes -> sizeBytes?.let { Match(it >= condition.value, MediaConfidence.HIGH) }
            ?: Match(null, missing = RoutingEvidenceField.SIZE)
        is RoutingCondition.MaximumBytes -> sizeBytes?.let { Match(it <= condition.value, MediaConfidence.HIGH) }
            ?: Match(null, missing = RoutingEvidenceField.SIZE)
    }

    private data class Match(val matched: Boolean?, val confidence: MediaConfidence = MediaConfidence.NONE,
                             val missing: RoutingEvidenceField? = null)
}

private val hostLabel = Regex("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?")

internal fun canonicalHost(value: String): String? {
    val host = value.lowercase(Locale.ROOT).removeSuffix(".")
    if (host.length !in 1..253) return null
    return host.takeIf { it.split('.').all { label -> label.length in 1..63 &&
        hostLabel.matches(label) } }
}
