package com.omega.messenger

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps Messenger's server-owned mute_until metadata current for notification decisions.
 * The encrypted ThreadCache remains a fallback; it is never treated as the live source.
 */
object NotificationMuteSync {
    private const val SNAPSHOT_INTERVAL_MS = 90_000L
    private const val TARGET_INTERVAL_MS = 90_000L
    private val lock = Any()
    private val lastSnapshotAt = ConcurrentHashMap<String, Long>()
    private val lastTargetAt = ConcurrentHashMap<String, Long>()
    private val lastInboxRefreshAt = ConcurrentHashMap<String, Long>()
    private val serverThreads = ConcurrentHashMap<String, JSONObject>()

    fun threadIds(items: JSONArray): List<String> {
        val ids = LinkedHashSet<String>()
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            val event = item.optJSONObject("event") ?: continue
            val nested = event.optJSONObject("message")
            val logData = event.optJSONObject("logMessageData")
            val metadata = nested?.optJSONObject("messageMetadata")
                ?: nested?.optJSONObject("message_metadata")
                ?: event.optJSONObject("messageMetadata")
                ?: event.optJSONObject("message_metadata")
            val threadKey = logData?.optJSONObject("threadKey")
                ?: event.optJSONObject("threadKey")
                ?: nested?.optJSONObject("threadKey")
                ?: metadata?.optJSONObject("threadKey")
                ?: metadata?.optJSONObject("thread_key")
            val id = sequenceOf(
                event.optString("threadID"), event.optString("threadId"),
                nested?.optString("threadID").orEmpty(), nested?.optString("threadId").orEmpty(),
                logData?.optString("threadID").orEmpty(), logData?.optString("threadId").orEmpty(),
                threadKey?.optString("threadFbId").orEmpty(),
                threadKey?.optString("thread_fbid").orEmpty(),
                threadKey?.optString("otherUserFbId").orEmpty(),
                threadKey?.optString("other_user_id").orEmpty(),
                item.optString("threadID"), item.optString("threadId")
            ).firstOrNull { it.isNotBlank() && it != "null" }?.trim().orEmpty()
            if (id.isNotBlank()) ids.add(id)
        }
        return ids.toList()
    }

    /**
     * Fetches a fresh Messenger inbox snapshot periodically, then resolves event threads
     * outside the first page through FCA's thread-info query. Call from a worker thread.
     */
    fun refresh(context: Context, userId: String, threadIds: Collection<String>): Boolean {
        if (userId.isBlank()) return false
        val requested = threadIds.map { it.trim() }
            .filter { it.isNotBlank() && it != "null" }
            .distinct()
        if (requested.isEmpty()) return false
        var changed = false
        synchronized(lock) {
            val now = System.currentTimeMillis()
            if (now - (lastSnapshotAt[userId] ?: 0L) >= SNAPSHOT_INTERVAL_MS) {
                lastSnapshotAt[userId] = now
                try {
                    val response = FcaBridgeClient.call(
                        "threadMuteSnapshot",
                        JSONObject(),
                        12_000
                    )
                    val rows = response.optJSONArray("threads") ?: JSONArray()
                    mergeSnapshot(context, userId, rows)
                    if (rows.length() > 0) changed = true
                    AppDebugLog.record("INFO", "NOTIFICATIONS",
                        "Refreshed Messenger mute metadata for ${rows.length()} inbox conversations")
                } catch (error: Exception) {
                    AppDebugLog.recordException("WARN", "NOTIFICATIONS",
                        "Messenger mute metadata refresh failed; using last verified cache", error)
                }
            }

            val targetRefresh = requested.filter { id ->
                val cached = serverThreads["$userId:$id"]
                val fromFreshSnapshot = cached?.optLong("_muteSnapshotAt", 0L) ?: 0L
                val last = lastTargetAt["$userId:$id"] ?: 0L
                fromFreshSnapshot < now - SNAPSHOT_INTERVAL_MS &&
                    now - last >= TARGET_INTERVAL_MS
            }
            if (targetRefresh.isNotEmpty()) {
                targetRefresh.forEach { id -> lastTargetAt["$userId:$id"] = now }
                try {
                    val response = FcaBridgeClient.call(
                        "threadMuteStatus",
                        JSONObject().put("threadIds", JSONArray(targetRefresh)),
                        12_000
                    )
                    val rows = response.optJSONObject("threads") ?: JSONObject()
                    for (id in targetRefresh) {
                        val info = rows.optJSONObject(id) ?: continue
                        updateServerThread(context, userId, id, info.opt("muteUntil"), now)
                        changed = true
                    }
                } catch (error: Exception) {
                    AppDebugLog.recordException("WARN", "NOTIFICATIONS",
                        "Targeted Messenger mute lookup failed; using last verified cache", error)
                }
            }
        }
        return changed
    }

    /**
     * Reconcile mute metadata immediately for MQTT-delivered thread changes.
     * This deliberately bypasses the periodic snapshot/target throttles so an MQTT
     * notification can reconcile mute state immediately, without waiting for a message.
     */
    fun refreshFromRealtime(context: Context, userId: String, threadIds: Collection<String>): Boolean {
        if (userId.isBlank()) return false
        val requested = threadIds.map { it.trim() }
            .filter { it.matches(Regex("\\d{1,30}")) }
            .distinct()
            .take(40)
        if (requested.isEmpty()) return false
        return try {
            val response = FcaBridgeClient.call(
                "threadMuteStatus",
                JSONObject().put("threadIds", JSONArray(requested)),
                15_000
            )
            val rows = response.optJSONObject("threads") ?: JSONObject()
            val cached = ThreadCache.load(context, userId, "INBOX") ?: JSONArray()
            val now = System.currentTimeMillis()
            var updated = false
            for (serverId in requested) {
                val info = rows.optJSONObject(serverId) ?: continue
                if (!info.has("muteUntil")) continue
                val aliases = LinkedHashSet<String>()
                aliases.add(serverId)
                for (index in 0 until cached.length()) {
                    val row = cached.optJSONObject(index) ?: continue
                    val rowId = row.optString("threadID").ifBlank { row.optString("threadId") }
                    if (rowId == serverId || row.optString("serverThreadKey") == serverId) {
                        if (rowId.isNotBlank() && rowId != "null") aliases.add(rowId)
                    }
                }
                updateServerThread(context, userId, serverId, info.opt("muteUntil"), now, aliases)
                updated = true
            }
            if (updated) {
                AppDebugLog.record("INFO", "NOTIFICATIONS",
                    "Applied immediate MQTT mute-state reconciliation for ${requested.size} thread(s)")
            }
            updated
        } catch (error: Exception) {
            AppDebugLog.recordException("WARN", "NOTIFICATIONS",
                "Immediate MQTT mute-state reconciliation failed; retaining last verified state", error)
            false
        }
    }

    /**
     * Apply a successful user-requested mute mutation immediately to the encrypted
     * inbox cache and both the Facebook server key and E2EE display ID. The next
     * server snapshot or MQTT reconciliation remains authoritative and can replace it.
     */
    fun applyActionState(
        context: Context,
        userId: String,
        serverThreadId: String,
        displayThreadId: String,
        muteSeconds: Long
    ) {
        if (userId.isBlank() || serverThreadId.isBlank()) return
        val muteUntil: Any = when {
            muteSeconds == 0L -> JSONObject.NULL
            muteSeconds == -1L -> -1L
            else -> System.currentTimeMillis() / 1000L + muteSeconds.coerceAtLeast(0L)
        }
        updateServerThread(
            context, userId, serverThreadId, muteUntil, System.currentTimeMillis(),
            setOf(serverThreadId, displayThreadId)
        )
    }

    fun refreshThreadNow(
        context: Context,
        userId: String,
        threadId: String,
        displayThreadId: String = threadId
    ): Boolean {
        if (userId.isBlank() || threadId.isBlank()) return false
        return try {
            val response = FcaBridgeClient.call(
                "threadMuteStatus",
                JSONObject().put("threadIds", JSONArray().put(threadId)).put("forceRefresh", true),
                15_000
            )
            val info = response.optJSONObject("threads")?.optJSONObject(threadId) ?: return false
            if (!info.has("muteUntil")) return false
            updateServerThread(
                context, userId, threadId, info.opt("muteUntil"), System.currentTimeMillis(),
                setOf(threadId, displayThreadId)
            )
            true
        } catch (error: Exception) {
            AppDebugLog.recordException("WARN", "NOTIFICATIONS",
                "Could not verify Messenger mute state after update", error)
            false
        }
    }

    /**
     * Reconcile cached inbox conversations against Facebook's live thread-info endpoint.
     * E2EE display IDs resolve through serverThreadKey and are updated as aliases.
     * Must be called from a worker thread; this interval does not depend on message events.
     */
    fun refreshAll(context: Context, userId: String, visibleRows: JSONArray? = null): Boolean {
        if (userId.isBlank()) return false
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val last = lastInboxRefreshAt[userId] ?: 0L
            if (now - last < 30_000L) return false
            lastInboxRefreshAt[userId] = now
        }

        return try {
            val cached = ThreadCache.load(context, userId, "INBOX") ?: JSONArray()
            val rowsByDisplayId = LinkedHashMap<String, JSONObject>()
            for (source in listOf(cached, visibleRows ?: JSONArray())) {
                for (index in 0 until source.length()) {
                    val row = source.optJSONObject(index) ?: continue
                    val displayId = row.optString("threadID")
                        .ifBlank { row.optString("threadId") }
                        .ifBlank { row.optString("id") }
                    if (displayId.isBlank() || displayId == "null") continue
                    rowsByDisplayId[displayId] = JSONObject(row.toString())
                }
            }

            val aliasesByServerId = LinkedHashMap<String, LinkedHashSet<String>>()
            for ((displayId, row) in rowsByDisplayId) {
                val explicitServerId = row.optString("serverThreadKey").trim()
                val serverId = explicitServerId.takeIf { it.matches(Regex("\\d{1,30}")) }
                    ?: displayId.takeIf { it.matches(Regex("\\d{1,30}")) }
                    ?: continue
                aliasesByServerId.getOrPut(serverId) { linkedSetOf(serverId) }.add(displayId)
            }
            if (aliasesByServerId.isEmpty()) return false

            var changed = false
            val cacheMuteUpdates = LinkedHashMap<String, Any?>()
            val entries = aliasesByServerId.entries.toList().take(80)
            for (batch in entries.chunked(40)) {
                val response = FcaBridgeClient.call(
                    "threadMuteStatus",
                    JSONObject().put("threadIds", JSONArray(batch.map { it.key })),
                    20_000
                )
                val serverRows = response.optJSONObject("threads") ?: JSONObject()
                for (entry in batch) {
                    val info = serverRows.optJSONObject(entry.key) ?: continue
                    // Missing metadata is not proof of "unmuted"; keep last verified state.
                    if (!info.has("muteUntil")) continue
                    val muteUntil = info.opt("muteUntil")
                    val stateChanged = entry.value.any { alias ->
                        val prior = serverThreads["$userId:$alias"]?.opt("muteUntil")
                            ?: rowsByDisplayId[alias]?.opt("muteUntil")
                        val priorKnown = serverThreads["$userId:$alias"]?.has("muteUntil") == true ||
                            rowsByDisplayId[alias]?.has("muteUntil") == true
                        !priorKnown || (prior?.toString() ?: "null") != (muteUntil?.toString() ?: "null")
                    }
                    updateServerThread(context, userId, entry.key, muteUntil, now, entry.value, persistCache = false)
                    entry.value.forEach { alias -> cacheMuteUpdates[alias] = muteUntil }
                    if (stateChanged) changed = true
                }
            }
            if (cacheMuteUpdates.isNotEmpty()) {
                val snapshot = ThreadCache.load(context, userId, "INBOX") ?: JSONArray()
                var cacheChanged = false
                for (index in 0 until snapshot.length()) {
                    val row = snapshot.optJSONObject(index) ?: continue
                    val displayId = row.optString("threadID").ifBlank { row.optString("threadId") }
                    val lookupId = if (cacheMuteUpdates.containsKey(displayId)) displayId
                        else row.optString("serverThreadKey").takeIf { cacheMuteUpdates.containsKey(it) }
                    if (lookupId != null) {
                        row.put("muteUntil", cacheMuteUpdates[lookupId] ?: JSONObject.NULL)
                        cacheChanged = true
                    }
                }
                if (cacheChanged) ThreadCache.save(context, userId, "INBOX", snapshot)
            }
            AppDebugLog.record("INFO", "NOTIFICATIONS",
                "Reconciled Facebook mute state for ${entries.size} inbox conversations")
            changed
        } catch (error: Exception) {
            synchronized(lock) { lastInboxRefreshAt.remove(userId) }
            AppDebugLog.recordException("WARN", "NOTIFICATIONS",
                "Facebook inbox mute reconciliation failed; retaining last verified state", error)
            false
        }
    }

    private fun mergeSnapshot(context: Context, userId: String, rows: JSONArray) {
        val cached = ThreadCache.load(context, userId, "INBOX") ?: JSONArray()
        val byId = LinkedHashMap<String, JSONObject>()
        for (index in 0 until cached.length()) {
            val row = cached.optJSONObject(index) ?: continue
            val id = row.optString("threadID").ifBlank { row.optString("threadId") }
            if (id.isNotBlank()) byId[id] = JSONObject(row.toString())
        }
        val now = System.currentTimeMillis()
        for (index in 0 until rows.length()) {
            val fresh = rows.optJSONObject(index) ?: continue
            val id = fresh.optString("threadID").ifBlank { fresh.optString("threadId") }
            if (id.isBlank()) continue
            // An omitted field is an incomplete response, not an authoritative unmute.
            if (!fresh.has("muteUntil")) continue
            val muteUntil = fresh.opt("muteUntil")
            val verified = JSONObject(fresh.toString()).put("_muteSnapshotAt", now)
            serverThreads["$userId:$id"] = verified
            for (old in byId.values) {
                val displayId = old.optString("threadID").ifBlank { old.optString("threadId") }
                if (displayId == id || old.optString("serverThreadKey") == id) {
                    old.put("muteUntil", muteUntil)
                    if (displayId.isNotBlank() && displayId != "null") {
                        serverThreads["$userId:$displayId"] = JSONObject(verified.toString())
                            .put("threadID", displayId)
                    }
                }
            }
        }
        if (byId.isNotEmpty()) ThreadCache.save(context, userId, "INBOX", JSONArray(byId.values))
    }

    private fun updateServerThread(
        context: Context,
        userId: String,
        threadId: String,
        muteUntil: Any?,
        refreshedAt: Long,
        displayThreadIds: Collection<String> = listOf(threadId),
        persistCache: Boolean = true
    ) {
        val value = serverThreads["$userId:$threadId"]?.let { JSONObject(it.toString()) }
            ?: JSONObject().put("threadID", threadId)
        value.put("muteUntil", muteUntil ?: JSONObject.NULL)
        value.put("_muteSnapshotAt", refreshedAt)
        serverThreads["$userId:$threadId"] = JSONObject(value.toString())

        // E2EE hybrid IDs can differ from the numeric Facebook inbox key.
        // Publish the same verified server state under both identities for UI lookups.
        displayThreadIds.filter { it.isNotBlank() && it != "null" }.forEach { displayId ->
            val alias = JSONObject(value.toString()).put("threadID", displayId)
            serverThreads["$userId:$displayId"] = alias
        }

        if (!persistCache) return
        // Update only mute metadata in the existing encrypted snapshot. Preserve all
        // other conversation fields and never create a partial/ghost inbox row.
        val cached = ThreadCache.load(context, userId, "INBOX") ?: return
        var changed = false
        for (index in 0 until cached.length()) {
            val row = cached.optJSONObject(index) ?: continue
            val id = row.optString("threadID").ifBlank { row.optString("threadId") }
            if (id == threadId || row.optString("serverThreadKey") == threadId ||
                displayThreadIds.contains(id)) {
                row.put("muteUntil", muteUntil ?: JSONObject.NULL)
                changed = true
            }
        }
        if (changed) ThreadCache.save(context, userId, "INBOX", cached)
    }

    fun isMuted(context: Context, userId: String, threadId: String, fallback: JSONObject?): Boolean {
        if (threadId.isBlank()) return false
        val now = System.currentTimeMillis()
        val prefs = ExternalPreferences.get(context, "omega_thread_mutes")
        val server = serverThreads["$userId:$threadId"]
        val hasServerState = (server != null && server.has("muteUntil")) ||
            (fallback != null && fallback.has("muteUntil"))
        val raw = if (server != null && server.has("muteUntil")) server.opt("muteUntil")
            else fallback?.opt("muteUntil")
        val parsed = when (raw) {
            is Number -> raw.toLong()
            is String -> raw.trim().toLongOrNull() ?: 0L
            else -> 0L
        }
        if (!hasServerState) {
            val localUntil = prefs.getLong("${userId}_${threadId}", 0L)
            if (localUntil > now) return true
            if (localUntil > 0L) prefs.edit().remove("${userId}_${threadId}").apply()
        }
        if (parsed == -1L) return true
        if (parsed <= 0L) return false
        val untilMillis = if (parsed < 1_000_000_000_000L) parsed * 1000L else parsed
        return untilMillis > now
    }
}
