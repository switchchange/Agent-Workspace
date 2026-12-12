package com.bubu.agentworkspace.domain.usecase

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SafetyRulesTest {

    @Test
    fun dangerKeywordsBlockEvenWhenAutoApproveEnabled() {
        val keywords = SafetyRules.DEFAULT_DANGER_KEYWORDS
        assertEquals(
            SafetyRules.Decision.MANUAL_DANGER,
            SafetyRules.decide(true, "Please DELETE production database", keywords),
        )
        assertEquals(
            SafetyRules.Decision.MANUAL_DANGER,
            SafetyRules.decide(true, "Tolong kirim uang ke rekening baru", keywords),
        )
    }

    @Test
    fun lowRiskAutoApprovesOnlyWhenEnabled() {
        val keywords = SafetyRules.DEFAULT_DANGER_KEYWORDS
        assertEquals(
            SafetyRules.Decision.AUTO_APPROVE,
            SafetyRules.decide(true, "Draft weekly newsletter summary", keywords),
        )
        assertEquals(
            SafetyRules.Decision.MANUAL_LOW_RISK,
            SafetyRules.decide(false, "Draft weekly newsletter summary", keywords),
        )
    }

    @Test
    fun parseKeywordsNormalizesAndDeduplicates() {
        val parsed = SafetyRules.parseKeywords(" Delete , hapus, , DELETE \n Transfer ")
        assertEquals(listOf("delete", "hapus", "transfer"), parsed)
        assertNotNull(SafetyRules.dangerHit("please HAPUS draft", parsed))
        assertNull(SafetyRules.dangerHit("summarize meeting notes", parsed))
    }
}
