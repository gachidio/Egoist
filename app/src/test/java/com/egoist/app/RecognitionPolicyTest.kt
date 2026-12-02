package com.egoist.app

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecognitionPolicyTest {
    @Test
    fun contextualMultiWordSentenceAcceptsExactWordAndRejectsConfusables() {
        val ok = RecognitionPolicy.decide("у меня нет времени", kwsMaxProb = 0.05f, profile = RecognitionProfile.V50_RDEV)
        assertTrue(ok.triggered)
        assertEquals(PolicyDecision.Reason.CONTEXTUAL_TRANSDUCER, ok.reason)

        for (neg in listOf("у меня нету времени", "я не знаю", "это интернет", "новая планета", "дай мне монету")) {
            val res = RecognitionPolicy.decide(neg, kwsMaxProb = 0.99f, profile = RecognitionProfile.V50_RDEV)
            assertFalse(neg, res.triggered)
        }
    }

    @Test
    fun isolatedWordRequiresKwsVerifierAndTreatsRepeatedNetAsIsolated() {
        val pass = RecognitionPolicy.decide("нет", kwsMaxProb = 0.55f, profile = RecognitionProfile.V50_RDEV)
        assertTrue(pass.triggered)
        assertEquals(PolicyDecision.Reason.VERIFIED_ISOLATED_TRANSDUCER, pass.reason)

        val failLow = RecognitionPolicy.decide("нет", kwsMaxProb = 0.42f, profile = RecognitionProfile.V50_RDEV)
        assertFalse(failLow.triggered)
        assertEquals(PolicyDecision.Reason.REJECTED_ISOLATED_LOW_KWS, failLow.reason)

        // Repeated "нет нет" has only 1 distinct word -> must still be verified like isolated!
        val repFail = RecognitionPolicy.decide("нет нет", kwsMaxProb = 0.30f, profile = RecognitionProfile.V50_RDEV)
        assertFalse(repFail.triggered)
    }

    @Test
    fun v50RdevRescuesIsolatedMissUnlessVetoWordWhileV65DoesNotRescue() {
        val rescued = RecognitionPolicy.decide("мёд", kwsMaxProb = 0.95f, profile = RecognitionProfile.V50_RDEV)
        assertTrue(rescued.triggered)
        assertEquals(PolicyDecision.Reason.RESCUED_ISOLATED_KWS, rescued.reason)

        // Disputed / veto isolated words must NEVER be rescued even with high KWS score!
        for (veto in listOf("интернет", "нету", "монета", "планета")) {
            val v = RecognitionPolicy.decide(veto, kwsMaxProb = 0.99f, profile = RecognitionProfile.V50_RDEV)
            assertFalse(veto, v.triggered)
            assertEquals(PolicyDecision.Reason.VETOED_ISOLATED_WORD, v.reason)
        }

        // Internal V65 profile stays verify-only and requires >= 0.65 on isolated hits
        assertFalse(RecognitionPolicy.decide("мёд", kwsMaxProb = 0.99f, profile = RecognitionProfile.V65).triggered)
        assertFalse(RecognitionPolicy.decide("нет", kwsMaxProb = 0.60f, profile = RecognitionProfile.V65).triggered)
        assertTrue(RecognitionPolicy.decide("нет", kwsMaxProb = 0.70f, profile = RecognitionProfile.V65).triggered)
    }

    @Test
    fun v50RdevVetoesIsolatedNeFamilyFromKwsRescueWhilePreservingTrueRescue() {
        // Isolated «не» and its variants must NEVER be rescued by KWS even at 0.999 probability!
        for (neWord in listOf("не", "нее", "неее", "неа", "ней", "неё", "не не", "мне", "лет", "где", "да")) {
            val res = RecognitionPolicy.decide(neWord, kwsMaxProb = 0.999f, profile = RecognitionProfile.V50_RDEV)
            assertFalse("Isolated rescue must veto: $neWord", res.triggered)
            assertEquals(PolicyDecision.Reason.VETOED_ISOLATED_WORD, res.reason)
        }
        // Genuine expressive/muffled «нет» decoded as unrelated token (e.g., "привет" / "мёд" / "") still rescues.
        val rescued = RecognitionPolicy.decide("привет", kwsMaxProb = 0.95f, profile = RecognitionProfile.V50_RDEV)
        assertTrue(rescued.triggered)
        assertEquals(PolicyDecision.Reason.RESCUED_ISOLATED_KWS, rescued.reason)
    }

    @Test
    fun midUtterancePolicyRequiresCompletedWordBoundaryAndBlocksNetu() {
        // «нет» at right edge of ongoing utterance must NOT trigger early (could become «нету»!).
        assertFalse(RecognitionPolicy.decideMidUtterance("нет", 0.99f).triggered)
        assertFalse(RecognitionPolicy.decideMidUtterance("у меня нет", 0.99f).triggered)
        // «нет у» must NOT trigger early (could be «нету»).
        assertFalse(RecognitionPolicy.decideMidUtterance("у меня нет у", 0.99f).triggered)
        // Completed «нет» followed by another non-«у» word with KWS support triggers early!
        assertTrue(RecognitionPolicy.decideMidUtterance("нет подожди", 0.85f).triggered)
        assertTrue(RecognitionPolicy.decideMidUtterance("у меня нет времени", 0.60f).triggered)
        // Low KWS support blocks streaming hallucinations.
        assertFalse(RecognitionPolicy.decideMidUtterance("нет подожди", 0.10f).triggered)
    }

    @Test
    fun interruptedCompactedPolicyRequiresExactNetAndStrongKws() {
        // Valid interrupted vowel recovery («не привет» -> compacted «нет» with KWS 0.92).
        assertTrue(RecognitionPolicy.decideInterruptedCompacted("не привет", "нет", 0.92f).triggered)
        // Repeated «не» or «нету» must NEVER trigger via compacted recovery.
        assertFalse(RecognitionPolicy.decideInterruptedCompacted("не не", "не не", 0.99f).triggered)
        assertFalse(RecognitionPolicy.decideInterruptedCompacted("не ту", "нету", 0.99f).triggered)
        assertFalse(RecognitionPolicy.decideInterruptedCompacted("интернет", "нет", 0.99f).triggered)
        // Low KWS on compacted audio rejected (strict >= 0.65).
        assertFalse(RecognitionPolicy.decideInterruptedCompacted("не е", "нет", 0.50f).triggered)
    }

    @Test
    fun resampler48To16PreservesLowFrequencyToneAndExactLength() {
        val resampler = Resampler48To16()
        val n48 = 4_800 // 100 ms @ 48 kHz
        val tone = ShortArray(n48) { i ->
            (sin(2.0 * PI * 440.0 * i / 48_000.0) * 16_000.0).toInt().toShort()
        }
        val out = resampler.process(tone, n48)
        assertEquals(1_600, out.size)
        // After filter settle (~15 samples), output should preserve 440 Hz amplitude closely
        val peak = out.drop(16).maxOf { abs(it) }
        assertTrue("Expected ~0.488 amplitude, got $peak", peak in 0.42f..0.55f)
    }
}
