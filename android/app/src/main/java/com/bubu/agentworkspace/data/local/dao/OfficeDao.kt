package com.bubu.agentworkspace.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.bubu.agentworkspace.data.local.entity.AuditLogEntity
import com.bubu.agentworkspace.data.local.entity.BriefingScheduleEntity
import com.bubu.agentworkspace.data.local.entity.JobQueueEntity
import com.bubu.agentworkspace.data.local.entity.KnowledgeEntryEntity
import com.bubu.agentworkspace.data.local.entity.MessageAckEntity
import com.bubu.agentworkspace.data.local.entity.MessageEntity
import com.bubu.agentworkspace.data.local.entity.RoomApproverEntity
import com.bubu.agentworkspace.data.local.entity.TicketApproverEntity
import com.bubu.agentworkspace.data.local.entity.TicketEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface MessageDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(message: MessageEntity)

    @Query("SELECT * FROM messages WHERE roomId = :roomId ORDER BY createdAtMillis ASC")
    fun messagesForRoom(roomId: String): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE roomId = :roomId ORDER BY createdAtMillis DESC LIMIT :limit")
    suspend fun recentForRoomOnce(roomId: String, limit: Int = 8): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE id = :id LIMIT 1")
    suspend fun byId(id: String): MessageEntity?

    /** Quoted replies must be in the same room — enforced by callers, checked here. */
    @Query("SELECT * FROM messages WHERE id = :id AND roomId = :roomId LIMIT 1")
    suspend fun byIdInRoom(id: String, roomId: String): MessageEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAck(ack: MessageAckEntity)

    @Query("SELECT ackerId FROM message_acks WHERE messageId = :messageId")
    suspend fun ackersFor(messageId: String): List<String>

    @Query("SELECT ma.* FROM message_acks ma INNER JOIN messages m ON m.id = ma.messageId WHERE m.roomId = :roomId")
    fun acksForRoom(roomId: String): Flow<List<MessageAckEntity>>
}

@Dao
interface TicketDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(ticket: TicketEntity)

    @Update
    suspend fun update(ticket: TicketEntity)

    @Query("SELECT * FROM tickets WHERE id = :id LIMIT 1")
    suspend fun byId(id: String): TicketEntity?

    /** v1.7.7: sweep tiket expired lama -> BLOCKED. */
    @Query("SELECT * FROM tickets ORDER BY createdAtMillis ASC")
    suspend fun allTickets(): List<TicketEntity>

    @Query("SELECT * FROM tickets WHERE roomId = :roomId ORDER BY createdAtMillis ASC")
    fun ticketsForRoom(roomId: String): Flow<List<TicketEntity>>

    @Query("SELECT * FROM tickets WHERE roomId = :roomId AND state = :state ORDER BY createdAtMillis ASC")
    suspend fun byRoomAndState(roomId: String, state: String): List<TicketEntity>

    @Query("SELECT state, COUNT(*) AS n FROM tickets WHERE roomId = :roomId GROUP BY state")
    suspend fun countsByState(roomId: String): List<StateCount>

    @Query("SELECT * FROM tickets WHERE roomId = :roomId AND state IN ('BLOCKED','REVIEW') ORDER BY createdAtMillis ASC LIMIT 5")
    suspend fun oldestBlockedOrReview(roomId: String): List<TicketEntity>

    @Query("SELECT COUNT(*) FROM tickets WHERE roomId = :roomId AND state = 'DONE' AND updatedAtMillis >= :sinceMillis")
    suspend fun doneSince(roomId: String, sinceMillis: Long): Int

    /** Tasks waiting for an agent (Dashboard banner): REVIEW + BLOCKED, all rooms. */
    @Query("SELECT COUNT(*) FROM tickets WHERE state IN ('REVIEW','BLOCKED')")
    suspend fun pendingCount(): Int

    @Query("SELECT * FROM tickets WHERE assigneeId = :agentId ORDER BY updatedAtMillis DESC")
    suspend fun forAssignee(agentId: String): List<TicketEntity>

    /** Tickets completed per agent (Monitor / Agent Detail, v1.2 item 7). */
    @Query("SELECT COUNT(*) FROM tickets WHERE assigneeId = :agentId AND state IN ('DONE','STAMPED')")
    suspend fun completedCountForAssignee(agentId: String): Int

    /** Avg open→done time per agent, in millis. Null when no completed ticket has a timestamp. */
    @Query("SELECT CAST(AVG(completedAtMillis - createdAtMillis) AS INTEGER) FROM tickets WHERE assigneeId = :agentId AND state IN ('DONE','STAMPED') AND completedAtMillis IS NOT NULL")
    suspend fun avgOpenToDoneMillis(agentId: String): Long?
}

data class StateCount(val state: String, val n: Int)

@Dao
interface TicketApproverDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun grant(approver: TicketApproverEntity)

    @Query("DELETE FROM ticket_approvers WHERE ticketId = :ticketId AND approverId = :approverId")
    suspend fun revoke(ticketId: String, approverId: String)

    @Query("SELECT * FROM ticket_approvers WHERE ticketId = :ticketId")
    suspend fun forTicket(ticketId: String): List<TicketApproverEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun grantRoom(approver: RoomApproverEntity)

    @Query("DELETE FROM room_approvers WHERE roomId = :roomId AND userOrAgentId = :userOrAgentId")
    suspend fun revokeRoom(roomId: String, userOrAgentId: String)

    @Query("SELECT * FROM room_approvers WHERE roomId = :roomId")
    suspend fun forRoom(roomId: String): List<RoomApproverEntity>
}

@Dao
interface JobQueueDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(job: JobQueueEntity)

    @Update
    suspend fun update(job: JobQueueEntity)

    /** FIFO: oldest QUEUED job whose retry time has come. */
    @Query("SELECT * FROM job_queue WHERE status = 'QUEUED' AND (nextRetryAtMillis IS NULL OR nextRetryAtMillis <= :nowMillis) ORDER BY createdAtMillis ASC LIMIT 1")
    suspend fun nextDue(nowMillis: Long): JobQueueEntity?

    @Query("SELECT * FROM job_queue WHERE status IN ('QUEUED','RUNNING') ORDER BY createdAtMillis ASC")
    suspend fun pending(): List<JobQueueEntity>

    /** Live queue-status view (v1.2 item 2): all queued/running/failed jobs, oldest first. */
    @Query("SELECT * FROM job_queue ORDER BY createdAtMillis ASC")
    fun allFlow(): Flow<List<JobQueueEntity>>

    /** Startup recovery (docs/04 §2.4): stale RUNNING jobs are re-queued once. */
    @Query("UPDATE job_queue SET status = 'QUEUED', updatedAtMillis = :nowMillis WHERE status = 'RUNNING' AND updatedAtMillis < :staleBeforeMillis")
    suspend fun requeueStaleRunning(staleBeforeMillis: Long, nowMillis: Long): Int

    @Query("SELECT * FROM job_queue WHERE ticketId = :ticketId ORDER BY createdAtMillis DESC LIMIT 1")
    suspend fun latestForTicket(ticketId: String): JobQueueEntity?
}

@Dao
interface KnowledgeDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: KnowledgeEntryEntity)

    @Update
    suspend fun update(entry: KnowledgeEntryEntity)

    @Query("DELETE FROM knowledge_entries WHERE id = :id")
    suspend fun delete(id: String)

    @Query("SELECT * FROM knowledge_entries WHERE id = :id LIMIT 1")
    suspend fun byId(id: String): KnowledgeEntryEntity?

    @Query("SELECT * FROM knowledge_entries WHERE roomId = :roomId ORDER BY updatedAtMillis DESC")
    fun forRoom(roomId: String): Flow<List<KnowledgeEntryEntity>>

    @Query("SELECT * FROM knowledge_entries WHERE roomId IS NULL OR isGlobal = 1 ORDER BY updatedAtMillis DESC")
    fun global(): Flow<List<KnowledgeEntryEntity>>

    @Query("SELECT * FROM knowledge_entries WHERE (roomId = :roomId OR isGlobal = 1) AND allowAiRead = 1 ORDER BY updatedAtMillis DESC")
    suspend fun readableForRoom(roomId: String): List<KnowledgeEntryEntity>

    /** Global Notebook entries, one-shot (for prompt injection). */
    @Query("SELECT * FROM knowledge_entries WHERE roomId IS NULL OR isGlobal = 1 ORDER BY updatedAtMillis DESC")
    suspend fun globalOnce(): List<KnowledgeEntryEntity>
}

@Dao
interface BriefingScheduleDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(schedule: BriefingScheduleEntity)

    @Query("SELECT * FROM briefing_schedules WHERE roomId = :roomId LIMIT 1")
    suspend fun forRoom(roomId: String): BriefingScheduleEntity?

    @Query("SELECT * FROM briefing_schedules WHERE enabled = 1")
    suspend fun allEnabled(): List<BriefingScheduleEntity>
}

/** Solo audit log (v1.2 item 4). Metadata only — never message/prompt text. */
@Dao
interface AuditLogDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: AuditLogEntity)

    /** Last rows where the agent is the actor OR the target (Agent Detail "Recent activity"). */
    @Query("SELECT * FROM audit_logs WHERE targetId = :agentId OR actorId = :agentId ORDER BY createdAtMillis DESC LIMIT :limit")
    suspend fun recentFor(agentId: String, limit: Int): List<AuditLogEntity>

    @Query("SELECT * FROM audit_logs ORDER BY createdAtMillis DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<AuditLogEntity>

    /** Same as [recentFor] with a default limit (v1.1 callers). */
    @Query("SELECT * FROM audit_logs WHERE targetId = :agentId OR actorId = :agentId ORDER BY createdAtMillis DESC LIMIT :limit")
    suspend fun recentForAgent(agentId: String, limit: Int = 10): List<AuditLogEntity>

    /** Rows for one room (targetId = room, plus workspace-wide rows) since a timestamp. */
    @Query("SELECT * FROM audit_logs WHERE (targetId = :roomId OR targetId = '') AND createdAtMillis >= :sinceMillis ORDER BY createdAtMillis DESC LIMIT :limit")
    suspend fun recentForRoom(roomId: String, sinceMillis: Long, limit: Int = 10): List<AuditLogEntity>

    @Query("SELECT * FROM audit_logs ORDER BY createdAtMillis DESC LIMIT :limit")
    fun recentAll(limit: Int = 30): Flow<List<AuditLogEntity>>
}
