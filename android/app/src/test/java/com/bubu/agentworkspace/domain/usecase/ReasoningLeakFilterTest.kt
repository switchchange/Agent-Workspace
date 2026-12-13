package com.bubu.agentworkspace.domain.usecase

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ReasoningLeakFilterTest {
    @Test fun cleanAnswerUntouched() {
        val c = ReasoningLeakFilter.clean("Skema POS: tabel produk, stok, transaksi.")
        assertNotNull(c); assertNull(c!!.warning)
    }
    @Test fun thinkBlockStrippedAndWarned() {
        val c = ReasoningLeakFilter.clean("<think>internal plan</think>Jawaban bersih.")
        assertEquals("Jawaban bersih.", c!!.text); assertNotNull(c.warning)
    }
    @Test fun onlyThinkBlockIsLeak() {
        assertNull(ReasoningLeakFilter.clean("<think>hanya penalaran</think>"))
        assertNull(ReasoningLeakFilter.clean("<reasoning>tidak tertutup"))
    }
    @Test fun monologueOpeningWarnedNotClean() {
        val c = ReasoningLeakFilter.clean("We need to answer the user about POS design...")
        assertNotNull(c); assertNotNull(c!!.warning)
    }
}
