package com.bubu.agentworkspace.domain.usecase

import com.bubu.agentworkspace.data.local.dao.KnowledgeDao
import com.bubu.agentworkspace.data.local.entity.KnowledgeEntryEntity
import com.bubu.agentworkspace.domain.model.KnowledgeEntry

fun KnowledgeEntryEntity.toDomain(): KnowledgeEntry = KnowledgeEntry(
    id = id,
    roomId = roomId,
    title = title,
    bodyMd = bodyMd,
    tags = tagsCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() },
    isGlobal = isGlobal,
    allowAiRead = allowAiRead,
    allowAiAppend = allowAiAppend,
    createdById = createdById,
    updatedAtMillis = updatedAtMillis,
    previousBodyMd = previousBodyMd,
)

/**
 * Builds the adapter prompt with Shared Knowledge injected (v1.2,
 * Group A item 3; docs/04 §4).
 *
 * Injection order, enforced by [KnowledgeUseCase.buildPromptContext]:
 *   1. room Shared Knowledge (max 2000 chars, most-recent-first)
 *   2. referenced Global Notebook entries
 *   3. role prompt
 *   4. user message
 *
 * Returns the prompt plus the injected entry IDs (IDs only — the
 * caller logs those to the audit log, never the entry text).
 *
 * Provided as a @Singleton by AppModule (no @Inject constructor here
 * on purpose — the provider is the single binding).
 */
class PromptBuilder(
    private val knowledgeDao: KnowledgeDao,
    private val knowledgeUseCase: KnowledgeUseCase = KnowledgeUseCase(),
) {
    suspend fun build(
        roomId: String?,
        rolePrompt: String,
        userMessage: String,
        /** Assigned skill templates (v1.2 item 9): appended to the role section, after the role prompt. */
        skills: List<String> = emptyList(),
    ): Pair<String, List<String>> {
        val roomKnowledge = if (roomId != null) {
            knowledgeDao.readableForRoom(roomId).map { it.toDomain() }
        } else {
            emptyList()
        }
        val notebook = knowledgeDao.globalOnce().map { it.toDomain() }
        val skillSection = if (skills.isEmpty()) {
            ""
        } else {
            "\n\nSkills:\n" + skills.joinToString("\n") { "- $it" }
        }
        // v1.7.1 explicit delegation protocol: a passive @mention in a
        // reply must never trigger work; only the bracket format does.
        val delegationRule = "\n\nAturan delegasi: mention biasa @NamaAgen dalam jawaban TIDAK memicu kerja. " +
            "Hanya bila benar-benar perlu mendelegasikan, tulis persis format: " +
            "[[DELEGASI: @NamaAgen | instruksi singkat]] (maks 1 delegasi per jawaban)."
        val effectiveRole = (rolePrompt + skillSection + delegationRule).trim()
        return knowledgeUseCase.buildPromptContext(roomKnowledge, notebook, effectiveRole, userMessage)
    }
}
