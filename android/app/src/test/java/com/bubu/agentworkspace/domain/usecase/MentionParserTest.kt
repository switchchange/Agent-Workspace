package com.bubu.agentworkspace.domain.usecase

import com.bubu.agentworkspace.domain.model.MentionKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MentionParserTest {

    private val members = listOf(
        MentionParser.RoomMember("owner", "Jimmy", MentionKind.HUMAN),
        MentionParser.RoomMember("ag-1", "Muse", MentionKind.AGENT, provider = "openai", isModerator = true),
        MentionParser.RoomMember("ag-2", "Curator", MentionKind.AGENT, provider = "anthropic"),
        MentionParser.RoomMember("ag-3", "Curator", MentionKind.AGENT, provider = "gemini"),
        MentionParser.RoomMember("ag-4", "SunoBot", MentionKind.AGENT, provider = "suno"),
    )

    @Test
    fun resolvesAiToCoManagerOrModeratorFallback() {
        val res = MentionParser.parse("Halo @ai bantu review", members, coManagerAgentId = null, isDm = false)
        assertEquals(1, res.targets.size)
        assertEquals("ag-1", res.targets.first().targetId)
        assertTrue(res.unresolved.isEmpty())
    }

    @Test
    fun disablesAllMentionInDmRooms() {
        val dmRes = MentionParser.parse("Ping @all", members, coManagerAgentId = null, isDm = true)
        assertTrue(dmRes.targets.isEmpty())
        assertEquals(listOf("@all"), dmRes.unresolved)

        val groupRes = MentionParser.parse("Ping @all", members, coManagerAgentId = null, isDm = false)
        assertEquals(1, groupRes.targets.size)
        val expanded = MentionParser.expandRecipients(groupRes, members, senderId = "owner")
        assertEquals(setOf("ag-1", "ag-2", "ag-3", "ag-4"), expanded)
    }

    @Test
    fun handlesProviderMentionsAndAmbiguousNames() {
        val ambiguous = MentionParser.parse("@Curator cek ini", members, coManagerAgentId = null, isDm = false)
        assertTrue(ambiguous.targets.isEmpty())
        assertEquals(listOf("@Curator"), ambiguous.unresolved)

        val disambiguated = MentionParser.parse("@Curator(gemini) dan @suno", members, coManagerAgentId = null, isDm = false)
        val recipients = MentionParser.expandRecipients(disambiguated, members, senderId = "owner")
        assertEquals(setOf("ag-3", "ag-4"), recipients)
    }
}
