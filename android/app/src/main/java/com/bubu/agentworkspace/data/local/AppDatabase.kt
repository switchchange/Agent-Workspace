package com.bubu.agentworkspace.data.local

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.bubu.agentworkspace.data.local.dao.AgentDao
import com.bubu.agentworkspace.data.local.dao.AgentSettingsDao
import com.bubu.agentworkspace.data.local.dao.AgentUsageDao
import com.bubu.agentworkspace.data.local.dao.AuditLogDao
import com.bubu.agentworkspace.data.local.dao.BriefingScheduleDao
import com.bubu.agentworkspace.data.local.dao.BroadcastDao
import com.bubu.agentworkspace.data.local.dao.CollaborationDao
import com.bubu.agentworkspace.data.local.dao.JobQueueDao
import com.bubu.agentworkspace.data.local.dao.KnowledgeDao
import com.bubu.agentworkspace.data.local.dao.MessageDao
import com.bubu.agentworkspace.data.local.dao.PollDao
import com.bubu.agentworkspace.data.local.dao.RoomDao
import com.bubu.agentworkspace.data.local.dao.ProxyPoolDao
import com.bubu.agentworkspace.data.local.dao.ScheduledNotificationDao
import com.bubu.agentworkspace.data.local.dao.SkillDao
import com.bubu.agentworkspace.data.local.entity.AgentSkillCrossRef
import com.bubu.agentworkspace.data.local.dao.TicketApproverDao
import com.bubu.agentworkspace.data.local.dao.TicketDao
import com.bubu.agentworkspace.data.local.dao.UserDao
import com.bubu.agentworkspace.data.local.entity.AgentEntity
import com.bubu.agentworkspace.data.local.entity.AgentSettingsEntity
import com.bubu.agentworkspace.data.local.entity.AgentUsageEntity
import com.bubu.agentworkspace.data.local.entity.AuditLogEntity
import com.bubu.agentworkspace.data.local.entity.BriefingScheduleEntity
import com.bubu.agentworkspace.data.local.entity.BroadcastEntity
import com.bubu.agentworkspace.data.local.entity.BroadcastRecipientEntity
import com.bubu.agentworkspace.data.local.entity.CollaborationRunEntity
import com.bubu.agentworkspace.data.local.entity.CollaborationStepEntity
import com.bubu.agentworkspace.data.local.entity.JobQueueEntity
import com.bubu.agentworkspace.data.local.entity.KnowledgeEntryEntity
import com.bubu.agentworkspace.data.local.entity.MessageAckEntity
import com.bubu.agentworkspace.data.local.entity.MessageEntity
import com.bubu.agentworkspace.data.local.entity.PollEntity
import com.bubu.agentworkspace.data.local.entity.ProxyPoolEntity
import com.bubu.agentworkspace.data.local.entity.ScheduledNotificationEntity
import com.bubu.agentworkspace.data.local.entity.PollVoteEntity
import com.bubu.agentworkspace.data.local.entity.RoomApproverEntity
import com.bubu.agentworkspace.data.local.entity.RoomEntity
import com.bubu.agentworkspace.data.local.entity.SkillEntity
import com.bubu.agentworkspace.data.local.entity.TicketApproverEntity
import com.bubu.agentworkspace.data.local.entity.TicketEntity
import com.bubu.agentworkspace.data.local.entity.UserEntity

/**
 * Solo-mode Room database.
 *
 * v1: Broadcast + Monitor + Keep-Alive baseline.
 * v2: Office / queue / briefing / knowledge tables (docs/04) + the
 *     channel / self-approve / webhook columns on rooms + agents.
 * v3: Solo audit log table (docs/13) + tickets.completedAtMillis
 *     (avg open→done stats) + message attachments JSON and per-agent
 *     role/model/proxy/moderator columns (audit v1.1).
 *     API keys are NOT stored here — they live in Android Keystore.
 * v4: Collaboration runs + steps (docs/13, Group B item 5).
 * v5: Polls + poll votes (docs/13, Group B item 11).
 * v6: Group C — agent avatarUri / rolePrompt / proxy columns
 *     (items 17, 9, 14) + skills + agent_skills tables (item 9).
 *
 * The migration is explicit (no destructive fallback): user data must
 * survive an update, same as the APK signing key must survive (docs/06).
 */
@Database(
    entities = [
        AgentEntity::class,
        RoomEntity::class,
        UserEntity::class,
        BroadcastEntity::class,
        BroadcastRecipientEntity::class,
        AgentUsageEntity::class,
        AgentSettingsEntity::class,
        MessageEntity::class,
        TicketEntity::class,
        TicketApproverEntity::class,
        RoomApproverEntity::class,
        JobQueueEntity::class,
        KnowledgeEntryEntity::class,
        BriefingScheduleEntity::class,
        MessageAckEntity::class,
        AuditLogEntity::class,
        CollaborationRunEntity::class,
        CollaborationStepEntity::class,
        PollEntity::class,
        PollVoteEntity::class,
        SkillEntity::class,
        AgentSkillCrossRef::class,
        ProxyPoolEntity::class,
        ScheduledNotificationEntity::class,
    ],
    version = 8,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun agentDao(): AgentDao
    abstract fun roomDao(): RoomDao
    abstract fun userDao(): UserDao
    abstract fun broadcastDao(): BroadcastDao
    abstract fun agentUsageDao(): AgentUsageDao
    abstract fun agentSettingsDao(): AgentSettingsDao
    abstract fun messageDao(): MessageDao
    abstract fun ticketDao(): TicketDao
    abstract fun ticketApproverDao(): TicketApproverDao
    abstract fun jobQueueDao(): JobQueueDao
    abstract fun knowledgeDao(): KnowledgeDao
    abstract fun briefingScheduleDao(): BriefingScheduleDao
    abstract fun auditLogDao(): AuditLogDao
    abstract fun collaborationDao(): CollaborationDao
    abstract fun pollDao(): PollDao
    abstract fun skillDao(): SkillDao
    abstract fun proxyPoolDao(): ProxyPoolDao
    abstract fun scheduledNotificationDao(): ScheduledNotificationDao

    companion object {
        const val DATABASE_NAME = "agent_workspace.db"

        /** v1 -> v2: Office tables + new columns. Column types/defaults mirror the entity definitions. */
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // New columns on the v1 tables (all with defaults so existing rows survive).
                db.execSQL("ALTER TABLE rooms ADD COLUMN channelType TEXT NOT NULL DEFAULT 'GENERAL'")
                db.execSQL("ALTER TABLE rooms ADD COLUMN isDm INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE rooms ADD COLUMN coManagerAgentId TEXT")
                db.execSQL("ALTER TABLE rooms ADD COLUMN briefingEnabled INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE rooms ADD COLUMN briefingTimeWib TEXT NOT NULL DEFAULT '08:00'")
                db.execSQL("ALTER TABLE agents ADD COLUMN canSelfApprove INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE agents ADD COLUMN webhookUrl TEXT")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `messages` (" +
                        "`id` TEXT NOT NULL, `roomId` TEXT NOT NULL, `senderId` TEXT NOT NULL, " +
                        "`senderName` TEXT NOT NULL, `senderType` TEXT NOT NULL, `body` TEXT NOT NULL, " +
                        "`replyToId` TEXT, `mentionTargetIds` TEXT NOT NULL, `createdAtMillis` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`), " +
                        "FOREIGN KEY(`roomId`) REFERENCES `rooms`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_roomId` ON `messages` (`roomId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_createdAtMillis` ON `messages` (`createdAtMillis`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_replyToId` ON `messages` (`replyToId`)")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `tickets` (" +
                        "`id` TEXT NOT NULL, `roomId` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                        "`description` TEXT NOT NULL, `state` TEXT NOT NULL, `assigneeId` TEXT, " +
                        "`assigneeType` TEXT, `createdById` TEXT NOT NULL, `isQueued` INTEGER NOT NULL, " +
                        "`queuedAtMillis` INTEGER, `createdAtMillis` INTEGER NOT NULL, `updatedAtMillis` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`), " +
                        "FOREIGN KEY(`roomId`) REFERENCES `rooms`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_tickets_roomId` ON `tickets` (`roomId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_tickets_state` ON `tickets` (`state`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_tickets_assigneeId` ON `tickets` (`assigneeId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_tickets_isQueued` ON `tickets` (`isQueued`)")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `ticket_approvers` (" +
                        "`ticketId` TEXT NOT NULL, `approverId` TEXT NOT NULL, " +
                        "`grantedById` TEXT NOT NULL, `grantedAtMillis` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`ticketId`, `approverId`), " +
                        "FOREIGN KEY(`ticketId`) REFERENCES `tickets`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_ticket_approvers_approverId` ON `ticket_approvers` (`approverId`)")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `room_approvers` (" +
                        "`roomId` TEXT NOT NULL, `userOrAgentId` TEXT NOT NULL, `scope` TEXT NOT NULL, " +
                        "`grantedById` TEXT NOT NULL, `grantedAtMillis` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`roomId`, `userOrAgentId`), " +
                        "FOREIGN KEY(`roomId`) REFERENCES `rooms`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)",
                )

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `job_queue` (" +
                        "`id` TEXT NOT NULL, `ticketId` TEXT NOT NULL, `attempts` INTEGER NOT NULL, " +
                        "`maxAttempts` INTEGER NOT NULL, `status` TEXT NOT NULL, `nextRetryAtMillis` INTEGER, " +
                        "`lastError` TEXT, `createdAtMillis` INTEGER NOT NULL, `updatedAtMillis` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`), " +
                        "FOREIGN KEY(`ticketId`) REFERENCES `tickets`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_job_queue_status` ON `job_queue` (`status`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_job_queue_createdAtMillis` ON `job_queue` (`createdAtMillis`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_job_queue_nextRetryAtMillis` ON `job_queue` (`nextRetryAtMillis`)")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `knowledge_entries` (" +
                        "`id` TEXT NOT NULL, `roomId` TEXT, `title` TEXT NOT NULL, `bodyMd` TEXT NOT NULL, " +
                        "`tagsCsv` TEXT NOT NULL, `isGlobal` INTEGER NOT NULL, `allowAiRead` INTEGER NOT NULL, " +
                        "`allowAiAppend` INTEGER NOT NULL, `createdById` TEXT NOT NULL, " +
                        "`updatedAtMillis` INTEGER NOT NULL, `previousBodyMd` TEXT, PRIMARY KEY(`id`))",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_knowledge_entries_roomId` ON `knowledge_entries` (`roomId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_knowledge_entries_isGlobal` ON `knowledge_entries` (`isGlobal`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_knowledge_entries_updatedAtMillis` ON `knowledge_entries` (`updatedAtMillis`)")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `briefing_schedules` (" +
                        "`roomId` TEXT NOT NULL, `enabled` INTEGER NOT NULL, `timeWib` TEXT NOT NULL, " +
                        "`timezone` TEXT NOT NULL, `lastRunAtMillis` INTEGER, PRIMARY KEY(`roomId`), " +
                        "FOREIGN KEY(`roomId`) REFERENCES `rooms`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)",
                )

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `message_acks` (" +
                        "`messageId` TEXT NOT NULL, `ackerId` TEXT NOT NULL, `ackedAtMillis` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`messageId`, `ackerId`), " +
                        "FOREIGN KEY(`messageId`) REFERENCES `messages`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_message_acks_messageId` ON `message_acks` (`messageId`)")
            }
        }

        /** v2 -> v3: Solo audit log (docs/13) + tickets.completedAtMillis + message attachments JSON + agent role/model/proxy/moderator columns (audit v1.1). */
        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN attachmentsJson TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE agents ADD COLUMN rolePrompt TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE agents ADD COLUMN modelName TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE agents ADD COLUMN proxyUrl TEXT")
                db.execSQL("ALTER TABLE agents ADD COLUMN isModerator INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `audit_logs` (" +
                        "`id` TEXT NOT NULL, `action` TEXT NOT NULL, `actorId` TEXT NOT NULL, " +
                        "`targetId` TEXT NOT NULL, `targetType` TEXT NOT NULL, " +
                        "`detail` TEXT NOT NULL, `createdAtMillis` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_audit_logs_targetId` ON `audit_logs` (`targetId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_audit_logs_actorId` ON `audit_logs` (`actorId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_audit_logs_createdAtMillis` ON `audit_logs` (`createdAtMillis`)")
                db.execSQL("ALTER TABLE tickets ADD COLUMN completedAtMillis INTEGER")
            }
        }

        /** v3 -> v4: collaboration runs + steps (docs/13, Group B item 5). */
        val MIGRATION_3_4: Migration = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `collaboration_runs` (" +
                        "`id` TEXT NOT NULL, `roomId` TEXT NOT NULL, `mode` TEXT NOT NULL, " +
                        "`commanderId` TEXT, `task` TEXT NOT NULL, `rounds` INTEGER NOT NULL, " +
                        "`maxRevisions` INTEGER NOT NULL, `status` TEXT NOT NULL, " +
                        "`summary` TEXT, `ticketId` TEXT, " +
                        "`createdAtMillis` INTEGER NOT NULL, `updatedAtMillis` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`), " +
                        "FOREIGN KEY(`roomId`) REFERENCES `rooms`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_collaboration_runs_roomId` ON `collaboration_runs` (`roomId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_collaboration_runs_createdAtMillis` ON `collaboration_runs` (`createdAtMillis`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `collaboration_steps` (" +
                        "`id` TEXT NOT NULL, `runId` TEXT NOT NULL, `agentId` TEXT NOT NULL, " +
                        "`agentName` TEXT NOT NULL, `label` TEXT NOT NULL, `status` TEXT NOT NULL, " +
                        "`output` TEXT, `error` TEXT, " +
                        "`createdAtMillis` INTEGER NOT NULL, `updatedAtMillis` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`), " +
                        "FOREIGN KEY(`runId`) REFERENCES `collaboration_runs`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_collaboration_steps_runId` ON `collaboration_steps` (`runId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_collaboration_steps_createdAtMillis` ON `collaboration_steps` (`createdAtMillis`)")
            }
        }

        /** v4 -> v5: polls + poll votes (docs/13, Group B item 11). */
        val MIGRATION_4_5: Migration = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `polls` (" +
                        "`id` TEXT NOT NULL, `roomId` TEXT NOT NULL, `question` TEXT NOT NULL, " +
                        "`optionsJoined` TEXT NOT NULL, `createdById` TEXT NOT NULL, " +
                        "`closesAtMillis` INTEGER, `status` TEXT NOT NULL, `createdAtMillis` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`), " +
                        "FOREIGN KEY(`roomId`) REFERENCES `rooms`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_polls_roomId` ON `polls` (`roomId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_polls_createdAtMillis` ON `polls` (`createdAtMillis`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `poll_votes` (" +
                        "`pollId` TEXT NOT NULL, `voterId` TEXT NOT NULL, `voterType` TEXT NOT NULL, " +
                        "`optionIndex` INTEGER NOT NULL, `votedAtMillis` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`pollId`, `voterId`), " +
                        "FOREIGN KEY(`pollId`) REFERENCES `polls`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_poll_votes_pollId` ON `poll_votes` (`pollId`)")
            }
        }

        /** v5 -> v6: Group C — agent avatar / role prompt / proxy columns + skills tables. */
        val MIGRATION_5_6: Migration = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE agents ADD COLUMN avatarUri TEXT")
                // rolePrompt already added by MIGRATION_2_3 (audit v1.1) — do NOT
                // re-add here or the upgrade crashes on duplicate column.
                db.execSQL("ALTER TABLE agents ADD COLUMN proxyHost TEXT")
                db.execSQL("ALTER TABLE agents ADD COLUMN proxyPort INTEGER")
                db.execSQL("ALTER TABLE agents ADD COLUMN proxyUsername TEXT")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `skills` (" +
                        "`id` TEXT NOT NULL, `name` TEXT NOT NULL, `description` TEXT NOT NULL, " +
                        "`promptTemplate` TEXT NOT NULL, `ownerAgentId` TEXT, `isShared` INTEGER NOT NULL, " +
                        "`createdById` TEXT NOT NULL, `createdAtMillis` INTEGER NOT NULL, " +
                        "`updatedAtMillis` INTEGER NOT NULL, PRIMARY KEY(`id`), " +
                        "FOREIGN KEY(`ownerAgentId`) REFERENCES `agents`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_skills_ownerAgentId` ON `skills` (`ownerAgentId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_skills_isShared` ON `skills` (`isShared`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `agent_skills` (" +
                        "`agentId` TEXT NOT NULL, `skillId` TEXT NOT NULL, " +
                        "PRIMARY KEY(`agentId`, `skillId`), " +
                        "FOREIGN KEY(`agentId`) REFERENCES `agents`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE, " +
                        "FOREIGN KEY(`skillId`) REFERENCES `skills`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_agent_skills_skillId` ON `agent_skills` (`skillId`)")
            }
        }

        /** v7 -> v8: v1.6 pin + tags on agents. Non-destructive. */
        val MIGRATION_7_8: Migration = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE agents ADD COLUMN isPinned INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE agents ADD COLUMN tagsCsv TEXT NOT NULL DEFAULT ''")
            }
        }

        /** v6 -> v7: Enterprise — proxy pool, scheduled notifications, agents.proxyId. Non-destructive. */
        val MIGRATION_6_7: Migration = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE agents ADD COLUMN proxyId TEXT")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `proxy_pool` (" +
                        "`id` TEXT NOT NULL, `name` TEXT NOT NULL, `type` TEXT NOT NULL, " +
                        "`host` TEXT NOT NULL, `port` INTEGER NOT NULL, `username` TEXT, " +
                        "`lastExitIp` TEXT, `lastLatencyMs` INTEGER, `lastHealthOk` INTEGER, " +
                        "`createdAtMillis` INTEGER NOT NULL, PRIMARY KEY(`id`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `scheduled_notifications` (" +
                        "`id` TEXT NOT NULL, `title` TEXT NOT NULL, `body` TEXT NOT NULL, " +
                        "`triggerAtMillis` INTEGER NOT NULL, `repeatDaily` INTEGER NOT NULL, " +
                        "`enabled` INTEGER NOT NULL, `createdAtMillis` INTEGER NOT NULL, PRIMARY KEY(`id`))",
                )
            }
        }
    }
}
