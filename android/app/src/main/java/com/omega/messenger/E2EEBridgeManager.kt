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
    private val generation = AtomicLong(0)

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
            if (!current.isE2EEConnected()) "[]" else current.getE2EEThreads()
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
            try {
                require(cookieHeader.isNotBlank()) { "Messenger session cookie is missing" }
                require(userId.isNotBlank()) { "Messenger account ID is missing" }
                if (isConnected(userId)) {
                    callback?.invoke(true, "Secure messaging is already connected.")
                    return@execute
                }

                closeCurrent(appContext)
                status = "Connecting…"
                val stored = E2EEStateVault.load(appContext, userId)
                val candidate = Mobile.newBridge()
                try {
                    candidate.init(
                        cookieHeader,
                        userId,
                        stored?.deviceData.orEmpty(),
                        stored?.historyDeviceData.orEmpty()
                    )
                    val profile = JSONObject(candidate.connect())
                    if (profile.get("userId").toString() != userId) {
                        throw IOException("Messenger account does not match the active OmegA account")
                    }
                    val threadTypes = profile.optJSONObject("threadTypeCounts")?.toString() ?: "{}"
                    AppDebugLog.record(
                        "INFO", "E2EE",
                        "Messenger local-sync inbox: threads=${profile.optInt("threadCacheCount")}, " +
                            "encrypted=${profile.optInt("encryptedThreadCount")}, " +
                            "olderPages=${profile.optInt("threadSyncPages")}, types=$threadTypes"
                    )
                    val threadSyncError = profile.optString("threadSyncError")
                    if (threadSyncError.isNotBlank()) {
                        AppDebugLog.record("WARN", "E2EE", "Messenger inbox pagination incomplete: ${threadSyncError.take(200)}")
                    }
                    candidate.connectE2EE()
                    // connectE2EE() starts the transport asynchronously. Do not report
                    // success or allow Secure Storage calls until the bridge itself is ready.
                    val readyDeadline = System.currentTimeMillis() + 30_000L
                    var ready = false
                    while (System.currentTimeMillis() < readyDeadline) {
                        if (candidate.isE2EEConnected()) {
                            ready = true
                            break
                        }
                        try { Thread.sleep(250L) } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            throw IOException("Secure messaging connection wait was interrupted")
                        }
                    }
                    if (!ready) throw IOException("Secure messaging did not become ready within 30 seconds")
                    persistState(appContext, userId, candidate)

                    val run = generation.incrementAndGet()
                    synchronized(lock) {
                        bridge = candidate
                        accountId = userId
                        status = "Connected"
                    }
                    startEventLoop(appContext, candidate, userId, run)
                    callback?.invoke(true, "End-to-end encryption connected.")
                } catch (error: Exception) {
                    try { candidate.close() } catch (_: Exception) { }
                    throw error
                }
            } catch (error: Exception) {
                status = "Connection failed"
                AppDebugLog.recordException("ERROR", "E2EE", "Secure messaging connection failed", error)
                callback?.invoke(false, error.message?.take(240)?.ifBlank { "Secure messaging connection failed." }
                    ?: "Secure messaging connection failed.")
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

    private fun currentBridge(userId: String): Bridge =
        synchronized(lock) {
            if (accountId != userId) throw IOException("Secure messaging is not connected for this account")
            bridge?.takeIf { it.isE2EEConnected() }
                ?: throw IOException("Secure messaging is not connected")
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
                    if (type == "deviceDataChanged") {
                        try { persistState(context, userId, current) } catch (_: Exception) { }
                    }
                    if (type == "disconnected") status = "Disconnected"
                    if (type == "reconnected" || type == "ready" || type == "e2eeConnected") status = "Connected"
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

        try { persistState(context, previous.second, previous.first) } catch (_: Exception) { }
        try { previous.first.close() } catch (_: Exception) { }
    }
}
