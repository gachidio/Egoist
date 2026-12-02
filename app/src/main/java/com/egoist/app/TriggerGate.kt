package com.egoist.app

import java.util.Locale

internal enum class RecognitionProfile(
    val verifyIsoThreshold: Float,
    val rescueIsoThreshold: Float,
) {
    /** Default production profile validated in Phase 2 (`clean_shared_verify_v50_rescue_dev`). */
    V50_RDEV(verifyIsoThreshold = 0.50f, rescueIsoThreshold = 0.9109452f),

    /** Stricter verify-only profile preserved internally for development comparisons. */
    V65(verifyIsoThreshold = 0.65f, rescueIsoThreshold = Float.POSITIVE_INFINITY),
}

internal data class PolicyDecision(
    val triggered: Boolean,
    val reason: Reason,
) {
    enum class Reason {
        NONE,
        CONTEXTUAL_TRANSDUCER,
        VERIFIED_ISOLATED_TRANSDUCER,
        RESCUED_ISOLATED_KWS,
        REJECTED_ISOLATED_LOW_KWS,
        VETOED_ISOLATED_WORD,
    }
}

internal object RecognitionPolicy {
    private val wordPattern = Regex("[\\p{L}\\p{M}\\p{N}_]+")
    private val hardConfusablePattern = Regex(
        "^(?:интернет[\\p{L}\\p{M}\\p{N}_]*|нету|монет[\\p{L}\\p{M}\\p{N}_]*|планет[\\p{L}\\p{M}\\p{N}_]*)$"
    )
    private val isolatedRescueVetoPattern = Regex(
        "^(?:интернет[\\p{L}\\p{M}\\p{N}_]*|нету|монет[\\p{L}\\p{M}\\p{N}_]*|планет[\\p{L}\\p{M}\\p{N}_]*|" +
            "не+|неа+|ней|неё|мне|лет|где|да)$"
    )
    private val interruptedPrefixWordPattern = Regex("^(?:не+|неа+|е+|э+|и+|а+|м+|н+)$")

    fun tokenize(text: String): List<String> =
        wordPattern.findAll(text.lowercase(Locale.ROOT)).map { it.value }.toList()

    fun hasTriggerWord(text: String): Boolean =
        tokenize(text).any(TriggerGate::isTriggerWord)

    fun hasHardConfusable(words: List<String>): Boolean =
        words.any { hardConfusablePattern.matches(it) }

    fun looksLikeInterruptedPrefix(transcript: String): Boolean {
        val words = tokenize(transcript)
        return words.isNotEmpty() && words.size <= 2 && words.all { interruptedPrefixWordPattern.matches(it) }
    }

    /**
     * Exact Phase 2 Shared-Encoder Dual-Head decision policy refined for v1.2.1:
     * - Contextual multi-word speech (>=2 distinct words): trust Transducer exact match.
     * - Isolated / repeated single-word speech:
     *     * Transducer hit -> require KWS verifier >= verifyIsoThreshold (vetoes isolated «мне»/«лет»).
     *     * Transducer miss -> rescue only if not vetoed («не», «нее», «неа», «ней», «нету»,
     *       «интернет», «монета», «планета», «мне», «лет», «где», «да») and KWS >= rescueIsoThreshold.
     */
    fun decide(
        transcript: String,
        kwsMaxProb: Float,
        profile: RecognitionProfile = RecognitionProfile.V50_RDEV,
        devRescueOverride: Float? = null,
    ): PolicyDecision {
        val words = tokenize(transcript)
        val hasContext = words.size >= 2 && words.toSet().size >= 2
        val transducerHit = words.any(TriggerGate::isTriggerWord)

        if (transducerHit) {
            return if (hasContext) {
                PolicyDecision(true, PolicyDecision.Reason.CONTEXTUAL_TRANSDUCER)
            } else if (kwsMaxProb >= profile.verifyIsoThreshold) {
                PolicyDecision(true, PolicyDecision.Reason.VERIFIED_ISOLATED_TRANSDUCER)
            } else {
                PolicyDecision(false, PolicyDecision.Reason.REJECTED_ISOLATED_LOW_KWS)
            }
        }

        if (!hasContext) {
            if (words.isNotEmpty() && words.all { isolatedRescueVetoPattern.matches(it) }) {
                return PolicyDecision(false, PolicyDecision.Reason.VETOED_ISOLATED_WORD)
            }
            val rescueThr = if (profile == RecognitionProfile.V50_RDEV && devRescueOverride != null) {
                devRescueOverride
            } else {
                profile.rescueIsoThreshold
            }
            if (kwsMaxProb >= rescueThr) {
                return PolicyDecision(true, PolicyDecision.Reason.RESCUED_ISOLATED_KWS)
            }
        }

        return PolicyDecision(false, PolicyDecision.Reason.NONE)
    }

    /**
     * Early mid-utterance contextual acceptance while speech is still ongoing.
     * Strictly requires a completed «нет» followed by at least one non-«у» word (blocking «нету»)
     * plus acoustic KWS corroboration so incomplete words never trigger prematurely.
     */
    fun decideMidUtterance(transcript: String, kwsMaxProb: Float): PolicyDecision {
        val words = tokenize(transcript)
        if (words.size < 2 || words.toSet().size < 2) {
            return PolicyDecision(false, PolicyDecision.Reason.NONE)
        }
        if (kwsMaxProb < MID_UTTERANCE_MIN_KWS) {
            return PolicyDecision(false, PolicyDecision.Reason.NONE)
        }
        for (i in 0 until words.size - 1) {
            if (TriggerGate.isTriggerWord(words[i]) && words[i + 1] != "у") {
                return PolicyDecision(true, PolicyDecision.Reason.CONTEXTUAL_TRANSDUCER)
            }
        }
        return PolicyDecision(false, PolicyDecision.Reason.NONE)
    }

    /**
     * Strict verification gate for internal-gap-compacted interrupted vowel pronunciations («не-е-е-ет»).
     * Disallows KWS-only rescue and requires both exact Transducer «нет» and strong KWS probability
     * so repeated separate «не ... не ... не» or «не ... ту» cannot falsely activate.
     */
    fun decideInterruptedCompacted(
        rawTranscript: String,
        compactedTranscript: String,
        compactedKwsMaxProb: Float,
    ): PolicyDecision {
        val rawWords = tokenize(rawTranscript)
        if (rawWords.size > 4 || hasHardConfusable(rawWords)) {
            return PolicyDecision(false, PolicyDecision.Reason.NONE)
        }
        val compactedWords = tokenize(compactedTranscript)
        if (compactedWords.isEmpty() || compactedWords.size > 2 || hasHardConfusable(compactedWords)) {
            return PolicyDecision(false, PolicyDecision.Reason.NONE)
        }
        if (compactedWords.any(TriggerGate::isTriggerWord) && compactedKwsMaxProb >= INTERRUPTED_VERIFY_THRESHOLD) {
            return PolicyDecision(true, PolicyDecision.Reason.VERIFIED_ISOLATED_TRANSDUCER)
        }
        return PolicyDecision(false, PolicyDecision.Reason.NONE)
    }

    private const val MID_UTTERANCE_MIN_KWS = 0.35f
    private const val INTERRUPTED_VERIFY_THRESHOLD = 0.65f
}

internal class TriggerGate {
    private var previousPrefix = emptyList<String>()
    private var stableSinceMs = 0L
    private var emitted = false

    fun acceptPartial(text: String, audioTimeMs: Long, confidence: Double): Boolean {
        if (emitted) return false
        val tokens = tokens(text)
        val index = tokens.indexOfFirst(::isTriggerWord)
        val following = tokens.getOrNull(index + 1)
        val prefix = if (confidence >= PARTIAL_CONFIDENCE && index >= 0 && following != null && following != "у") {
            tokens.take(index + 2)
        } else emptyList()
        if (prefix != previousPrefix) {
            previousPrefix = prefix
            stableSinceMs = audioTimeMs
        }
        emitted = prefix.isNotEmpty() && audioTimeMs - stableSinceMs >= PARTIAL_STABILITY_MS
        return emitted
    }

    fun acceptFinal(text: String): Boolean {
        val fire = !emitted && tokens(text).any(::isTriggerWord)
        emitted = emitted || fire
        previousPrefix = emptyList()
        return fire
    }

    companion object {
        private const val PARTIAL_STABILITY_MS = 150L
        private const val PARTIAL_CONFIDENCE = 0.85
        private val tokenPattern = Regex("[\\p{L}\\p{M}\\p{N}_]+")
        private val triggerPattern = Regex("не+т")

        fun isTriggerWord(token: String): Boolean = triggerPattern.matches(token)

        private fun tokens(text: String): List<String> = tokenPattern.findAll(text.lowercase(Locale.ROOT))
            .map { it.value }.toList()
    }
}
