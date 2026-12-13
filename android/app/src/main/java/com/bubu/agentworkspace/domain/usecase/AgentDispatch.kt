package com.bubu.agentworkspace.domain.usecase

import com.bubu.agentworkspace.ai.adapter.AgentAdapter
import com.bubu.agentworkspace.data.local.dao.SkillDao
import com.bubu.agentworkspace.di.AdapterRegistry
import kotlinx.coroutines.flow.first

/**
 * Shared per-agent dispatch (v1.2, Group A items 5 + 8; v1.4 lazy restore fix).
 *
 * One place for "send this prompt to this agent's adapter":
 *   - lazily reconstructs the adapter via [ensureAdapter] when [registry] is cold
 *   - no adapter registered -> [Result.NoAdapter] (the caller must
 *     show "no_adapter — agent has no working adapter", never pretend
 *     delivery happened)
 *   - adapter present -> knowledge-injected prompt, Working badge held
 *     for the whole call, reply text returned on success
 *   - failure -> short error code only, never the body/key
 */
class AgentDispatch(
    private val registry: AdapterRegistry,
    private val promptBuilder: PromptBuilder,
    private val workingTracker: WorkingTracker,
    /** v1.2 item 9: the agent's assigned skill templates are injected into its prompts. */
    private val skillDao: SkillDao? = null,
    /** v1.4 fix: lazily restores Keystore / WebView adapters when registry is not warm yet. */
    private val ensureAdapter: (suspend (String) -> AgentAdapter?)? = null,
) {
    sealed interface Result {
        data class Delivered(val text: String?, val injectedEntryIds: List<String>, val warning: String? = null) : Result
        data class NoAdapter(val injectedEntryIds: List<String> = emptyList()) : Result
        data class Failed(val error: String, val injectedEntryIds: List<String>) : Result
    }

    suspend fun dispatch(
        agentId: String,
        roomId: String?,
        rolePrompt: String,
        userMessage: String,
    ): Result {
        val adapter = registry.adapters[agentId]
            ?: ensureAdapter?.invoke(agentId)
            ?: return Result.NoAdapter()
        return workingTracker.track(agentId) {
            // Assigned skills (v1.2 item 9): prompt templates only; a DAO
            // failure must never block the dispatch itself.
            val skillTemplates = runCatching {
                skillDao?.skillsForAgent(agentId)?.first()?.map { it.promptTemplate }.orEmpty()
            }.getOrDefault(emptyList())
            val (prompt, injectedIds) = promptBuilder.build(roomId, rolePrompt, userMessage, skillTemplates)
            try {
                val result = adapter.sendMessage(prompt)
                val replyText = (result.text ?: result.replyText)?.trim()
                val cleaned = if (result.ok && !replyText.isNullOrEmpty() &&
                    !replyText.equals("null", ignoreCase = true) &&
                    replyText != "(Empty response)"
                ) ReasoningLeakFilter.clean(replyText) else null
                if (cleaned != null) {
                    // v1.7.4: leaked reasoning is flagged in the body and
                    // in the banner, never counted as a clean success.
                    val body = if (cleaned.warning != null) {
                        "[⚠️ ${cleaned.warning} — berhasil dengan catatan, bukan sukses bersih]\n\n" + cleaned.text
                    } else cleaned.text
                    Result.Delivered(body, injectedIds, cleaned.warning)
                } else if (result.ok && !replyText.isNullOrEmpty()) {
                    Result.Failed(
                        "reasoning_leak: balasan hanya berisi penalaran internal tanpa jawaban bersih",
                        injectedIds,
                    )
                } else if (result.ok) {
                    // v1.7.3: an empty/"null" reply is a failure, never a
                    // delivered success (banner/Monitor honesty).
                    Result.Failed("empty_reply: agen membalas kosong", injectedIds)
                } else {
                    Result.Failed(result.error ?: "adapter_error", injectedIds)
                }
            } catch (_: Exception) {
                Result.Failed("error", injectedIds)
            }
        }
    }
}
