package com.bubu.agentworkspace.domain.usecase

import com.bubu.agentworkspace.domain.model.ApprovalPolicy
import com.bubu.agentworkspace.domain.model.Ticket
import com.bubu.agentworkspace.domain.model.TicketState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TicketQueueUseCaseTest {

    private val useCase = TicketQueueUseCase()

    private fun sampleTicket(
        state: TicketState = TicketState.REVIEW,
        assigneeId: String? = "agent-1",
        isQueued: Boolean = false,
    ) = Ticket(
        id = "t-1",
        roomId = "room-1",
        title = "Generate summary",
        state = state,
        assigneeId = assigneeId,
        assigneeType = "agent",
        createdById = "owner",
        isQueued = isQueued,
        createdAtMillis = 1_000L,
        updatedAtMillis = 1_000L,
    )

    @Test
    fun ticketStateMachineEnforcesAllowedTransitionsAndStampedImmutability() {
        assertTrue(TicketState.canTransition(TicketState.OPEN, TicketState.CLAIMED))
        assertFalse(TicketState.canTransition(TicketState.OPEN, TicketState.DONE))
        assertTrue(TicketState.canTransition(TicketState.REVIEW, TicketState.DONE))
        assertTrue(TicketState.canTransition(TicketState.DONE, TicketState.STAMPED))
        for (target in TicketState.values()) {
            assertFalse(TicketState.canTransition(TicketState.STAMPED, target))
        }
    }

    @Test
    fun fourEyesRuleBlocksSelfApprovalByDefault() {
        val ticket = sampleTicket(state = TicketState.REVIEW, assigneeId = "agent-1")
        val strictPolicy = ApprovalPolicy(
            roomRequiresApproval = true,
            roomAllowsSelfApprove = false,
            approverCanSelfApprove = false,
        )
        assertFalse(useCase.canApproveTransition(ticket, "agent-1", strictPolicy))
        assertTrue(useCase.canApproveTransition(ticket, "reviewer-2", strictPolicy))
    }

    @Test
    fun queueRequiresApprovalAndRetriesUntilExhausted() {
        val ticket = sampleTicket(state = TicketState.REVIEW)
        val policy = ApprovalPolicy(roomRequiresApproval = true)

        val rejected = useCase.canQueue(ticket, policy, isApproved = false, isDelegatedApprover = false, nowMillis = 10_000L)
        assertTrue(rejected is TicketQueueUseCase.QueueResult.Rejected)

        val queued = useCase.canQueue(ticket, policy, isApproved = true, isDelegatedApprover = false, nowMillis = 10_000L)
        assertTrue(queued is TicketQueueUseCase.QueueResult.Queued)

        var job = (queued as TicketQueueUseCase.QueueResult.Queued).job
        val firstFail = useCase.onAttemptFailed(job, "timeout", 20_000L)
        assertTrue(firstFail is TicketQueueUseCase.AttemptResult.Retry)
        job = (firstFail as TicketQueueUseCase.AttemptResult.Retry).job

        val secondFail = useCase.onAttemptFailed(job, "timeout", 30_000L)
        assertTrue(secondFail is TicketQueueUseCase.AttemptResult.Retry)
        job = (secondFail as TicketQueueUseCase.AttemptResult.Retry).job

        val thirdFail = useCase.onAttemptFailed(job, "timeout", 40_000L)
        assertTrue(thirdFail is TicketQueueUseCase.AttemptResult.Exhausted)
    }

    @Test
    fun ownerAntiLockoutPreventsAgentFromDeactivatingOwner() {
        assertFalse(useCase.canDeactivate(requesterIsAgent = true, targetIsRoomOwner = true))
        assertTrue(useCase.canDeactivate(requesterIsAgent = true, targetIsRoomOwner = false))
        assertTrue(useCase.canDeactivate(requesterIsAgent = false, targetIsRoomOwner = true))
    }
}
