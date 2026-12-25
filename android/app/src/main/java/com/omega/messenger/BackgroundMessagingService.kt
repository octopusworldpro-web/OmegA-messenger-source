package com.omega.messenger

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.net.ConnectivityManager
import android.net.Network
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class BackgroundMessagingService : Service() {
    companion object {
        const val ACTION_START = "com.omega.messenger.action.BACKGROUND_START"
        const val ACTION_BACKGROUND = "com.omega.messenger.action.APP_BACKGROUND"
        const val ACTION_FOREGROUND = "com.omega.messenger.action.APP_FOREGROUND"
        const val ACTION_REPLY = "com.omega.messenger.action.NOTIFICATION_REPLY"
        const val EXTRA_REPLY_TEXT = "reply_text"
        const val EXTRA_AFTER = "after_event_id"
        private const val CHANNEL_ID = "omega_background_connection"
        private const val MESSAGE_CHANNEL_ID = "omega_background_messages_heads_up"
        private const val SERVICE_NOTIFICATION_ID = 4301
        private const val REPLY_KEY = "omega_reply_text"
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val pollExecutor = Executors.newSingleThreadExecutor()
    private val prefetchExecutor = Executors.newSingleThreadExecutor()
    private val prefetchGeneration = AtomicLong(0)
    private val prefetchInFlight = AtomicBoolean(false)
    private var connectivityManager: ConnectivityManager? = null
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (!sessionReady) ensureRuntimeAndSession()
            else if (!appVisible) {
                pollGeneration.incrementAndGet()
                startPollingIfNeeded()
                startBackgroundPrefetchIfNeeded()
            }
        }
    }
    private val pollGeneration = AtomicLong(0)
    private val sessionRestoreInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val runtimeRestartAttempts = AtomicInteger(0)
    @Volatile private var appVisible = false
    @Volatile private var serviceDestroyed = false
    @Volatile private var sessionReady = false
    @Volatile private var latestEventId = 0L
    @Volatile private var userId = ""
    private val notifiedEvents = LinkedHashSet<String>()
    private val pendingReplies = ConcurrentLinkedQueue<JSONObject>()
    private val threadMetadata = HashMap<String, JSONObject>()
    private var threadMetadataLoadedAt = 0L
    private var e2eeReceiverRegistered = false
    private val notifiedE2EEEvents = LinkedHashSet<String>()
    private val e2eeEventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            handleE2EEEvent(intent?.getStringExtra(E2EEBridgeManager.EXTRA_EVENT_JSON))
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannels()
        BackgroundSyncRecoveryWorker.enqueue(this)
        connectivityManager = getSystemService(ConnectivityManager::class.java)
        try { connectivityManager?.registerDefaultNetworkCallback(networkCallback) }
        catch (error: Exception) {
            AppDebugLog.recordException("WARN", "BACKGROUND", "Network reconnect callback could not be registered", error)
        }
        val e2eeFilter = IntentFilter(E2EEBridgeManager.ACTION_EVENT)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(e2eeEventReceiver, e2eeFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(e2eeEventReceiver, e2eeFilter)
        }
        e2eeReceiverRegistered = true
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                SERVICE_NOTIFICATION_ID,
                serviceNotification("Connecting securely…"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
            )
        } else {
            startForeground(SERVICE_NOTIFICATION_ID, serviceNotification("Connecting securely…"))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_BACKGROUND -> {
                appVisible = false
                latestEventId = maxOf(latestEventId, intent.getLongExtra(EXTRA_AFTER, 0L))
                if (sessionReady) {
                    startPollingIfNeeded()
                    startBackgroundPrefetchIfNeeded()
                } else ensureRuntimeAndSession()
            }
            ACTION_FOREGROUND -> {
                appVisible = true
                prefetchGeneration.incrementAndGet()
                pollGeneration.incrementAndGet()
                if (!sessionReady) ensureRuntimeAndSession()
            }
            ACTION_REPLY -> {
                appVisible = false
                val threadId = intent.getStringExtra(NotificationReplyReceiver.EXTRA_THREAD_ID).orEmpty()
                val replyText = intent.getStringExtra(EXTRA_REPLY_TEXT).orEmpty().trim()
                if (threadId.isNotBlank() && replyText.isNotBlank()) {
                    pendingReplies.add(JSONObject()
                        .put("threadId", threadId)
                        .put("text", replyText)
                        .put("notificationId", intent.getIntExtra(NotificationReplyReceiver.EXTRA_NOTIFICATION_ID, threadId.hashCode())))
                    if (sessionReady) sendPendingReplies() else ensureRuntimeAndSession()
                }
            }
            ACTION_START -> {
                appVisible = true
                prefetchGeneration.incrementAndGet()
                pollGeneration.incrementAndGet()
                ensureRuntimeAndSession()
            }
            null -> {
                appVisible = false
                ensureRuntimeAndSession()
            }
        }
        return START_STICKY
    }

    private fun ensureRuntimeAndSession() {
        if (sessionReady || !sessionRestoreInFlight.compareAndSet(false, true)) return
        NodeRuntime.start(this) { status ->
            if (!status.contains("FCA bridge connected")) {
                val terminalFailure = status.contains("failed", true) ||
                    status.contains("unavailable", true) ||
                    status.contains("exited", true) ||
                    status.contains("did not report ready", true) ||
                    status.contains("storage", true)
                if (terminalFailure) sessionRestoreInFlight.set(false)
                if (status.contains("Node.js runtime exited", true) ||
                    status.contains("Node.js startup failed", true)) {
                    sessionReady = false
                    userId = ""
                    pollGeneration.incrementAndGet()
                    prefetchGeneration.incrementAndGet()
                    val attempt = runtimeRestartAttempts.incrementAndGet().coerceAtMost(5)
                    val retryDelay = (5_000L * (1L shl (attempt - 1))).coerceAtMost(60_000L)
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        if (!sessionReady && !serviceDestroyed) ensureRuntimeAndSession()
                    }, retryDelay)
                }
                return@start
            }
            worker.execute {
                try {
                    val stored = SessionVault.load(this) ?: throw IOException("No saved FCA session")
                    val active = FcaBridgeClient.call("sessionStatus", JSONObject(), 5_000)
                    val result = if (active.optString("userId") == stored.userId) active
                    else FcaBridgeClient.call("login", JSONObject().put("cookie", stored.cookie), 90_000)
                    val streamId = FcaBridgeClient.call("health", JSONObject(), 5_000).optString("eventStreamId")
                    if (streamId.isBlank()) throw IOException("FCA event stream identity is unavailable")
                    val syncState = getSharedPreferences("background_sync_state", Context.MODE_PRIVATE)
                    latestEventId = if (syncState.getString("event_stream_id", "") == streamId) {
                        syncState.getLong("latest_event_id", 0L)
                    } else {
                        syncState.edit().putString("event_stream_id", streamId).putLong("latest_event_id", 0L).apply()
                        0L
                    }
                    val restoredId = result.optString("userId").trim()
                    if (restoredId.isBlank() || restoredId != stored.userId) {
                        throw IOException("Saved Facebook session could not be verified")
                    }
                    val refreshed = result.optString("cookie").trim()
                    if (refreshed.isNotBlank() && refreshed != stored.cookie) {
                        SessionVault.save(this, refreshed, restoredId)
                    }
                    userId = restoredId
                    sessionReady = true
                    runtimeRestartAttempts.set(0)
                    startE2EEBridge(StoredFcaSession(refreshed.ifBlank { stored.cookie }, restoredId))
                    updateServiceNotification("Connected • waiting for messages")
                    sendPendingReplies()
                    startPollingIfNeeded()
                    startBackgroundPrefetchIfNeeded()
                } catch (error: Exception) {
                    updateServiceNotification("Reconnect needed • open OmegA Messenger")
                    AppDebugLog.recordException("ERROR", "BACKGROUND", "Background session restore failed", error)
                    android.util.Log.w("OmegaBackground", "Background session restore failed", error)
                } finally {
                    sessionRestoreInFlight.set(false)
                }
            }
        }
    }

    private fun invalidateSession(reason: String) {
        if (!sessionReady && userId.isBlank()) return
        sessionReady = false
        userId = ""
        pollGeneration.incrementAndGet()
        try { E2EEBridgeManager.stop(this) } catch (_: Exception) { }
        pendingReplies.clear()
        worker.execute {
            try { FcaBridgeClient.call("logout") } catch (_: Exception) { }
            try { SessionVault.clear(this) } catch (_: Exception) { }
            android.util.Log.w("OmegaBackground", "Facebook session invalidated: $reason")
            stopForeground(true)
            stopSelf()
        }
    }

    private fun startPollingIfNeeded() {
        if (appVisible || !sessionReady) return
        val generation = pollGeneration.incrementAndGet()
        pollExecutor.execute {
            var consecutiveFailures = 0
            while (pollGeneration.get() == generation && !appVisible) {
                try {
                    val response = FcaBridgeClient.call(
                        "events",
                        JSONObject().put("after", latestEventId),
                        25_000
                    )
                    if (response.optBoolean("_pollSkipped")) {
                        Thread.sleep(1_000)
                        continue
                    }
                    consecutiveFailures = 0
                    val responseLatestId = maxOf(latestEventId, response.optLong("latestId", latestEventId))
                    val items = response.optJSONArray("events") ?: JSONArray()
                    if (items.length() > 0) {
                        NotificationMuteSync.refresh(
                            this@BackgroundMessagingService,
                            userId,
                            NotificationMuteSync.threadIds(items)
                        )
                        for (index in 0 until items.length()) {
                            val event = items.optJSONObject(index)?.optJSONObject("event") ?: continue
                            if (event.optString("type") == "session_invalid") {
                                invalidateSession(event.optString("reason").ifBlank { "Facebook session expired or requires verification." })
                                return@execute
                            }
                            persistIncomingMessage(event, items.optJSONObject(index) ?: JSONObject())
                            if (!UnsendMessageCache.isUnsendEvent(event)) continue
                            val threadId = UnsendMessageCache.threadId(event)
                            if (threadId.isNotBlank()) {
                                try { UnsendMessageCache.persist(this@BackgroundMessagingService, userId, threadId, event) }
                                catch (error: Exception) {
                                    AppDebugLog.recordException("WARN", "BACKGROUND", "Unsend cache update failed", error)
                                    android.util.Log.w("OmegaBackground", "Unsend cache update failed", error)
                                }
                            }
                        }
                        if (!appVisible) showIncomingNotifications(items)
                    }
                    // Advance only after the complete batch is persisted/handled. Stream epochs
                    // prevent stale IDs from skipping events after the Node bridge restarts.
                    latestEventId = responseLatestId
                    getSharedPreferences("background_sync_state", Context.MODE_PRIVATE)
                        .edit().putLong("latest_event_id", latestEventId).apply()
                } catch (error: Exception) {
                    if (pollGeneration.get() == generation && !appVisible) {
                        AppDebugLog.recordException("WARN", "BACKGROUND", "Message event poll failed", error)
                        android.util.Log.w("OmegaBackground", "Message event poll failed", error)
                        consecutiveFailures = (consecutiveFailures + 1).coerceAtMost(6)
                        val retryDelay = (1_500L * (1L shl (consecutiveFailures - 1))).coerceAtMost(60_000L)
                        try { Thread.sleep(retryDelay) } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return@execute
                        }
                    }
                }
            }
        }
    }

    private fun startE2EEBridge(stored: StoredFcaSession) {
        try {
            val cookieHeader = FacebookCookieUtils.buildE2EECookieHeader(stored.cookie, stored.userId)
            E2EEBridgeManager.start(this, cookieHeader, stored.userId) { ok, message ->
                AppDebugLog.record(
                    if (ok) "INFO" else "WARN",
                    "E2EE",
                    if (ok) "Background encrypted transport connected"
                    else "Background encrypted transport unavailable: " + message.take(160)
                )
            }
        } catch (error: Exception) {
            AppDebugLog.recordException("WARN", "E2EE", "Background encrypted transport startup failed", error)
        }
    }

    private fun handleE2EEEvent(raw: String?) {
        if (raw.isNullOrBlank()) return
        val envelope = try { JSONObject(raw) } catch (_: Exception) { return }
        if (envelope.optString("type") != "e2eeMessage") return
        val data = envelope.optJSONObject("data") ?: return
        val threadId = data.optString("threadId").trim()
        val messageId = data.optString("id").trim()
        val senderId = data.optString("senderId").ifBlank {
            data.optString("senderJid").substringBefore("@").takeIf { value ->
                value.isNotBlank() && value.all { it.isDigit() }
            }.orEmpty()
        }
        if (threadId.isBlank() || messageId.isBlank() || senderId.isBlank()) return

        // Persist decrypted content first, regardless of whether the UI is visible.
        worker.execute {
            val activeUser = userId
            if (!sessionReady || activeUser.isBlank()) return@execute
            val cachedThread = findCachedThread(threadId)
            val participants = cachedThread?.optJSONArray("participants") ?: JSONArray()
            val sender = (0 until participants.length()).asSequence().mapNotNull { participants.optJSONObject(it) }
                .firstOrNull { member -> member.optString("userID").ifBlank { member.optString("id") }.ifBlank { member.optString("userId") } == senderId }
            val senderName = if (senderId == activeUser) "You" else sender?.optString("name")?.takeIf { it.isNotBlank() && it != "null" } ?: "Facebook user"
            val senderPhoto = sender?.let { member ->
                listOf("profilePicture", "thumbSrc", "profileUrl", "avatarUrl", "imageSrc", "photoUrl")
                    .asSequence().map { member.optString(it).trim() }
                    .firstOrNull { it.startsWith("https://", true) || it.startsWith("http://", true) }
            }.orEmpty()
            val attachments = data.optJSONArray("attachments") ?: JSONArray()
            val cachedMessage = JSONObject().put("messageID", messageId).put("threadID", threadId)
                .put("senderID", senderId).put("senderName", senderName).put("senderPhoto", senderPhoto)
                .put("senderJid", data.optString("senderJid")).put("chatJid", data.optString("chatJid"))
                .put("body", data.optString("text")).put("timestamp", data.optLong("timestampMs", System.currentTimeMillis()))
                .put("type", "message").put("isE2EE", true)
            if (attachments.length() > 0) cachedMessage.put("attachments", attachments)
            data.optJSONArray("mentions")?.let { cachedMessage.put("mentions", it) }
            data.optJSONObject("replyTo")?.let { cachedMessage.put("replyTo", it) }
            try { MessageCache.upsert(this, activeUser, threadId, cachedMessage) }
            catch (error: Exception) { AppDebugLog.recordException("WARN", "E2EE", "Background encrypted message cache upsert failed", error) }
            if (appVisible || senderId == activeUser) return@execute
            NotificationMuteSync.refresh(this, activeUser, listOf(threadId))
            val mentioned = NotificationPolicy.isMentioned(data, activeUser)
            if (!NotificationPolicy.shouldNotify(isThreadMuted(threadId, cachedThread), mentioned)) {
                AppDebugLog.record("INFO", "NOTIFICATIONS", "Suppressed muted encrypted message without a matching mention")
                return@execute
            }
            if (!notifiedE2EEEvents.add(messageId)) return@execute
            while (notifiedE2EEEvents.size > 300) notifiedE2EEEvents.remove(notifiedE2EEEvents.first())
            val canPost = Build.VERSION.SDK_INT < 33 ||
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            if (!canPost) return@execute
            val threadName = cachedThread?.optString("name")?.takeIf { it.isNotBlank() && it != "null" }
                ?: "Encrypted conversation"
            val notificationAttachments = data.optJSONArray("attachments")
            val body = data.optString("text").takeIf { it.isNotBlank() }
                ?: if (notificationAttachments != null && notificationAttachments.length() > 0) "Encrypted attachment" else "New encrypted message"
            val notificationId = messageId.hashCode()
            val openIntent = PendingIntent.getActivity(
                this, notificationId, Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = Notification.Builder(this, MESSAGE_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.sym_action_chat)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setPriority(Notification.PRIORITY_HIGH)
                .setContentTitle(threadName)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setContentIntent(openIntent)
                .setAutoCancel(true)
                .build()
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(notificationId, notification)
        }
    }

    private fun sendPendingReplies() {
        worker.execute {
            while (true) {
                val reply = pendingReplies.poll() ?: break
                try {
                    FcaBridgeClient.call(
                        "send",
                        JSONObject()
                            .put("threadId", reply.getString("threadId"))
                            .put("body", reply.getString("text"))
                            .put("userInitiated", true),
                        60_000
                    )
                    val notificationId = reply.optInt("notificationId")
                    (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(notificationId)
                } catch (error: Exception) {
                    AppDebugLog.recordException("ERROR", "BACKGROUND", "Notification reply failed", error)
                    android.util.Log.e("OmegaBackground", "Notification reply failed", error)
                }
            }
        }
    }

    private fun findCachedThread(threadId: String): JSONObject? {
        val now = System.currentTimeMillis()
        if (now - threadMetadataLoadedAt > 60_000L) {
            threadMetadata.clear()
            for (folder in listOf("INBOX", "ARCHIVED", "PENDING", "OTHER")) {
                val rows = ThreadCache.load(this, userId, folder) ?: continue
                for (index in 0 until rows.length()) {
                    val thread = rows.optJSONObject(index) ?: continue
                    val id = thread.optString("threadID").ifBlank { thread.optString("threadId") }
                    if (id.isNotBlank()) threadMetadata[id] = thread
                }
            }
            threadMetadataLoadedAt = now
        }
        return threadMetadata[threadId]
    }

    private fun isThreadMuted(threadId: String, thread: JSONObject?): Boolean =
        NotificationMuteSync.isMuted(this, userId, threadId, thread)

    private fun eventThreadId(event: JSONObject, item: JSONObject): String {
        val nested = event.optJSONObject("message")
        val logData = event.optJSONObject("logMessageData")
        val threadKey = logData?.optJSONObject("threadKey")
            ?: event.optJSONObject("threadKey")
            ?: nested?.optJSONObject("threadKey")
        val candidates = listOf(
            event.optString("threadID"),
            event.optString("threadId"),
            nested?.optString("threadID").orEmpty(),
            nested?.optString("threadId").orEmpty(),
            logData?.optString("threadID").orEmpty(),
            logData?.optString("threadId").orEmpty(),
            threadKey?.optString("threadFbId").orEmpty(),
            threadKey?.optString("otherUserFbId").orEmpty(),
            item.optString("threadID"),
            item.optString("threadId")
        )
        return candidates.firstOrNull { it.isNotBlank() && it != "null" }?.trim().orEmpty()
    }

    /**
     * Run history prefetch independently from the event long-poll. Each cycle
     * paginates cached folders, then advances a fair cursor through conversations.
     */
    private fun startBackgroundPrefetchIfNeeded() {
        if (appVisible || !sessionReady || !prefetchInFlight.compareAndSet(false, true)) return
        val generation = prefetchGeneration.incrementAndGet()
        prefetchExecutor.execute {
            try {
                while (generation == prefetchGeneration.get() && sessionReady && !appVisible) {
                    try { prefetchBackgroundCycle() }
                    catch (error: Exception) {
                        AppDebugLog.recordException("WARN", "BACKGROUND_SYNC", "Background history sync cycle failed", error)
                        android.util.Log.w("OmegaBackground", "Background history sync cycle failed", error)
                    }
                    try { Thread.sleep(60_000L) } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            } finally {
                prefetchInFlight.set(false)
                if (sessionReady && !appVisible && generation != prefetchGeneration.get()) {
                    startBackgroundPrefetchIfNeeded()
                }
            }
        }
    }

    private fun recordPrefetchFailure(prefs: android.content.SharedPreferences, key: String) {
        val attemptsKey = key + "_attempts"
        val retryAtKey = key + "_retry_at"
        val attempts = (prefs.getInt(attemptsKey, 0) + 1).coerceAtMost(10)
        val delay = (30_000L * (1L shl (attempts - 1))).coerceAtMost(30 * 60_000L)
        prefs.edit().putInt(attemptsKey, attempts).putLong(retryAtKey, System.currentTimeMillis() + delay).apply()
    }

    private fun clearPrefetchFailure(prefs: android.content.SharedPreferences, key: String) {
        prefs.edit().remove(key + "_attempts").remove(key + "_retry_at").apply()
    }
    private fun prefetchBackgroundCycle() {
        val activeUser = userId
        if (activeUser.isBlank() || !sessionReady || appVisible) return
        val powerManager = getSystemService(android.os.PowerManager::class.java)
        if (powerManager?.isPowerSaveMode == true) return
        val batteryIntent = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val batteryLevel = batteryIntent?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val batteryScale = batteryIntent?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1) ?: -1
        val batteryStatus = batteryIntent?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = batteryStatus == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
            batteryStatus == android.os.BatteryManager.BATTERY_STATUS_FULL
        if (!charging && batteryLevel >= 0 && batteryScale > 0 && batteryLevel * 100 / batteryScale < 15) return
        val activeNetwork = connectivityManager?.activeNetwork
        val capabilities = activeNetwork?.let { connectivityManager?.getNetworkCapabilities(it) }
        if (capabilities?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) != true) return
        val metered = connectivityManager?.isActiveNetworkMetered ?: true
        val folders = listOf("INBOX", "ARCHIVED", "PENDING", "OTHER")
        for (folder in folders) {
            if (!sessionReady || appVisible || activeUser != userId) return
            try { prefetchThreadFolder(activeUser, folder) }
            catch (error: Exception) {
                AppDebugLog.recordException("WARN", "BACKGROUND_SYNC", "Conversation folder prefetch failed ($folder)", error)
            }
        }

        val unique = linkedMapOf<String, JSONObject>()
        for (folder in folders) {
            val rows = ThreadCache.load(this, activeUser, folder) ?: continue
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                val id = row.optString("threadID").ifBlank { row.optString("threadId") }.ifBlank { row.optString("id") }
                if (id.isNotBlank() && id != "null") unique[id] = row
            }
        }
        val threads = unique.values.toList()
        if (threads.isEmpty()) return
        val prefs = getSharedPreferences("omega_background_history_sync", Context.MODE_PRIVATE)
        val start = prefs.getInt("history_round_robin", 0).coerceAtLeast(0) % threads.size
        val batchSize = minOf(if (metered) 2 else 5, threads.size)
        var processed = 0
        for (offset in 0 until batchSize) {
            if (!sessionReady || appVisible || activeUser != userId) return
            val row = threads[(start + offset) % threads.size]
            val threadId = row.optString("threadID").ifBlank { row.optString("threadId") }.ifBlank { row.optString("id") }
            if (threadId.isBlank()) continue
            val threadType = row.optInt("threadType", row.optInt("thread_type", row.optInt("type", 0)))
            if (row.optBoolean("isE2EE", false) || E2EEBridgeManager.isE2EEThreadType(threadType)) continue
            val completeKey = "history_complete_" + threadId.hashCode() + "_" + threadId.take(24)
            if (prefs.getBoolean(completeKey, false)) continue
            val retryKey = "history_retry_" + threadId.hashCode() + "_" + threadId.take(24)
            if (prefs.getLong(retryKey + "_retry_at", 0L) > System.currentTimeMillis()) continue
            try {
                val cached = MessageCache.load(this, activeUser, threadId) ?: JSONArray()
                val oldest = (0 until cached.length()).mapNotNull { cached.optJSONObject(it) }
                    .mapNotNull { message ->
                        message.optString("timestamp").toLongOrNull()
                            ?: message.optString("timestampMs").toLongOrNull()
                    }.filter { it > 0L }.minOrNull()
                val args = JSONObject().put("threadId", threadId).put("limit", 30)
                if (oldest != null) args.put("before", oldest)
                val result = FcaBridgeClient.call("messages", args, 75_000)
                val page = result.optJSONArray("messages") ?: JSONArray()
                if (page.length() == 0) {
                    prefs.edit().putBoolean(completeKey, true).apply()
                } else {
                    MessageCache.mergeAndSave(this, activeUser, threadId, page)
                    if (page.length() < 30) prefs.edit().putBoolean(completeKey, true).apply()
                    processed++
                }
                clearPrefetchFailure(prefs, retryKey)
            } catch (error: Exception) {
                recordPrefetchFailure(prefs, retryKey)
                AppDebugLog.recordException("WARN", "BACKGROUND_SYNC", "Conversation history prefetch failed", error)
            }
            try { Thread.sleep(350L) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
        prefs.edit().putInt("history_round_robin", (start + batchSize) % threads.size).apply()
        AppDebugLog.record("INFO", "BACKGROUND_SYNC",
            "Background history batch processed=$processed, conversations=${threads.size}, pageSize=30")
    }

    private fun prefetchThreadFolder(activeUser: String, folder: String) {
        val prefs = getSharedPreferences("omega_background_history_sync", Context.MODE_PRIVATE)
        val cursorKey = "folder_cursor_$folder"
        val completeKey = "folder_complete_$folder"
        val topRefreshKey = "folder_top_refresh_$folder"
        val now = System.currentTimeMillis()
        val completed = prefs.getBoolean(completeKey, false)
        if (completed && now - prefs.getLong(topRefreshKey, 0L) < 300_000L) return
        val cursor = if (completed) 0L else prefs.getLong(cursorKey, 0L)
        val args = JSONObject().put("limit", 24).put("folder", folder)
        if (cursor > 0L) args.put("before", cursor)
        val retryKey = "folder_retry_" + folder
        if (prefs.getLong(retryKey + "_retry_at", 0L) > now) return
        val result = try {
            FcaBridgeClient.call("threads", args, 75_000).also { clearPrefetchFailure(prefs, retryKey) }
        } catch (error: Exception) {
            recordPrefetchFailure(prefs, retryKey)
            throw error
        }
        val fetched = result.optJSONArray("threads") ?: JSONArray()
        val existing = ThreadCache.load(this, activeUser, folder) ?: JSONArray()
        val byId = linkedMapOf<String, JSONObject>()
        for (source in listOf(existing, fetched)) {
            for (index in 0 until source.length()) {
                val row = source.optJSONObject(index) ?: continue
                val id = row.optString("threadID").ifBlank { row.optString("threadId") }.ifBlank { row.optString("id") }
                if (id.isNotBlank() && id != "null") byId[id] = JSONObject(row.toString())
            }
        }
        if (byId.isNotEmpty()) ThreadCache.save(this, activeUser, folder, JSONArray().apply {
            byId.values.sortedByDescending { maxOf(it.optLong("lastMessageTimestamp", 0L), it.optLong("timestamp", 0L)) }
                .forEach { put(it) }
        })
        if (completed) {
            prefs.edit().putLong(topRefreshKey, now).apply()
            return
        }
        val nextCursor = result.optLong("nextCursor").takeIf { it > 0L }
            ?: (fetched.length() - 1 downTo 0).asSequence().mapNotNull { index ->
                val row = fetched.optJSONObject(index) ?: return@mapNotNull null
                listOf("timestamp", "lastMessageTimestamp", "lastMessageTime", "updatedTime", "lastActivityTimestampMs")
                    .asSequence().mapNotNull { row.optString(it).toLongOrNull() }.firstOrNull { it > 0L }
            }.firstOrNull()
        val hasMore = result.optBoolean("hasMore", fetched.length() >= 24)
        if (hasMore && nextCursor != null && nextCursor != cursor && fetched.length() > 0) {
            prefs.edit().putLong(cursorKey, nextCursor).apply()
        } else {
            prefs.edit().putBoolean(completeKey, true).putLong(topRefreshKey, now).remove(cursorKey).apply()
        }
    }

    /** Persist normalized FCA messages while the conversation UI is not running. */
    private fun persistIncomingMessage(event: JSONObject, item: JSONObject) {
        val eventType = event.optString("type").lowercase()
        val nested = event.optJSONObject("message")
        if (eventType != "message" && eventType != "message_reply" &&
            !(eventType == "event" && (event.has("messageID") || nested != null))) return
        val logData = event.optJSONObject("logMessageData")
        val metadata = nested?.optJSONObject("messageMetadata") ?: nested?.optJSONObject("message_metadata")
            ?: event.optJSONObject("messageMetadata") ?: event.optJSONObject("message_metadata")
        val threadKey = metadata?.optJSONObject("threadKey") ?: metadata?.optJSONObject("thread_key")
        val threadId = eventThreadId(event, item).ifBlank {
            threadKey?.optString("threadFbId").orEmpty().ifBlank { threadKey?.optString("otherUserFbId").orEmpty() }
        }
        val messageId = event.optString("messageID").ifBlank { event.optString("messageId") }
            .ifBlank { nested?.optString("messageID").orEmpty().ifBlank { nested?.optString("messageId").orEmpty() } }
            .ifBlank { logData?.optString("messageId").orEmpty() }
        val senderId = event.optString("senderID").ifBlank { event.optString("senderId") }
            .ifBlank { nested?.optString("senderID").orEmpty().ifBlank { nested?.optString("senderId").orEmpty() } }
            .ifBlank { metadata?.optString("actorFbId").orEmpty().ifBlank { logData?.optString("actorFbId").orEmpty() } }
        if (threadId.isBlank() || messageId.isBlank() || senderId.isBlank()) return
        val body = event.optString("body").ifBlank { event.optString("text") }.ifBlank { event.optString("snippet") }
            .ifBlank { nested?.optString("body").orEmpty().ifBlank { nested?.optString("text").orEmpty() } }
            .ifBlank { nested?.optString("snippet").orEmpty() }
        val attachments = event.optJSONArray("attachments") ?: nested?.optJSONArray("attachments") ?: JSONArray()
        if (body.isBlank() && attachments.length() == 0) return
        val timestamp = event.optString("timestamp").ifBlank { event.optString("timestampMs") }
            .ifBlank { nested?.optString("timestamp").orEmpty().ifBlank { nested?.optString("timestampMs").orEmpty() } }
            .ifBlank { System.currentTimeMillis().toString() }
        val message = JSONObject().put("messageID", messageId).put("threadID", threadId).put("senderID", senderId)
            .put("senderName", event.optString("senderName").ifBlank { nested?.optString("senderName").orEmpty() })
            .put("senderPhoto", event.optString("senderPhoto").ifBlank { nested?.optString("senderPhoto").orEmpty() })
            .put("body", body).put("timestamp", timestamp).put("type", "message")
        if (attachments.length() > 0) message.put("attachments", attachments)
        val reply = event.optJSONObject("messageReply") ?: event.optJSONObject("message_reply")
            ?: nested?.optJSONObject("messageReply") ?: nested?.optJSONObject("message_reply")
        if (reply != null) message.put("messageReply", reply)
        try { MessageCache.upsert(this, userId, threadId, message) }
        catch (error: Exception) { AppDebugLog.recordException("WARN", "BACKGROUND", "Incoming message cache upsert failed", error) }
    }

    private fun showIncomingNotifications(items: JSONArray) {
        val canPostNotifications = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            val event = item.optJSONObject("event") ?: continue
            val eventType = event.optString("type").lowercase()
            if (eventType != "message" && eventType != "message_reply") continue
            val senderId = event.optString("senderID").ifBlank { event.optString("senderId") }
            if (senderId.isNotBlank() && senderId == userId) continue
            val notificationKey = NotificationPolicy.eventKey(event, item)
            if (!notifiedEvents.add(notificationKey)) continue
            while (notifiedEvents.size > 300) notifiedEvents.remove(notifiedEvents.first())
            val threadId = eventThreadId(event, item)
            if (threadId.isBlank()) {
                AppDebugLog.record("WARN", "NOTIFICATIONS",
                    "Incoming message notification skipped because no conversation ID was present")
                continue
            }
            val cachedThread = findCachedThread(threadId)
            val mentioned = NotificationPolicy.isMentioned(event, userId) ||
                NotificationPolicy.isMentioned(item, userId)
            if (!NotificationPolicy.shouldNotify(isThreadMuted(threadId, cachedThread), mentioned)) {
                AppDebugLog.record("INFO", "NOTIFICATIONS", "Suppressed muted message without a matching mention")
                continue
            }
            val notificationId = notificationKey.hashCode()
            val participants = cachedThread?.optJSONArray("participants") ?: JSONArray()
            var cachedSenderName: String? = null
            val participantNames = mutableListOf<String>()
            for (memberIndex in 0 until participants.length()) {
                val member = participants.optJSONObject(memberIndex) ?: continue
                val memberId = member.optString("userID").ifBlank { member.optString("id") }.ifBlank { member.optString("userId") }
                val memberName = member.optString("name").takeIf { it.isNotBlank() && it != "null" }
                if (memberId == senderId) cachedSenderName = memberName
                if (memberId != userId && memberName != null) participantNames.add(memberName)
            }
            val sender = event.optString("senderName").takeIf { it.isNotBlank() && it != "null" } ?: cachedSenderName
            val threadName = event.optString("threadName").takeIf { it.isNotBlank() && it != "null" }
                ?: event.optString("threadTitle").takeIf { it.isNotBlank() && it != "null" }
                ?: cachedThread?.optString("name")?.takeIf { it.isNotBlank() && it != "null" }
                ?: participantNames.take(3).joinToString(", ").ifBlank { "Messenger" }
            val nested = event.optJSONObject("message")
            val attachments = event.optJSONArray("attachments") ?: nested?.optJSONArray("attachments")
            val body = event.optString("body").takeIf { it.isNotBlank() && it != "null" }
                ?: event.optString("text").takeIf { it.isNotBlank() && it != "null" }
                ?: nested?.optString("body")?.takeIf { it.isNotBlank() && it != "null" }
                ?: nested?.optString("text")?.takeIf { it.isNotBlank() && it != "null" }
                ?: if (attachments != null && attachments.length() > 0) "📎 Attachment" else "New message"
            val preview = if (!sender.isNullOrBlank()) "$sender: $body" else body

            // Chat Heads are independently user-controlled and must not depend on
            // Android's POST_NOTIFICATIONS permission being granted.
            showChatHeadForIncomingMessage(
                threadId,
                threadName,
                event.optString("threadImage").ifBlank {
                    event.optString("imageSrc").ifBlank {
                        cachedThread?.optString("imageSrc").orEmpty()
                    }
                }
            )

            if (!canPostNotifications) continue
            val openIntent = PendingIntent.getActivity(
                this, notificationId, Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val replyIntent = Intent(this, NotificationReplyReceiver::class.java)
                .putExtra(NotificationReplyReceiver.EXTRA_THREAD_ID, threadId)
                .putExtra(NotificationReplyReceiver.EXTRA_NOTIFICATION_ID, notificationId)
            val replyPending = PendingIntent.getBroadcast(
                this, notificationId, replyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            val remoteInput = RemoteInput.Builder(REPLY_KEY).setLabel("Write a reply").build()
            val replyAction = Notification.Action.Builder(
                android.R.drawable.ic_menu_send, "Reply", replyPending
            ).addRemoteInput(remoteInput).build()
            val builder = Notification.Builder(this, MESSAGE_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.sym_action_chat)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setPriority(Notification.PRIORITY_HIGH)
                .setContentTitle(threadName)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentText(preview)
                .setStyle(Notification.BigTextStyle().bigText(preview))
                .setContentIntent(openIntent)
                .setAutoCancel(true)
                .addAction(replyAction)
            manager.notify(notificationId, builder.build())
        }
    }

    private fun showChatHeadForIncomingMessage(threadId: String, threadName: String, avatarUrl: String) {
        val prefs = ExternalPreferences.get(this, "omega_chat_heads")
        if (!prefs.getBoolean("enabled", false)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !android.provider.Settings.canDrawOverlays(this)) {
            android.util.Log.w("OmegaBackground", "Chat Heads enabled but overlay permission is unavailable")
            return
        }
        if (threadId.isBlank()) return
        try {
            val intent = Intent(this, ChatHeadService::class.java)
                .setAction(ChatHeadService.ACTION_SHOW)
                .putExtra(ChatHeadService.EXTRA_THREAD_ID, threadId)
                .putExtra(ChatHeadService.EXTRA_THREAD_NAME, threadName)
                .putExtra(ChatHeadService.EXTRA_AVATAR_URL, avatarUrl)
            startService(intent)
        } catch (error: Exception) {
            android.util.Log.w("OmegaBackground", "Could not show incoming-message Chat Head", error)
        }
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(
            CHANNEL_ID, "Background message connection", NotificationManager.IMPORTANCE_LOW
        ).apply { description = "Keeps OmegA Messenger connected for incoming messages." })
        manager.createNotificationChannel(NotificationChannel(
            MESSAGE_CHANNEL_ID, "Message pop-up alerts", NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Shows incoming messages as heads-up pop-up alerts."
            enableVibration(true)
        })
    }

    private fun serviceNotification(status: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder.setSmallIcon(android.R.drawable.sym_action_chat)
            .setContentTitle("OmegA Messenger")
            .setContentText(status)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateServiceNotification(status: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(SERVICE_NOTIFICATION_ID, serviceNotification(status))
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        pollGeneration.incrementAndGet()
        prefetchGeneration.incrementAndGet()
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (Build.VERSION.SDK_INT >= 26) {
            val paused = Notification.Builder(this, MESSAGE_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.sym_action_chat)
                .setContentTitle("OmegA Messenger")
                .setContentText("Background connection paused by Android. Open the app to reconnect.")
                .setAutoCancel(true)
                .build()
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(4302, paused)
        }
        stopSelf(startId)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        AppDebugLog.record("INFO", "BACKGROUND", "App task removed; preserving the started background connection")
        if (sessionReady) {
            startPollingIfNeeded()
            startBackgroundPrefetchIfNeeded()
        } else ensureRuntimeAndSession()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        serviceDestroyed = true
        pollGeneration.incrementAndGet()
        prefetchGeneration.incrementAndGet()
        try { connectivityManager?.unregisterNetworkCallback(networkCallback) } catch (_: Exception) { }
        connectivityManager = null
        if (e2eeReceiverRegistered) {
            try { unregisterReceiver(e2eeEventReceiver) } catch (_: Exception) { }
            e2eeReceiverRegistered = false
        }
        worker.shutdownNow()
        pollExecutor.shutdownNow()
        prefetchExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
