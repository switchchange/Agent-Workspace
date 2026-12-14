package com.bubu.agentworkspace.domain.usecase

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Live "who is working right now" tracker (v1.2, Group A item 8).
 *
 * A plain in-memory singleton: it is UI state, not persisted data.
 * Every adapter invocation marks its agent working first and idle in
 * `finally`, so a stuck call can never leave a stale Working badge.
 *
 * [waiting] is the @-mention side: an agent id is waiting from the
 * moment it is @-mentioned in a room until its dispatch finishes
 * (reply delivered, no_adapter, or failure). The UI renders it as
 * "Waiting: <name>".
 */
class WorkingTracker {
    private val _working = MutableStateFlow<Set<String>>(emptySet())
    val working: StateFlow<Set<String>> = _working.asStateFlow()

    private val _waiting = MutableStateFlow<Map<String, Long>>(emptyMap())
    val waiting: StateFlow<Map<String, Long>> = _waiting.asStateFlow()

    fun markWorking(agentId: String) {
        _working.value = _working.value + agentId
    }

    fun markIdle(agentId: String) {
        _working.value = _working.value - agentId
    }

    fun isWorking(agentId: String): Boolean = _working.value.contains(agentId)

    fun markWaiting(agentId: String, atMillis: Long = System.currentTimeMillis()) {
        _waiting.value = _waiting.value + (agentId to atMillis)
    }

    fun clearWaiting(agentId: String) {
        _waiting.value = _waiting.value - agentId
    }

    /**
     * v1.7.6-fix stale queue cleanup: a waiting entry older than
     * [maxAgeMillis] can no longer be a live turn (WebView hard cap
     * is 210s + ack/baseline; API retries are far shorter). Such an
     * entry is a leftover from a cancelled/finished dispatch and
     * must not hold the channel's "Menunggu" banner forever.
     * Returns the expired agent ids so the caller can report them
     * honestly. Session/API state is never touched here.
     */
    fun pruneStaleWaiting(
        maxAgeMillis: Long = STALE_WAITING_MILLIS,
        nowMillis: Long = System.currentTimeMillis(),
    ): List<String> {
        val expired = _waiting.value.entries
            .filter { nowMillis - it.value > maxAgeMillis }
            .map { it.key }
        if (expired.isNotEmpty()) {
            _waiting.value = _waiting.value - expired.toSet()
        }
        return expired
    }

    /** Manual cleanup from the Office banner; returns cleared ids. */
    fun clearAllWaiting(): List<String> {
        val cleared = _waiting.value.keys.toList()
        _waiting.value = emptyMap()
        return cleared
    }

    companion object {
        /** 6 minutes: beyond every legitimate single-turn budget. */
        const val STALE_WAITING_MILLIS = 6 * 60_000L
    }

    fun isWaiting(agentId: String): Boolean = _waiting.value.containsKey(agentId)

    /** Runs [block] with the agent marked working; always clears it. */
    suspend fun <T> track(agentId: String, block: suspend () -> T): T {
        markWorking(agentId)
        try {
            return block()
        } finally {
            markIdle(agentId)
        }
    }
}
