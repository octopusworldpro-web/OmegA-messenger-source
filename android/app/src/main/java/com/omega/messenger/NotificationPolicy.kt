package com.omega.messenger

import org.json.JSONArray
import org.json.JSONObject

/** Shared notification policy for foreground, background and encrypted messages. */
internal object NotificationPolicy {
    fun shouldNotify(isMuted: Boolean, isMentioned: Boolean): Boolean = !isMuted || isMentioned

    fun isMentioned(payload: JSONObject?, userId: String): Boolean {
        val target = userId.trim()
        return payload != null && target.isNotBlank() && inspectObject(payload, target, 0)
    }

    fun eventKey(event: JSONObject, item: JSONObject): String {
        val nested = event.optJSONObject("message")
        val explicit = sequenceOf(
            item.optString("id"), event.optString("messageID"), event.optString("messageId"),
            event.optString("id"), nested?.optString("messageID").orEmpty(),
            nested?.optString("messageId").orEmpty(), nested?.optString("id").orEmpty()
        ).firstOrNull { it.isNotBlank() && it != "null" }
        if (!explicit.isNullOrBlank()) return explicit
        val threadId = event.optString("threadID").ifBlank {
            event.optString("threadId").ifBlank {
                nested?.optString("threadID").orEmpty().ifBlank { nested?.optString("threadId").orEmpty() }
            }
        }
        val senderId = event.optString("senderID").ifBlank { event.optString("senderId") }
        val timestamp = event.optString("timestamp").ifBlank { event.optString("timestampMs") }
        val body = event.optString("body").ifBlank { event.optString("text") }
        return "$threadId:$senderId:$timestamp:${body.hashCode()}"
    }

    private fun inspectObject(node: JSONObject, target: String, depth: Int): Boolean {
        if (depth > 8) return false
        val keys = node.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = node.opt(key)
            val normalized = key.lowercase()
            if (normalized.contains("mention") || normalized.contains("tagged")) {
                if (mentionValueMatches(value, target, depth + 1)) return true
            } else if (value is JSONObject && inspectObject(value, target, depth + 1)) {
                return true
            } else if (value is JSONArray && inspectArray(value, target, depth + 1)) {
                return true
            }
        }
        return false
    }

    private fun inspectArray(array: JSONArray, target: String, depth: Int): Boolean {
        if (depth > 8) return false
        for (index in 0 until array.length()) {
            val value = array.opt(index)
            if (value is JSONObject && inspectObject(value, target, depth + 1)) return true
            if (value is JSONArray && inspectArray(value, target, depth + 1)) return true
        }
        return false
    }

    private fun mentionValueMatches(value: Any?, target: String, depth: Int): Boolean {
        if (depth > 8 || value == null || value == JSONObject.NULL) return false
        return when (value) {
            is JSONObject -> {
                val idKeys = listOf("userId", "userID", "user_id", "id", "actorId", "actor_id", "targetId", "target_id")
                if (value.has(target) || idKeys.any { key -> value.optString(key).trim() == target }) true
                else {
                    val keys = value.keys()
                    var found = false
                    while (keys.hasNext() && !found) {
                        val child = value.opt(keys.next())
                        if (child is JSONObject && mentionValueMatches(child, target, depth + 1)) found = true
                        else if (child is JSONArray && mentionArrayMatches(child, target, depth + 1)) found = true
                    }
                    found
                }
            }
            is JSONArray -> mentionArrayMatches(value, target, depth + 1)
            is Number -> value.toLong().toString() == target
            is String -> {
                val text = value.trim()
                if (text.startsWith("[") || text.startsWith("{")) {
                    try {
                        if (text.startsWith("[")) mentionArrayMatches(JSONArray(text), target, depth + 1)
                        else mentionValueMatches(JSONObject(text), target, depth + 1)
                    } catch (_: Exception) { false }
                } else text.split(Regex("[,\\s]+")).any { it.trim() == target }
            }
            else -> false
        }
    }

    private fun mentionArrayMatches(array: JSONArray, target: String, depth: Int): Boolean {
        if (depth > 8) return false
        for (index in 0 until array.length()) {
            when (val value = array.opt(index)) {
                is JSONObject -> if (mentionValueMatches(value, target, depth + 1)) return true
                is JSONArray -> if (mentionArrayMatches(value, target, depth + 1)) return true
                is Number -> if (value.toLong().toString() == target) return true
                is String -> if (value.trim() == target) return true
            }
        }
        return false
    }
}
