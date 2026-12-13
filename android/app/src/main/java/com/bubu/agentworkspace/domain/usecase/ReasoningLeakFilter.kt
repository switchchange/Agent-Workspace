package com.bubu.agentworkspace.domain.usecase

/**
 * v1.7.4: reasoning-leak guard. Explicit <think>/<thought>/<reasoning>
 * blocks are stripped; a reply that is ONLY such a block (or an
 * unclosed one) is a leak, not a clean success. Conservative opening
 * phrases of internal monologue are flagged as a warning, never
 * silently counted as clean. Ordinary analysis text is untouched.
 */
object ReasoningLeakFilter {
    data class Cleaned(val text: String, val warning: String?)

    private val closedBlock = Regex(
        "(?is)<(think|thought|reasoning)>.*?</\\1>",
    )
    private val unclosedBlock = Regex(
        "(?is)<(think|thought|reasoning)>.*$",
    )
    private val monologueOpenings = listOf(
        "we need to answer", "we need to respond", "the user is asking",
        "the user wants me to", "let me think", "thinking process:",
        "reasoning:", "internal reasoning", "chain of thought",
    )

    /** Returns null when the reply is only leaked reasoning. */
    fun clean(raw: String): Cleaned? {
        var text = raw.trim()
        var warning: String? = null
        if (closedBlock.containsMatchIn(text)) {
            text = closedBlock.replace(text, "").trim()
            warning = "blok penalaran internal disaring"
        }
        if (unclosedBlock.containsMatchIn(text)) {
            val before = unclosedBlock.replace(text, "").trim()
            if (before.isBlank()) return null
            text = before
            warning = "blok penalaran internal (tidak tertutup) disaring"
        }
        if (text.isBlank()) return null
        val head = text.take(80).lowercase()
        if (warning == null && monologueOpenings.any { head.startsWith(it) }) {
            warning = "bocoran penalaran terdeteksi di awal balasan"
        }
        return Cleaned(text, warning)
    }
}
