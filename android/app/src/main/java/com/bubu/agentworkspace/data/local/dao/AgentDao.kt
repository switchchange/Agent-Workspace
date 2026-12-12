package com.bubu.agentworkspace.data.local.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.bubu.agentworkspace.data.local.entity.AgentEntity
import com.bubu.agentworkspace.data.local.entity.RoomEntity
import com.bubu.agentworkspace.data.local.entity.UserEntity
import kotlinx.coroutines.flow.Flow

/** Agents / rooms / users — the parent tables every other feature FKs into. */
@Dao
interface AgentDao {
    @Query("SELECT * FROM agents ORDER BY isPinned DESC, name ASC")
    fun allAgents(): Flow<List<AgentEntity>>

    @Query("SELECT * FROM agents ORDER BY name ASC")
    suspend fun allAgentsOnce(): List<AgentEntity>

    @Query("SELECT * FROM agents WHERE id = :id LIMIT 1")
    suspend fun byId(id: String): AgentEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(agent: AgentEntity)

    @Delete
    suspend fun delete(agent: AgentEntity)

    @Query("UPDATE agents SET lastSeenAtMillis = :atMillis WHERE id = :agentId")
    suspend fun updateLastSeen(agentId: String, atMillis: Long)

    @Query("UPDATE agents SET status = :status WHERE id = :agentId")
    suspend fun updateStatus(agentId: String, status: String)

    /** Self-approve toggle (v1.2 item 2): default FALSE, 4-eyes rule still applies. */
    @Query("UPDATE agents SET canSelfApprove = :allowed WHERE id = :agentId")
    suspend fun updateCanSelfApprove(agentId: String, allowed: Boolean)

    /** Custom avatar (v1.2 Group C item 17): app-private file path, null = initials fallback. */
    @Query("UPDATE agents SET avatarUri = :avatarUri WHERE id = :agentId")
    suspend fun updateAvatarUri(agentId: String, avatarUri: String?)

    /** Role prompt (v1.2 Group C item 9): prepended to adapter prompts via PromptBuilder. */
    @Query("UPDATE agents SET rolePrompt = :rolePrompt WHERE id = :agentId")
    suspend fun updateRolePrompt(agentId: String, rolePrompt: String)

    /** Manual proxy (v1.2 Group C item 14): host/port/username only. The password lives in the Keystore, never here. */
    @Query("UPDATE agents SET proxyHost = :host, proxyPort = :port, proxyUsername = :username WHERE id = :agentId")
    suspend fun updateProxy(agentId: String, host: String?, port: Int?, username: String?)

    @Query("UPDATE agents SET proxyId = :proxyId WHERE id = :agentId")
    suspend fun updateProxyId(agentId: String, proxyId: String?)

    @Query("UPDATE agents SET proxyId = NULL WHERE proxyId = :proxyId")
    suspend fun clearProxyId(proxyId: String)

    @Query("UPDATE agents SET proxyId = NULL, proxyHost = NULL, proxyPort = NULL, proxyUsername = NULL, proxyUrl = NULL WHERE id = :agentId")
    suspend fun clearAgentProxy(agentId: String)

    @Query("UPDATE agents SET proxyId = NULL, proxyHost = NULL, proxyPort = NULL, proxyUsername = NULL, proxyUrl = NULL WHERE proxyId = :proxyId")
    suspend fun clearAgentsForProxy(proxyId: String)

    @Query("UPDATE agents SET isPinned = :pinned, tagsCsv = :tagsCsv WHERE id = :agentId")
    suspend fun updatePinTags(agentId: String, pinned: Boolean, tagsCsv: String)

    @Query("DELETE FROM agents")
    suspend fun deleteAll()
}

@Dao
interface RoomDao {
    @Query("SELECT * FROM rooms ORDER BY name ASC")
    fun allRooms(): Flow<List<RoomEntity>>

    @Query("SELECT * FROM rooms ORDER BY name ASC")
    suspend fun allRoomsOnce(): List<RoomEntity>

    @Query("SELECT * FROM rooms WHERE id = :id LIMIT 1")
    suspend fun byId(id: String): RoomEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(room: RoomEntity)

    @Query("UPDATE rooms SET coManagerAgentId = :agentId WHERE id = :roomId")
    suspend fun updateCoManager(roomId: String, agentId: String?)
}

@Dao
interface UserDao {
    @Query("SELECT * FROM users ORDER BY displayName ASC")
    fun allUsers(): Flow<List<UserEntity>>

    @Query("SELECT * FROM users ORDER BY displayName ASC")
    suspend fun allUsersOnce(): List<UserEntity>

    @Query("SELECT * FROM users WHERE id = :id LIMIT 1")
    suspend fun byId(id: String): UserEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(user: UserEntity)
}
