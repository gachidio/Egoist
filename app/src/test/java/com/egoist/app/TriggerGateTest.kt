package com.egoist.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TriggerGateTest {
    @Test
    fun exactTokenIsAcceptedAtAnyPosition() {
        for (phrase in listOf("Нет", "Нет, я не согласен", "Я сказал нет", "У меня нет времени")) {
            assertTrue(phrase, TriggerGate().acceptFinal(phrase))
        }
    }

    @Test
    fun similarAndForeignWordsAreRejected() {
        val phrases = listOf(
            "Интернет", "Монета", "Планета", "Не знаю", "Нету", "No", "Ні", "нет123",
            "нееету", "интернееет", "нее", "неетто", "неeт", "нееет123"
        )
        for (phrase in phrases) {
            assertFalse(phrase, TriggerGate().acceptFinal(phrase))
        }
    }

    @Test
    fun elongatedVowelIsAcceptedOnlyWithinTheWholeTriggerWord() {
        for (phrase in listOf("Неееет?", "У меня неет времени", "Я сказал неееееет", "нет-нет")) {
            assertTrue(phrase, TriggerGate().acceptFinal(phrase))
        }
    }

    @Test
    fun partialNeedsAStableRightBoundaryAndNewAudio() {
        val gate = TriggerGate()
        assertFalse(gate.acceptPartial("у меня нет", 200, 0.95))
        assertFalse(gate.acceptPartial("у меня нет", 450, 0.95))
        assertFalse(gate.acceptPartial("у меня нет у", 500, 0.95))
        assertFalse(gate.acceptPartial("у меня нет у", 700, 0.95))
        assertFalse(gate.acceptPartial("у меня нет денег", 780, 0.50))
        assertFalse(gate.acceptPartial("у меня нет денег", 800, 0.95))
        assertFalse(gate.acceptPartial("у меня нет денег", 780, 0.50))
        assertFalse(gate.acceptPartial("у меня нет денег", 800, 0.95))
        assertTrue(gate.acceptPartial("у меня нет денег", 960, 0.95))
        assertFalse(gate.acceptFinal("у меня нет денег"))
    }

    @Test
    fun unstablePartialResetsSupportAndFinalCanStillTrigger() {
        val gate = TriggerGate()
        assertFalse(gate.acceptPartial("у меня нет времени", 200, 0.95))
        assertFalse(gate.acceptPartial("у меня нету времени", 300, 0.95))
        assertFalse(gate.acceptPartial("у меня нет времени", 400, 0.95))
        assertTrue(gate.acceptFinal("у меня нет времени"))
        assertFalse(gate.acceptFinal("у меня нет времени"))
        assertTrue(TriggerGate().acceptFinal("нет"))
    }
}
