package com.omega.messenger

import org.json.JSONArray
import java.util.LinkedHashMap

/**
 * Small access-ordered cache for recently opened conversations.
 * Full history remains in the encrypted on-disk MessageCache; this cache is
 * deliberately bounded so opening many chats cannot retain every transcript in heap.
 */
class ConversationMemoryCache(
    private val maxEntries: Int,
    private val maxBytes: Long
) {
    private data class Snapshot(val messages: JSONArray, val bytes: Long)

    private val entries = LinkedHashMap<String, Snapshot>(8, 0.75f, true)
    private var retainedBytes = 0L

    @Synchronized
    operator fun get(threadId: String): JSONArray? = entries[threadId]?.messages

    @Synchronized
    operator fun set(threadId: String, messages: JSONArray) {
        if (threadId.isBlank()) return
        // Re-rendering the same in-memory snapshot must not serialize and deep-copy
        // the entire conversation on the UI thread every time a screen is opened.
        if (entries[threadId]?.messages === messages) return
        val copy = JSONArray(messages.toString())
        val bytes = copy.toString().toByteArray(Charsets.UTF_8).size.toLong()
        entries.remove(threadId)?.let { retainedBytes -= it.bytes }
        if (bytes > maxBytes) return

        entries[threadId] = Snapshot(copy, bytes)
        retainedBytes += bytes
        while (entries.size > maxEntries || retainedBytes > maxBytes) {
            val oldestKey = entries.entries.iterator().let { iterator ->
                if (iterator.hasNext()) iterator.next().key else null
            } ?: break
            entries.remove(oldestKey)?.let { retainedBytes -= it.bytes }
        }
    }

    @Synchronized
    fun remove(threadId: String): JSONArray? {
        val removed = entries.remove(threadId) ?: return null
        retainedBytes -= removed.bytes
        return removed.messages
    }

    @Synchronized
    fun clear() {
        entries.clear()
        retainedBytes = 0L
    }
}
