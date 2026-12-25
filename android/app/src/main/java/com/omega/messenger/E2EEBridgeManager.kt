package com.omega.messenger

import android.content.Context
import android.content.Intent
import com.omega.messenger.e2ee.mobile.Bridge
import com.omega.messenger.e2ee.mobile.Mobile
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns the Go Mobile Messenger E2EE session. All persistent key material is
 * passed through E2EEStateVault; PINs and recovery codes are never persisted.
 */
object E2EEBridgeManager {
    const val ACTION_EVENT = "com.omega.messenger.action.E2EE_EVENT"
    const val EXTRA_EVENT_JSON = "event_json"

    private val lock = Any()
    private val controlExecutor = Executors.newSingleThreadExecutor()
    private val eventExecutor = Executors.newCachedThreadPool()
    private val inboxSyncExecutor = Executors.newSingleThreadExecutor()
    private val pendingReadyCallbacks = mutableListOf<Pair<String, (Boolean, String) -> Unit>>()
    private val generation = AtomicLong(0)
    @Volatile private var inboxSyncScheduledRun: Long = -1L

    @Volatile private var bridge: Bridge? = null
    @Volatile private var accountId: String = ""
    @Volatile private var status: String = "Not connected"

    fun statusText(): String = status

    fun isConnected(userId: String): Boolean {
        val current = synchronized(lock) { if (accountId == userId) bridge else null }
        return try { current?.isE2EEConnected() == true } catch (_: Exception) { false }
    }

    // Messenger default E2EE (Tincan) uses 7, 8 and 13. Types 15 and 16
    // are encrypted-over-WhatsApp conversations. Keep this in sync with mobile.Bridge.
    fun isE2EEThreadType(threadType: Int): Boolean =
        threadType == 7 || threadType == 8 || threadType == 13 ||
            threadType == 15 || threadType == 16

    fun isGroupThreadType(threadType: Int): Boolean = threadType == 8 || threadType == 16

    // The GraphQL inbox API exposes only ONE_TO_ONE/GROUP (1/2). Read the
    // actual numeric E2EE type from Messenger's authenticated local sync cache.
    fun getThreadType(userId: String, threadId: String): Int {
        synchronized(lock) {
            if (accountId != userId) return 0
            val current = bridge ?: return 0
            return try { current.getThreadType(threadId).toInt() } catch (_: Exception) { 0 }
        }
    }

    fun getE2EEThreads(userId: String): String {
        val current = synchronized(lock) {
            if (accountId != userId) null else bridge
        } ?: return "[]"
        return try {
            // The Messenger local-sync cache remains useful while the E2EE
            // socket is reconnecting; inbox rendering must not wait for it.
            current.getE2EEThreads()
        } catch (error: Exception) {
            AppDebugLog.recordException("WARN", "E2EE", "Encrypted thread cache could not be read", error)
            "[]"
        }
    }

    fun start(
        context: Context,
        cookieHeader: String,
        userId: String,
        callback: ((Boolean, String) -> Unit)? = null
    ) {
        val appContext = context.applicationContext
        controlExecutor.execute {
            var candidate: Bridge? = null
            var published = false
            try {
                require(cookieHeader.isNotBlank()) { "Messenger session cookie is missing" }
                require(userId.isNotBlank()) { "Messenger account ID is missing" }

                val existing = synchronized(lock) {
                    if (accountId == userId) bridge else null
                }
                if (existing != null) {
                    if (existing.isE2EEConnected()) {
                        status = "Connected"
                        callback?.invoke(true, "Secure messaging is already connected.")
                    } else if (status == "Connection failed") {
                        callback?.invoke(false, "Secure messaging needs attention; the saved session was retained.")
                    } else {
                        if (callback != null) synchronized(lock) {
                            pendingReadyCallbacks.add(userId to callback)
                        }
                        status = "Reconnecting…"
                    }
                    return@execute
                }

                closeCurrent(appContext)
                status = "Connecting…"
                val stored = E2EEStateVault.load(appContext, userId)
                val created = Mobile.newBridge()
                candidate = created
                created.init(
                    cookieHeader,
                    userId,
                    stored?.deviceData.orEmpty(),
                    stored?.historyDeviceData.orEmpty(),
                    appContext.cacheDir.absolutePath
                )
                val profile = JSONObject(created.connect())
                if (profile.get("userId").toString() != userId) {
                    throw IOException("Messenger account does not match the active OmegA account")
                }
                AppDebugLog.record(
                    "INFO", "E2EE",
                    "Messenger local-sync initial cache: threads=${profile.optInt("threadCacheCount")}, " +
                        "encrypted=${profile.optInt("encryptedThreadCount")}; older pages scheduled in background"
                )

                val run = generation.incrementAndGet()
                synchronized(lock) {
                    bridge = created
                    accountId = userId
                    status = "Connecting encrypted messaging…"
                }
                published = true
                currentContext = appContext
                if (callback != null) synchronized(lock) {
                    pendingReadyCallbacks.add(userId to callback)
                }
                // Publish the first local-sync snapshot before waiting for the
                // E2EE socket. The normal Inbox can merge names and avatars now.
                val cacheEvent = JSONObject()
                    .put("type", "inboxCacheUpdated")
                    .put("data", profile)
                appContext.sendBroadcast(
                    Intent(ACTION_EVENT)
                        .setPackage(appContext.packageName)
                        .putExtra(EXTRA_EVENT_JSON, cacheEvent.toString())
                )
                startEventLoop(appContext, created, userId, run)

                try {
                    // messagix/whatsmeow already has native auto-reconnect enabled.
                    // Do not cancel that reconnect loop just because the first
                    // handshake takes longer than a UI-oriented timeout.
                    created.connectE2EE()
                } catch (error: Exception) {
                    status = "Connection failed"
                    AppDebugLog.recordException("ERROR", "E2EE", "Secure messaging connection failed", error)
                    completePendingStartCallbacks(
                        userId, false,
                        error.message?.take(240)?.ifBlank { "Secure messaging connection failed." }
                            ?: "Secure messaging connection failed."
                    )
                    return@execute
                }

                if (created.isE2EEConnected()) {
                    scheduleInboxSync(appContext, created, userId, run)
                    persistState(appContext, userId, created)
                    status = "Connected"
                    completePendingStartCallbacks(userId, true, "End-to-end encryption connected.")
                } else {
                    status = "Reconnecting…"
                    AppDebugLog.record("WARN", "E2EE", "Secure transport is reconnecting in the background; device state remains active")
                }
            } catch (error: Exception) {
                if (!published) {
                    try { candidate?.close() } catch (_: Exception) { }
                }
                status = "Connection failed"
                AppDebugLog.recordException("ERROR", "E2EE", "Secure messaging connection failed", error)
                val message = error.message?.take(240)?.ifBlank { "Secure messaging connection failed." }
                    ?: "Secure messaging connection failed."
                if (published) completePendingStartCallbacks(userId, false, message)
                else callback?.invoke(false, message)
            }
        }
    }

    fun stop(context: Context, callback: (() -> Unit)? = null) {
        val appContext = context.applicationContext
        controlExecutor.execute {
            closeCurrent(appContext)
            callback?.invoke()
        }
    }

    fun getSecureStorageStatus(
        userId: String,
        callback: (String?, String?) -> Unit
    ) {
        controlExecutor.execute {
            try {
                val current = currentBridge(userId)
                val result = current.getSecureStorageStatus()
                persistStateForCurrent(current, userId)
                callback(result, null)
            } catch (error: Exception) {
                AppDebugLog.recordException("ERROR", "E2EE", "Secure Storage status request failed", error)
                callback(null, error.message?.take(240) ?: "Could not read Messenger Secure Storage status")
            }
        }
    }

    fun restorePin(
        userId: String,
        pin: String,
        callback: (String?, String?) -> Unit
    ) {
        controlExecutor.execute {
            try {
                require(pin.length == 6 && pin.all { it in '0'..'9' }) {
                    "Messenger Secure Storage PIN must contain six digits"
                }
                val current = currentBridge(userId)
                val result = current.restorePIN(pin)
                persistStateForCurrent(current, userId)
                callback(result, null)
            } catch (error: Exception) {
                AppDebugLog.recordException("ERROR", "E2EE", "Secure Storage PIN restore failed", error)
                callback(null, error.message?.take(240) ?: "Messenger Secure Storage restore failed")
            }
        }
    }

    fun retryHistoryEnrollment(
        userId: String,
        callback: (String?, String?) -> Unit
    ) {
        controlExecutor.execute {
            try {
                val current = currentBridge(userId)
                val result = current.retryHistoryEnrollment()
                persistStateForCurrent(current, userId)
                callback(result, null)
            } catch (error: Exception) {
                AppDebugLog.recordException("ERROR", "E2EE", "Secure Storage enrollment retry failed", error)
                callback(null, error.message?.take(240) ?: "Secure Storage enrollment retry failed")
            }
        }
    }

    fun fetchHistory(
        userId: String,
        threadId: String,
        serverThreadKey: String,
        isGroup: Boolean,
        beforeTimestamp: Long,
        count: Int,
        callback: (String?, String?) -> Unit
    ) {
        controlExecutor.execute {
            try {
                val current = currentBridge(userId)
                val result = current.fetchHistory(threadId, serverThreadKey, isGroup, beforeTimestamp, count.toLong())
                persistStateForCurrent(current, userId)
                callback(result, null)
            } catch (error: Exception) {
                AppDebugLog.recordException("ERROR", "E2EE", "Encrypted history fetch failed", error)
                callback(null, error.message?.take(240) ?: "Encrypted history could not be loaded")
            }
        }
    }

    fun markRead(
        userId: String,
        threadId: Long,
        watermarkTimestamp: Long,
        callback: (String?) -> Unit
    ) {
        controlExecutor.execute {
            try {
                require(threadId > 0L) { "A valid Facebook thread ID is required" }
                require(watermarkTimestamp > 0L) { "A valid read watermark timestamp is required" }
                val current = currentBridge(userId)
                current.markRead(threadId, watermarkTimestamp)
                AppDebugLog.record("INFO", "READ_RECEIPT", "Messenger watermark read receipt sent")
                callback(null)
            } catch (error: Exception) {
                AppDebugLog.recordException("ERROR", "READ_RECEIPT", "Messenger watermark read receipt failed", error)
                callback(error.message?.take(240) ?: "Messenger read receipt failed")
            }
        }
    }

    fun sendText(
        userId: String,
        threadId: Long,
        isGroup: Boolean,
        text: String,
        replyToId: String = "",
        replyToSenderJid: String = "",
        callback: (String?, String?) -> Unit
    ) {
        controlExecutor.execute {
            try {
                val current = currentBridge(userId)
                val result = current.sendText(threadId, isGroup, text, replyToId, replyToSenderJid)
                persistStateForCurrent(current, userId)
                callback(result, null)
            } catch (error: Exception) {
                AppDebugLog.recordException("ERROR", "E2EE", "Encrypted text send failed", error)
                callback(null, error.message?.take(240) ?: "Encrypted message could not be sent")
            }
        }
    }

    fun sendMedia(
        userId: String, threadId: Long, isGroup: Boolean, mediaType: String,
        data: ByteArray, mimeType: String, filename: String, caption: String,
        width: Int, height: Int, duration: Int, replyToId: String = "",
        replyToSenderJid: String = "", callback: (String?, String?) -> Unit
    ) {
        controlExecutor.execute {
            try {
                val current = currentBridge(userId)
                val result = current.sendMedia(threadId, isGroup, mediaType, data, mimeType, filename, caption, width.toLong(), height.toLong(), duration.toLong(), replyToId, replyToSenderJid)
                persistStateForCurrent(current, userId)
                callback(result, null)
            } catch (error: Exception) {
                AppDebugLog.recordException("ERROR", "E2EE", "Encrypted media send failed", error)
                callback(null, error.message?.take(240) ?: "Encrypted media could not be sent")
            }
        }
    }

    fun downloadMedia(userId: String, optionsJson: String, callback: (ByteArray?, String?) -> Unit) {
        controlExecutor.execute {
            try {
                val current = currentBridge(userId)
                callback(current.downloadMedia(optionsJson), null)
            } catch (error: Exception) {
                AppDebugLog.recordException("ERROR", "E2EE", "Encrypted media download failed", error)
                callback(null, error.message?.take(240) ?: "Encrypted media could not be downloaded")
            }
        }
    }

    private fun currentBridge(userId: String): Bridge {
        val current = synchronized(lock) {
            if (accountId != userId) throw IOException("Secure messaging is not connected for this account")
            bridge ?: throw IOException("Secure messaging is not connected")
        }
        val deadline = System.currentTimeMillis() + 15_000L
        while (true) {
            if (current.isE2EEConnected()) return current
            if (System.currentTimeMillis() >= deadline) {
                throw IOException("Secure messaging is reconnecting; please try again shortly")
            }
            try {
                Thread.sleep(200L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Secure messaging wait was interrupted")
            }
        }
    }

    private fun persistState(context: Context, userId: String, current: Bridge) {
        val deviceData = current.getDeviceData()
        val historyData = current.getHistoryDeviceData()
        E2EEStateVault.save(context, userId, E2EEStoredState(deviceData, historyData))
    }

    private fun persistStateForCurrent(current: Bridge, userId: String) {
        persistState(currentContext ?: throw IOException("E2EE application context is unavailable"), userId, current)
    }

    @Volatile private var currentContext: Context? = null

    private fun startEventLoop(context: Context, current: Bridge, userId: String, run: Long) {
        currentContext = context.applicationContext
        eventExecutor.execute {
            while (generation.get() == run && synchronized(lock) { bridge === current && accountId == userId }) {
                val raw = try { current.nextEvent(25_000) } catch (_: Exception) { "" }
                if (raw.isBlank()) continue
                try {
                    val event = JSONObject(raw)
                    val type = event.optString("type")
                    val data = event.optJSONObject("data")
                    if (type == "deviceDataChanged") {
                        try { persistState(context, userId, current) } catch (_: Exception) { }
                    }
                    if (type == "disconnected" && data?.optBoolean("isE2EE", false) == true) {
                        val retryable = data.optBoolean("retryable", false) ||
                            data.optBoolean("nativeReconnecting", false)
                        status = if (retryable) "Reconnecting…" else "Connection failed"
                        if (!retryable) {
                            completePendingStartCallbacks(userId, false, "Messenger encrypted transport needs attention.")
                        }
                    }
                    if (current.isE2EEConnected() &&
                        (type == "e2eeConnected" || type == "reconnected" || type == "ready")) {
                        scheduleInboxSync(context, current, userId, run)
                        status = "Connected"
                        try { persistState(context, userId, current) } catch (_: Exception) { }
                        completePendingStartCallbacks(userId, true, "End-to-end encryption connected.")
                    }
                    context.sendBroadcast(
                        Intent(ACTION_EVENT)
                            .setPackage(context.packageName)
                            .putExtra(EXTRA_EVENT_JSON, raw)
                    )
                } catch (_: Exception) {
                    // Do not log raw E2EE event payloads; they may contain plaintext.
                }
            }
        }
    }

    private fun completePendingStartCallbacks(userId: String, ok: Boolean, message: String) {
        val callbacks = synchronized(lock) {
            val matches = pendingReadyCallbacks.filter { it.first == userId }.map { it.second }
            pendingReadyCallbacks.removeAll { it.first == userId }
            matches
        }
        callbacks.forEach { callback ->
            try { callback(ok, message) } catch (_: Exception) { }
        }
    }

    private fun scheduleInboxSync(context: Context, current: Bridge, userId: String, run: Long) {
        if (!current.isE2EEConnected()) return
        val shouldStart = synchronized(lock) {
            if (inboxSyncScheduledRun == run) false
            else {
                inboxSyncScheduledRun = run
                true
            }
        }
        if (shouldStart) syncInboxInBackground(context, current, userId, run)
    }

    private fun syncInboxInBackground(context: Context, current: Bridge, userId: String, run: Long) {
        inboxSyncExecutor.execute {
            var lastError: Exception? = null
            for (attempt in 0..2) {
                if (generation.get() != run || synchronized(lock) { bridge !== current || accountId != userId }) {
                    return@execute
                }
                try {
                    val result = JSONObject(current.syncInboxThreads())
                    AppDebugLog.record(
                        "INFO", "INBOX",
                        "Messenger E2EE background inbox sync complete: pages=${result.optInt("pages")}, " +
                            "threads=${result.optInt("threadCacheCount")}, encrypted=${result.optInt("encryptedThreadCount")}"
                    )
                    val event = JSONObject()
                        .put("type", "inboxSyncCompleted")
                        .put("data", result)
                    context.sendBroadcast(
                        Intent(ACTION_EVENT)
                            .setPackage(context.packageName)
                            .putExtra(EXTRA_EVENT_JSON, event.toString())
                    )
                    return@execute
                } catch (error: Exception) {
                    lastError = error
                    AppDebugLog.recordException(
                        "WARN", "INBOX",
                        "Messenger E2EE background inbox sync attempt ${attempt + 1} failed",
                        error
                    )
                    if (attempt < 2) {
                        try { Thread.sleep(1_000L * (attempt + 1)) } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return@execute
                        }
                    }
                }
            }
            if (lastError != null) {
                // Allow the next authenticated reconnect/ready event to schedule
                // another bounded sync attempt; a failed run must not poison the
                // generation guard permanently.
                synchronized(lock) {
                    if (generation.get() == run && bridge === current &&
                        accountId == userId && inboxSyncScheduledRun == run) {
                        inboxSyncScheduledRun = -1L
                    }
                }
                AppDebugLog.record(
                    "WARN", "INBOX",
                    "Messenger E2EE background inbox sync stopped: " +
                        (lastError?.message ?: "unknown error").take(160)
                )
            }
        }
    }

    private fun closeCurrent(context: Context) {
        val previous = synchronized(lock) {
            val old = bridge
            val oldAccount = accountId
            bridge = null
            accountId = ""
            generation.incrementAndGet()
            status = "Disconnected"
            if (old == null || oldAccount.isBlank()) null else Pair(old, oldAccount)
        } ?: return

        completePendingStartCallbacks(previous.second, false, "Messenger account session was closed.")
        try { persistState(context, previous.second, previous.first) } catch (_: Exception) { }
        try { previous.first.close() } catch (_: Exception) { }
    }
}
