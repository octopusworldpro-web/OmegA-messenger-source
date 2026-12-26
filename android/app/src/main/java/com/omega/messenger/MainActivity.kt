package com.omega.messenger

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.lang.ref.WeakReference
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.MediaStore
import android.provider.Settings
import android.text.Editable
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.StrikethroughSpan
import android.text.style.TypefaceSpan
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

open class MainActivity : Activity() {
    private var ink = Color.rgb(245, 245, 245)
    private var muted = Color.rgb(170, 170, 175)
    private var blue = Color.rgb(0, 132, 255)
    private var page = Color.rgb(9, 13, 23)
    private var surface = Color.rgb(24, 31, 46)
    private var separator = Color.rgb(39, 49, 68)
    private var themeMode = "DARK"
    private val io = Executors.newSingleThreadExecutor()
    // Keep slow inbox/thread requests away from the queue used by active message work.
    private val threadIo = Executors.newSingleThreadExecutor()
    private val eventIo = Executors.newSingleThreadExecutor()
    private val progressIo = Executors.newSingleThreadExecutor()
    // Profile lookups must not block inbox/network work or local message-cache reads.
    private val profileIo = Executors.newSingleThreadExecutor()
    private val profileLookupLock = Any()
    private val profileLookupRetryAfter = mutableMapOf<String, Long>()
    private val profileLookupInFlight = mutableSetOf<String>()
    private val imageIo = Executors.newFixedThreadPool(3)
    private val handler = Handler(Looper.getMainLooper())
    private val pollInFlight = AtomicBoolean(false)
    private val threadRefreshInFlight = AtomicBoolean(false)
    private val threadRefreshCallbacks = mutableListOf<() -> Unit>()
    private var threadNextCursor: Long? = null
    private var threadHasMore = false
    private var threadLoadMoreInFlight = false
    private var threadListGeneration = 0
    private val sessionRestoreStarted = AtomicBoolean(false)
    private var sessionRestoreRetryTask: Runnable? = null
    private var e2eeRestorePromptedForUser = ""
    private var stableExpiryTask: Runnable? = null
    private var stableMonitorTask: Runnable? = null
    private var betaExpiryTask: Runnable? = null
    private var betaMonitorTask: Runnable? = null

    private lateinit var root: LinearLayout
    private lateinit var runtimeStatus: TextView
    private var sessionUserId = ""
    private var e2eeReceiverRegistered = false
    private val e2eeEventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            handleE2EEEvent(intent?.getStringExtra(E2EEBridgeManager.EXTRA_EVENT_JSON))
        }
    }
    private var selectedThreadId = ""
    private var selectedThreadName = ""
    private var selectedThreadIsNewConversation = false
    private var conversationStatusLabel: TextView? = null
    private var conversationPresenceDot: View? = null
    private data class PresenceSnapshot(val statusCode: Int?, val lastActiveAt: Long)
    private val presenceByUserId = mutableMapOf<String, PresenceSnapshot>()
    private val readReceiptTimestampsByThread = mutableMapOf<String, MutableMap<String, Long>>()
    private var latestEventId = 0L
    private var foreground = true
    private var polling = false
    private var threadItems = JSONArray()
    private var threadVisibleLimit = 0
    private var threadLoadError: String? = null
    private val notificationEvents = mutableListOf<JSONObject>()
    private val foregroundNotifiedEvents = LinkedHashSet<String>()
    private var threadListContainer: LinearLayout? = null
    private var threadListScroll: ScrollView? = null
    private var threadRefreshIndicator: View? = null
    private var threadRefreshQueued = false
    private val presenceRenderTask = Runnable {
        if (currentScreen == "chats") renderThreadRows()
    }
    private var messageListContainer: LinearLayout? = null
    private var messageScroll: ScrollView? = null
    private var oldestMessagesButton: Button? = null
    private var searchQuery = ""
    private var remoteSearchResults: JSONArray? = null
    private var searchRequestId = 0
    private var searchRunnable: Runnable? = null
    private var currentFolder = "INBOX"
    private var currentMessages = JSONArray()
    // Keep recently opened conversations immediately available in memory so reopening
    // a chat never flashes a loading screen while the encrypted disk snapshot is read.
    private val messageMemoryCache = ConversationMemoryCache(maxEntries = 6, maxBytes = 12L * 1024L * 1024L)
    private val e2eeHistoryRequests = mutableSetOf<String>()
    private val replyResolutionWarnings = mutableSetOf<String>()
    private val replyFetchAttempts = mutableSetOf<String>()
    private val replyFetchRetryAfter = mutableMapOf<String, Long>()
    private var lastEventDrivenInboxRefreshAt = 0L
    private var eventDrivenInboxRefreshScheduled = false
    private val eventDrivenInboxRefreshTask = object : Runnable {
        override fun run() {
            eventDrivenInboxRefreshScheduled = false
            if (!polling || currentScreen == "conversation" || sessionUserId.isBlank()) return
            if (threadRefreshInFlight.get()) {
                scheduleEventDrivenInboxRefresh(3_000L)
                return
            }
            lastEventDrivenInboxRefreshAt = System.currentTimeMillis()
            refreshThreads()
        }
    }
    private val conversationScrollPositions = mutableMapOf<String, Int>()
    // Retain the inbox view tree while a conversation is open for instant Back navigation.
    private var cachedChatsScreenChildren: List<View>? = null
    // Large cached histories are rendered in bounded chunks; the full encrypted cache is retained.
    private val messageRenderStartIndices = mutableMapOf<String, Int>()
    // Grow the rendered window as older pages are prepended so the newest messages remain visible.
    private val messageRenderWindowSizes = mutableMapOf<String, Int>()
    private val messageRenderWindowSize = 40
    private var messageRefreshRequestId = 0
    private var messageRefreshInFlightThreadId = ""
    private var messageRefreshQueuedThreadId = ""
    // Facebook 1675004 is an account/session history throttle. Keep retries out
    // of the event-driven refresh queue instead of hammering the same endpoint.
    private var facebookHistoryRateLimitUntilElapsedMs = 0L
    private var facebookHistoryRateLimitBackoffMs = 60_000L
    private var olderHistoryRetryThreadId = ""
    private var olderHistoryRetryRunnable: Runnable? = null
    private val messageRefreshCallbacks = mutableListOf<() -> Unit>()
    private var lastConversationRefreshAt = 0L
    private var conversationRefreshInProgress = false
    private var loadingOlderMessages = false
    private var jumpingToOldestLoadedMessages = false
    private var hasMoreMessages = true
    private val selectedMessageIds = linkedSetOf<String>()
    private var selectionMode = false
    private var selectionBar: LinearLayout? = null
    private var pendingAttachment: Uri? = null
    private var pendingAttachmentName = ""
    private var sendOriginalImage = false
    private var attachmentPreviewRow: LinearLayout? = null
    private var composer: EditText? = null
    private var sendButton: Button? = null
    private var sendStatus: TextView? = null
    private var pendingProgressLabel: TextView? = null
    private var pendingUploadProgressBar: ProgressBar? = null
    private var uploadProgressTask: Runnable? = null
    private var sendInFlight = false
    private var pendingSendView: View? = null
    @Volatile private var uploadCancelRequested = false
    // LruCache's default sizeOf() counts every bitmap as one item. Measure real KB instead,
    // otherwise the calculated memory budget accidentally permits thousands of large images.
    private val avatarCache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 1024 / 8).toInt()) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }
    private val imageRequestLock = Any()
    private val pendingImageViews = mutableMapOf<String, MutableList<WeakReference<ImageView>>>()
    private var replyToMessageId: String? = null
    private var replyPreviewRow: LinearLayout? = null
    private var mentionSuggestions: LinearLayout? = null
    private var mentionMembers = mutableListOf<JSONObject>()

    private class MentionSpan(color: Int, val userId: String, val expectedTag: String) : ForegroundColorSpan(color)
    private var currentScreen = "loading"
    private var systemBackCallback: OnBackInvokedCallback? = null
    private var allFilesAccessButton: Button? = null
    private var allFilesAccessRequestStarted = false
    private var updateSettingsButton: Button? = null
    private var loginWebView: WebView? = null
    private var inAppWebView: WebView? = null
    private var returnToBrowserAfterConversation = false
    private var browserOriginConversationId = ""
    private var browserOriginConversationName = ""
    private val isChatHeadWindow: Boolean get() = this is ChatHeadActivity

    private val eventPoll = object : Runnable {
        override fun run() {
            if (!polling || !pollInFlight.compareAndSet(false, true)) return
            eventIo.execute {
                var pollSkipped = false
                try {
                    // Node keeps this request open until MQTT delivers an event. This avoids
                    // repeatedly fetching message history just to discover new messages.
                    val response = FcaBridgeClient.call("events", JSONObject().put("after", latestEventId), 25_000)
                    if (response.optBoolean("_pollSkipped")) {
                        pollSkipped = true
                        return@execute
                    }
                    val incoming = response.optJSONArray("events") ?: JSONArray()
                    val muteStateChanged = if (incoming.length() > 0) {
                        NotificationMuteSync.refresh(
                            this@MainActivity,
                            sessionUserId,
                            NotificationMuteSync.threadIds(incoming)
                        )
                    } else false
                    val latest = response.optLong("latestId", latestEventId)
                    handler.post {
                        latestEventId = maxOf(latestEventId, latest)
                        if (muteStateChanged && currentScreen == "chats") renderThreadRows()
                        if (incoming.length() > 0) {
                            var activeConversationNeedsRefresh = false
                            var inboxNeedsRefresh = false
                            for (index in 0 until incoming.length()) {
                                val item = incoming.optJSONObject(index) ?: continue
                                val event = item.optJSONObject("event") ?: continue
                                if (event.optString("type") == "session_invalid") {
                                    handleRemoteSessionInvalidation(event.optString("reason").ifBlank { "Facebook session expired or requires verification." })
                                    return@post
                                }
                                if (event.optString("type").equals("presence", true)) {
                                    val userId = sequenceOf(
                                        event.optString("userID"), event.optString("userId"),
                                        event.optString("user_id"), event.optString("u")
                                    ).firstOrNull { it.isNotBlank() && it != "null" }.orEmpty()
                                    if (userId.isNotBlank()) {
                                        val statusValue = event.opt("statuses") ?: event.opt("status") ?: event.opt("p")
                                        val lastActive = event.optLong(
                                            "timestamp",
                                            event.optLong("lastActiveAt", event.optLong("last_active", 0L))
                                        )
                                        val statusCode = parsePresenceStatus(statusValue)
                                        presenceByUserId[userId] = PresenceSnapshot(statusCode, lastActive)
                                        AppDebugLog.record(
                                            if (statusCode == null) "WARN" else "INFO",
                                            "PRESENCE",
                                            "MQTT presence received: user=$userId status=$statusCode"
                                        )
                                        if (currentScreen == "conversation") updateConversationPresence()
                                        if (currentScreen == "chats") {
                                            handler.removeCallbacks(presenceRenderTask)
                                            handler.postDelayed(presenceRenderTask, 250L)
                                        }
                                    }
                                    continue
                                }
                                if (event.optString("type").equals("read_receipt", true)) {
                                    applyReadReceiptEvent(event)
                                    continue
                                }
                                val nestedMessage = event.optJSONObject("message")
                                val logData = event.optJSONObject("logMessageData")
                                val nestedMetadata = nestedMessage?.optJSONObject("messageMetadata")
                                    ?: nestedMessage?.optJSONObject("message_metadata")
                                    ?: event.optJSONObject("messageMetadata")
                                    ?: event.optJSONObject("message_metadata")
                                val replyMessage = event.optJSONObject("messageReply")
                                    ?: event.optJSONObject("message_reply")
                                    ?: nestedMessage?.optJSONObject("messageReply")
                                    ?: nestedMessage?.optJSONObject("message_reply")
                                val replyMetadata = replyMessage?.optJSONObject("messageMetadata")
                                    ?: replyMessage?.optJSONObject("message_metadata")
                                val threadKey = logData?.optJSONObject("threadKey")
                                    ?: event.optJSONObject("threadKey")
                                    ?: nestedMessage?.optJSONObject("threadKey")
                                    ?: nestedMetadata?.optJSONObject("threadKey")
                                    ?: nestedMetadata?.optJSONObject("thread_key")
                                    ?: replyMetadata?.optJSONObject("threadKey")
                                    ?: replyMetadata?.optJSONObject("thread_key")
                                    ?: replyMessage?.optJSONObject("threadKey")
                                    ?: replyMessage?.optJSONObject("thread_key")
                                val eventThread = sequenceOf(
                                    event.optString("threadID"), event.optString("threadId"),
                                    nestedMessage?.optString("threadID").orEmpty(),
                                    nestedMessage?.optString("threadId").orEmpty(),
                                    logData?.optString("threadID").orEmpty(),
                                    logData?.optString("threadId").orEmpty(),
                                    replyMessage?.optString("threadID").orEmpty(),
                                    replyMessage?.optString("threadId").orEmpty(),
                                    threadKey?.optString("threadFbId").orEmpty(),
                                    threadKey?.optString("thread_fbid").orEmpty(),
                                    threadKey?.optString("otherUserFbId").orEmpty(),
                                    threadKey?.optString("other_user_id").orEmpty()
                                ).firstOrNull { it.isNotBlank() && it != "null" }.orEmpty()
                                // Keep muted conversation activity in the in-app feed. OS
                                // notification suppression is evaluated separately, so mentions pass.
                                notificationEvents.add(0, JSONObject(item.toString()))
                                if (UnsendMessageCache.isUnsendEvent(event) && eventThread.isNotBlank()) {
                                    if (currentScreen == "conversation" && eventThread == selectedThreadId) {
                                        applyUnsendEvent(event)
                                    } else {
                                        // Keep the in-memory conversation snapshot in sync with
                                        // the encrypted disk cache. Otherwise reopening a recently
                                        // viewed chat can resurrect a message already marked unsent.
                                        messageMemoryCache[eventThread]?.let { cached ->
                                            UnsendMessageCache.applyTo(cached, event, eventThread)?.let { updated ->
                                                messageMemoryCache[eventThread] = updated
                                            }
                                        }
                                        val accountId = sessionUserId
                                        io.execute {
                                            try { UnsendMessageCache.persist(this@MainActivity, accountId, eventThread, event) }
                                            catch (error: Exception) {
                                                android.util.Log.w("OmegAMessages", "Background unsend cache update failed", error)
                                            }
                                        }
                                    }
                                    continue
                                }
                                val eventTypeLower = event.optString("type").lowercase()
                                if (currentScreen == "conversation" && eventThread == selectedThreadId && isReactionEvent(event)) {
                                    val applied = applyReactionEvent(event)
                                    // The local cache/UI update is already canonical when the
                                    // MQTT event identifies a loaded message. Fetch history only
                                    // when the target was not present locally.
                                    if (!applied) activeConversationNeedsRefresh = true
                                    continue
                                }
                                val looksLikeMessage = eventTypeLower == "message" || eventTypeLower == "message_reply" ||
                                    eventTypeLower == "event" || event.has("messageID") ||
                                    event.optJSONObject("message") != null
                                if (looksLikeMessage && eventThread.isNotBlank()) {
                                    // Route every message event through the same cache upsert.
                                    // A complete MQTT event is rendered immediately and does not
                                    // trigger a second full-history request; incomplete events get
                                    // one background reconciliation request instead.
                                    val applied = applyIncomingMessageEvent(event, eventThread)
                                    if (!applied) {
                                        if (currentScreen == "conversation" && eventThread == selectedThreadId) {
                                            activeConversationNeedsRefresh = true
                                        } else {
                                            inboxNeedsRefresh = true
                                        }
                                    }
                                }
                            }
                            while (notificationEvents.size > 200) notificationEvents.removeAt(notificationEvents.lastIndex)
                            showIncomingNotifications(incoming)
                            // Fetch canonical message history after MQTT events. Raw event payloads are
                            // not always renderable messages and can otherwise create phantom rows.
                            if (activeConversationNeedsRefresh && selectedThreadId.isNotBlank()) {
                                refreshMessages(selectedThreadId)
                            }
                            // The chat list is not visible while a conversation is open.
                            // Avoid competing network work; showChats() refreshes it on return.
                            if (currentScreen != "conversation" && inboxNeedsRefresh) scheduleEventDrivenInboxRefresh()
                            if (currentScreen == "notifications") showNotifications()
                        }
                    }
                } catch (_: Exception) {
                    // Back off briefly on bridge errors rather than spinning requests.
                    pollSkipped = true
                } finally {
                    pollInFlight.set(false)
                    if (polling) handler.postDelayed(this, if (pollSkipped) 1_000L else 0L)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppDebugLog.initialize(this)
        PrivateUpdateDownloader.cleanupIfInstalled(this)
        AppDebugLog.record("INFO", "APP", "OmegA Messenger launched")
        applyTheme(ExternalPreferences.get(this@MainActivity, "omega_ui").getString("theme", "DARK") ?: "DARK", persist = false)
        if (Build.VERSION.SDK_INT >= 33) {
            systemBackCallback = OnBackInvokedCallback { handleBackNavigation() }
            window.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                systemBackCallback!!
            )
        }
        window.statusBarColor = page
        window.navigationBarColor = page
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        updateSystemBarAppearance()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Draw edge-to-edge, but apply safe insets to the app content root (not DecorView).
            // This keeps headers, message lists and the composer aligned on gesture and 3-button navigation.
            window.setDecorFitsSystemWindows(false)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.setOnApplyWindowInsetsListener { view, insets ->
                view.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
                insets
            }
        }

        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(page)
            layoutParams = ViewGroup.LayoutParams(-1, -1)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            root.setOnApplyWindowInsetsListener { view, insets ->
                val safe = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars() or
                        android.view.WindowInsets.Type.displayCutout()
                )
                val ime = insets.getInsets(android.view.WindowInsets.Type.ime())
                val bottom = if (insets.isVisible(android.view.WindowInsets.Type.ime())) maxOf(safe.bottom, ime.bottom) else safe.bottom
                view.setPadding(safe.left, safe.top, safe.right, bottom)
                insets
            }
        }
        runtimeStatus = label("Starting embedded Node.js runtime…", 11, muted, false).apply {
            setPadding(dp(18), dp(4), dp(18), dp(8))
        }
        setContentView(root)
        registerE2EEReceiver()
        if (isChatHeadWindow) {
            window.setBackgroundDrawableResource(android.R.color.transparent)
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.setDimAmount(0.30f)
            window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            val width = (resources.displayMetrics.widthPixels * 0.92f).toInt().coerceAtMost(dp(520))
            val height = (resources.displayMetrics.heightPixels * 0.82f).toInt().coerceAtMost(resources.displayMetrics.heightPixels - dp(64)).coerceAtLeast(dp(420))
            window.setLayout(width, height)
            window.setGravity(Gravity.CENTER)
        }
        showLoading()
        if (isChatHeadWindow) {
            root.alpha = 0f
            root.scaleX = 0.96f
            root.scaleY = 0.96f
            root.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).start()
        }
        createNotificationChannel()
        showPermissionSetupDialogIfNeeded()

        verifyStableReleaseBeforeStart()
    }

    protected fun routeToChatHeadConversation(target: Intent) {
        if (!isChatHeadWindow || sessionUserId.isBlank()) return
        val requestedThread = target.getStringExtra(ChatHeadActivity.EXTRA_THREAD_ID).orEmpty()
        if (requestedThread.isBlank()) return
        val requestedName = target.getStringExtra(ChatHeadActivity.EXTRA_THREAD_NAME).orEmpty()
        showChats(onThreadsLoaded = {
            if (!isFinishing && !isDestroyed && currentScreen == "chats") {
                openConversation(requestedThread, requestedName.ifBlank { "Conversation" })
            }
        })
    }

    private fun finishChatHeadWindow(removeBubble: Boolean) {
        if (!isChatHeadWindow) { finish(); return }
        if (removeBubble) {
            val threadId = intent.getStringExtra(ChatHeadActivity.EXTRA_THREAD_ID).orEmpty()
            if (threadId.isNotBlank()) {
                try {
                    startService(Intent(this, ChatHeadService::class.java)
                        .setAction(ChatHeadService.ACTION_REMOVE)
                        .putExtra(ChatHeadService.EXTRA_THREAD_ID, threadId))
                } catch (error: Exception) {
                    android.util.Log.w("OmegaChatHeads", "Could not close chat head", error)
                }
            }
        }
        root.animate().cancel()
        root.animate().alpha(0f).scaleX(0.97f).scaleY(0.97f).setDuration(140)
            .withEndAction { finish() }.start()
    }

    @Deprecated("Use system back navigation")
    override fun onBackPressed() {
        handleBackNavigation()
    }

    private fun handleBackNavigation() {
        when {
            selectionMode -> exitSelectionMode()
            currentScreen == "stable-locked" -> showStableLockedScreen()
            currentScreen == "beta-locked" -> showBetaLockedScreen()
            currentScreen == "in-app-browser" -> {
                val browser = inAppWebView
                if (browser?.canGoBack() == true) browser.goBack()
                else {
                    showSettings()
                }
            }
            currentScreen == "facebook-web-login" -> {
                loginWebView?.stopLoading()
                loginWebView?.destroy()
                loginWebView = null
                // Backing out of sign-in is not a logout; retain trusted-device cookies.
                showLogin(null)
            }
            currentScreen == "conversation" -> {
                if (returnToBrowserAfterConversation) {
                    returnToBrowserAfterConversation = false
                    showInAppBrowser("", "Facebook")
                } else showChats(currentFolder)
            }
            currentScreen == "debug-logs" -> showSettings()
            currentScreen == "people" || currentScreen == "settings" || currentScreen == "notifications" || currentScreen == "saved" -> showChats(currentFolder)
            currentScreen == "chats" && currentFolder != "INBOX" -> showChats("INBOX")
            currentScreen == "chats" && isChatHeadWindow -> finishChatHeadWindow(removeBubble = false)
            currentScreen == "chats" -> moveTaskToBack(true)
            else -> finish()
        }
    }



    override fun onStart() {
        super.onStart()
        foreground = true
        if (sessionUserId.isNotBlank()) {
            sendBackgroundServiceAction(BackgroundMessagingService.ACTION_FOREGROUND)
            startPolling()
            if (!isChatHeadWindow && currentScreen == "conversation" && selectedThreadId.isNotBlank()) {
                refreshMessages(selectedThreadId)
            }
        }
    }

    override fun onStop() {
        saveConversationPosition()
        foreground = false
        if (sessionUserId.isNotBlank()) {
            polling = false
            handler.removeCallbacks(eventPoll)
            handler.removeCallbacks(eventDrivenInboxRefreshTask)
            eventDrivenInboxRefreshScheduled = false
            sendBackgroundServiceAction(BackgroundMessagingService.ACTION_BACKGROUND, latestEventId)
        }
        super.onStop()
    }

    private fun sendBackgroundServiceAction(action: String, after: Long = latestEventId) {
        val intent = Intent(this, BackgroundMessagingService::class.java)
            .setAction(action)
            .putExtra(BackgroundMessagingService.EXTRA_AFTER, after)
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        } catch (error: Exception) {
            android.util.Log.e("OmegaBackground", "Could not start background messaging service", error)
        }
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= 33) {
            systemBackCallback?.let { window.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
            systemBackCallback = null
        }
        polling = false
        handler.removeCallbacks(eventPoll)
        handler.removeCallbacks(eventDrivenInboxRefreshTask)
        eventDrivenInboxRefreshScheduled = false
        if (e2eeReceiverRegistered) {
            try { unregisterReceiver(e2eeEventReceiver) } catch (_: Exception) { }
            e2eeReceiverRegistered = false
        }
        loginWebView?.stopLoading()
        loginWebView?.destroy()
        loginWebView = null
        inAppWebView?.stopLoading()
        inAppWebView?.destroy()
        inAppWebView = null
        io.shutdown()
        threadIo.shutdown()
        eventIo.shutdown()
        imageIo.shutdown()
        progressIo.shutdown()
        profileIo.shutdown()
        if (isFinishing && !isChangingConfigurations) AppDebugLog.markCleanShutdown(this)
        super.onDestroy()
    }

    private fun showLoading() {
        currentScreen = "loading"
        root.animate().cancel()
        root.removeAllViews()
        root.alpha = 0.94f
        root.animate().alpha(1f).setDuration(170).start()
        root.addView(header("OmegA Messenger", null))
        root.addView(runtimeStatus)
        root.addView(label("Preparing secure messaging. Sign-in will appear when it is ready…", 15, muted, false).apply {
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(40), dp(20), dp(40))
        }, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun showRuntimeError(message: String) {
        currentScreen = "runtime-error"
        polling = false
        root.animate().cancel()
        root.removeAllViews()
        root.alpha = 0.94f
        root.animate().alpha(1f).setDuration(170).start()
        root.addView(header("OmegA Messenger", null))
        root.addView(runtimeStatus)
        root.addView(label("Messaging service is not ready.", 19, ink, true).apply {
            setPadding(dp(20), dp(28), dp(20), dp(8))
        })
        root.addView(label(message.replace("FCA", "messaging service", ignoreCase = true), 13, Color.rgb(190, 55, 55), false).apply {
            setPadding(dp(20), dp(4), dp(20), dp(16))
        })
        root.addView(label(
            "Login is disabled until the on-device runtime and database pass initialization. No account credentials are requested on this screen.",
            13, muted, false
        ).apply {
            setPadding(dp(20), 0, dp(20), dp(20))
        })
    }

    private fun requireBetaFirstLaunchPassword(installedCode: Long) {
        val prefs = ExternalPreferences.get(this@MainActivity, "omega_beta_access")
        if (prefs.getLong("verified_version_code", -1L) == installedCode &&
            prefs.getString("verified_password_hash", "") == BuildConfig.BETA_ACCESS_PASSWORD_SHA256) {
            startMessengerRuntime()
            return
        }
        val expectedHash = BuildConfig.BETA_ACCESS_PASSWORD_SHA256
        if (expectedHash.isBlank()) {
            showBetaAccessBlocked("Beta access password is not configured for this build.")
            return
        }

        val dialog = android.app.Dialog(this)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(20), dp(22), dp(18))
            background = rounded(surface, 24)
        }
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(label("OmegA Messenger", 15, ink, true), LinearLayout.LayoutParams(0, -2, 1f))
        topRow.addView(TextView(this).apply {
            text = "BETA"
            textSize = 10f
            letterSpacing = 0.08f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = rounded(Color.rgb(122, 92, 220), 18)
        })
        card.addView(topRow)

        card.addView(label("Beta access", 23, ink, true).apply {
            setPadding(0, dp(18), 0, dp(5))
        })
        card.addView(label(
            "Enter the current password provided by the developer. Beta access is verified again after every Beta version update.",
            13, muted, false
        ).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, 0, 0, dp(16))
        })

        val input = EditText(this).apply {
            hint = "Enter beta access password"
            setHintTextColor(muted)
            setTextColor(ink)
            textSize = 15f
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_DONE
            setSingleLine(true)
            setPadding(dp(15), dp(12), dp(15), dp(12))
            background = rounded(page, 12)
        }
        card.addView(input, LinearLayout.LayoutParams(-1, dp(52)))

        val errorLabel = label("Incorrect password. Please try again.", 12, Color.rgb(235, 85, 85), false).apply {
            visibility = View.GONE
            setPadding(dp(2), dp(7), dp(2), 0)
        }
        card.addView(errorLabel)

        card.addView(label("Forgot the password? Contact the developer:", 12, muted, false).apply {
            setPadding(dp(2), dp(17), dp(2), dp(8))
        })
        val contactRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        contactRow.addView(contactButton(
            "f", "Facebook", Color.rgb(24, 119, 242), "https://www.facebook.com/61561645647195"
        ), LinearLayout.LayoutParams(0, dp(38), 1f).apply {
            setMargins(0, 0, dp(5), 0)
        })
        contactRow.addView(contactButton(
            "➤", "Telegram", Color.rgb(34, 158, 217), "https://t.me/dark_shades1"
        ), LinearLayout.LayoutParams(0, dp(38), 1f).apply {
            setMargins(dp(5), 0, 0, 0)
        })
        card.addView(contactRow, LinearLayout.LayoutParams(-1, dp(40)))

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val exitButton = TextView(this).apply {
            text = "Exit"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(muted)
            background = rounded(page, 13)
            isClickable = true
            isFocusable = true
        }
        val unlockButton = TextView(this).apply {
            text = "Unlock"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = rounded(blue, 13)
            isClickable = true
            isFocusable = true
        }
        actions.addView(exitButton, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            setMargins(0, 0, dp(6), 0)
        })
        actions.addView(unlockButton, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            setMargins(dp(6), 0, 0, 0)
        })
        card.addView(actions, LinearLayout.LayoutParams(-1, dp(48)).apply {
            setMargins(0, dp(18), 0, 0)
        })

        fun unlockBeta() {
            val enteredHash = try {
                java.security.MessageDigest.getInstance("SHA-256")
                    .digest(input.text.toString().toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            } catch (_: Exception) { "" }
            if (enteredHash.equals(expectedHash, ignoreCase = true)) {
                prefs.edit()
                    .putLong("verified_version_code", installedCode)
                    .putString("verified_password_hash", expectedHash)
                    .remove("password_verified")
                    .apply()
                dialog.dismiss()
                startMessengerRuntime()
            } else {
                errorLabel.visibility = View.VISIBLE
                input.text?.clear()
                input.requestFocus()
            }
        }

        exitButton.setOnClickListener { dialog.dismiss(); finish() }
        unlockButton.setOnClickListener { unlockBeta() }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                unlockBeta()
                true
            } else false
        }

        dialog.setContentView(card)
        dialog.setCancelable(false)
        dialog.show()
        dialog.window?.let { window ->
            window.setBackgroundDrawableResource(android.R.color.transparent)
            window.setDimAmount(0.68f)
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.setLayout(
                (resources.displayMetrics.widthPixels - dp(36)).coerceAtLeast(dp(280)),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        }
        input.requestFocus()
    }

    private fun showBetaAccessBlocked(message: String) {
        dialogBuilder()
            .setTitle("Beta access unavailable")
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton("Close") { _, _ -> finish() }
            .show()
    }

    private fun startMessengerRuntime() {
        checkForMessengerUpdateSilently()
        NodeRuntime.start(this) { status ->
            runtimeStatus.text = status.replace("FCA", "Messaging", ignoreCase = true)
            if (status.contains("FCA bridge connected")) restoreOrShowLogin()
            else if (status.contains("failed", ignoreCase = true) ||
                status.contains("missing", ignoreCase = true) ||
                status.contains("unavailable", ignoreCase = true) ||
                status.contains("did not report ready", ignoreCase = true) ||
                status.contains("exited", ignoreCase = true)) {
                showRuntimeError(status)
            }
        }
    }


    // Startup checks are intentionally silent unless a newer release is available.
    // Manual checks keep their existing success and error feedback.
    private fun checkForMessengerUpdateSilently() {
        val channel = ExternalPreferences.get(this@MainActivity, "omega_updates")
            .getString("channel", "stable")?.lowercase(java.util.Locale.ROOT)
            ?.takeIf { it == "beta" } ?: "stable"
        AppDebugLog.record("INFO", "UPDATES", "Automatic $channel update check started")
        io.execute {
            try {
                val release = MessengerUpdates.latest(channel)
                val installedInfo = packageManager.getPackageInfo(packageName, 0)
                val installed = if (Build.VERSION.SDK_INT >= 28) installedInfo.longVersionCode
                    else {
                        @Suppress("DEPRECATION")
                        installedInfo.versionCode.toLong()
                    }
                // The manifest is the channel's latest release; intermediate versions are not required.
                if (release.versionCode > installed) {
                    handler.post {
                        if (!isFinishing && !isDestroyed && currentScreen != "stable-locked" && currentScreen != "beta-locked") {
                            showMessengerUpdateDialog(release, channel)
                        }
                    }
                }
            } catch (error: Exception) {
                // No update or a temporary network/API failure must not interrupt app startup.
                AppDebugLog.record("WARN", "UPDATES", "Automatic $channel check failed: ${safeMessage(error)}")
                android.util.Log.w("OmegAUpdates", "Silent $channel startup update check failed", error)
            }
        }
    }

    private fun verifyStableReleaseBeforeStart() {
        val info = try { packageManager.getPackageInfo(packageName, 0) } catch (_: Exception) { null }
        val installedName = info?.versionName.orEmpty()
        if (installedName.contains("beta", ignoreCase = true)) {
            verifyBetaReleaseBeforeStart()
            return
        }
        val installedCode = if (Build.VERSION.SDK_INT >= 28) info?.longVersionCode ?: 0L
            else {
                @Suppress("DEPRECATION")
                info?.versionCode?.toLong() ?: 0L
            }
        io.execute {
            try {
                val latest = MessengerUpdates.latest("stable")
                val expired = latest.versionCode > installedCode &&
                    latest.serverNowMillis >= latest.publishedAtMillis + 7L * 24L * 60L * 60L * 1000L
                ExternalPreferences.get(this@MainActivity, "omega_updates").edit()
                    .putBoolean("stable_locked", expired)
                    .putLong("stable_latest_code", latest.versionCode)
                    .putLong("stable_release_published_at", latest.publishedAtMillis)
                    .putLong("stable_server_now", latest.serverNowMillis)
                    .putLong("stable_checked_elapsed", android.os.SystemClock.elapsedRealtime())
                    .putLong("stable_checked_wall", System.currentTimeMillis())
                    .putLong("stable_expiry_at", if (latest.versionCode > installedCode) latest.publishedAtMillis + 7L * 24L * 60L * 60L * 1000L else 0L)
                    .apply()
                handler.post {
                    if (expired) showStableLockedScreen()
                    else {
                        scheduleStableExpiry(latest, installedCode)
                        scheduleStableReleaseMonitor(installedCode)
                        startMessengerRuntime()
                    }
                }
            } catch (error: Exception) {
                AppDebugLog.record("WARN", "UPDATES", "Stable release validity check failed: ${safeMessage(error)}")
                val prefs = ExternalPreferences.get(this@MainActivity, "omega_updates")
                val cachedLatestCode = prefs.getLong("stable_latest_code", 0L)
                val cachedDeadline = prefs.getLong("stable_expiry_at", 0L)
                val cachedServerNow = prefs.getLong("stable_server_now", 0L)
                val cachedElapsed = prefs.getLong("stable_checked_elapsed", -1L)
                val cachedWall = prefs.getLong("stable_checked_wall", 0L)
                val estimatedNow = if (cachedElapsed >= 0L && android.os.SystemClock.elapsedRealtime() >= cachedElapsed) {
                    cachedServerNow + (android.os.SystemClock.elapsedRealtime() - cachedElapsed)
                } else {
                    System.currentTimeMillis().coerceAtLeast(cachedWall)
                }
                val locked = prefs.getBoolean("stable_locked", false) ||
                    (cachedLatestCode > installedCode && cachedDeadline > 0L && estimatedNow >= cachedDeadline)
                if (cachedLatestCode <= installedCode && cachedLatestCode > 0L) {
                    prefs.edit().putBoolean("stable_locked", false).apply()
                } else if (locked) {
                    prefs.edit().putBoolean("stable_locked", true).apply()
                }
                handler.post {
                    if (locked && cachedLatestCode > installedCode) showStableLockedScreen()
                    else {
                        AppDebugLog.record("WARN", "UPDATES", "Stable expiry check unavailable; using cached state: ${safeMessage(error)}")
                        android.util.Log.w("OmegAUpdates", "Stable expiry check unavailable; continuing with cached state", error)
                        startMessengerRuntime()
                    }
                }
            }
        }
    }

    private fun scheduleStableExpiry(release: MessengerRelease, installedCode: Long) {
        stableExpiryTask?.let { handler.removeCallbacks(it) }
        if (release.versionCode <= installedCode) return
        val delay = (release.publishedAtMillis + 7L * 24L * 60L * 60L * 1000L - release.serverNowMillis).coerceAtLeast(0L)
        val task = Runnable {
            ExternalPreferences.get(this@MainActivity, "omega_updates").edit()
                .putBoolean("stable_locked", true).apply()
            showStableLockedScreen()
        }
        stableExpiryTask = task
        handler.postDelayed(task, delay)
    }

    private fun scheduleStableReleaseMonitor(installedCode: Long) {
        stableMonitorTask?.let { handler.removeCallbacks(it) }
        val task = object : Runnable {
            override fun run() {
                if (isFinishing || currentScreen == "stable-locked") return
                io.execute {
                    try {
                        val latest = MessengerUpdates.latest("stable")
                        if (latest.versionCode > installedCode) {
                            handler.post {
                                val expired = latest.serverNowMillis >= latest.publishedAtMillis + 7L * 24L * 60L * 60L * 1000L
                                if (expired) {
                                    ExternalPreferences.get(this@MainActivity, "omega_updates").edit()
                                        .putBoolean("stable_locked", true).apply()
                                    showStableLockedScreen()
                                } else scheduleStableExpiry(latest, installedCode)
                            }
                        }
                    } catch (error: Exception) {
                        AppDebugLog.record("WARN", "UPDATES", "Periodic Stable release check failed: ${safeMessage(error)}")
                        android.util.Log.w("OmegAUpdates", "Periodic Stable release check failed", error)
                    }
                    handler.postDelayed(this, 15L * 60L * 1000L)
                }
            }
        }
        stableMonitorTask = task
        handler.postDelayed(task, 15L * 60L * 1000L)
    }
    private fun verifyBetaReleaseBeforeStart() {
        val info = try { packageManager.getPackageInfo(packageName, 0) } catch (_: Exception) { null }
        val installedCode = if (Build.VERSION.SDK_INT >= 28) info?.longVersionCode ?: 0L
            else {
                @Suppress("DEPRECATION")
                info?.versionCode?.toLong() ?: 0L
            }
        io.execute {
            try {
                val latest = MessengerUpdates.latest("beta")
                val expiryAt = if (latest.versionCode > installedCode) latest.publishedAtMillis + 2L * 24L * 60L * 60L * 1000L else 0L
                val expired = expiryAt > 0L && latest.serverNowMillis >= expiryAt
                ExternalPreferences.get(this@MainActivity, "omega_updates").edit()
                    .putBoolean("beta_locked", expired)
                    .putLong("beta_latest_code", latest.versionCode)
                    .putLong("beta_release_published_at", latest.publishedAtMillis)
                    .putLong("beta_server_now", latest.serverNowMillis)
                    .putLong("beta_checked_elapsed", android.os.SystemClock.elapsedRealtime())
                    .putLong("beta_checked_wall", System.currentTimeMillis())
                    .putLong("beta_expiry_at", expiryAt)
                    .apply()
                handler.post {
                    if (expired) showBetaLockedScreen()
                    else {
                        scheduleBetaExpiry(latest, installedCode)
                        scheduleBetaReleaseMonitor(installedCode)
                        requireBetaFirstLaunchPassword(installedCode)
                    }
                }
            } catch (error: Exception) {
                AppDebugLog.record("WARN", "UPDATES", "Beta release validity check failed: ${safeMessage(error)}")
                val prefs = ExternalPreferences.get(this@MainActivity, "omega_updates")
                val cachedLatestCode = prefs.getLong("beta_latest_code", 0L)
                val cachedDeadline = prefs.getLong("beta_expiry_at", 0L)
                val cachedServerNow = prefs.getLong("beta_server_now", 0L)
                val cachedElapsed = prefs.getLong("beta_checked_elapsed", -1L)
                val cachedWall = prefs.getLong("beta_checked_wall", 0L)
                val estimatedNow = if (cachedElapsed >= 0L && android.os.SystemClock.elapsedRealtime() >= cachedElapsed) {
                    cachedServerNow + (android.os.SystemClock.elapsedRealtime() - cachedElapsed)
                } else {
                    System.currentTimeMillis().coerceAtLeast(cachedWall)
                }
                val locked = prefs.getBoolean("beta_locked", false) ||
                    (cachedLatestCode > installedCode && cachedDeadline > 0L && estimatedNow >= cachedDeadline)
                if (cachedLatestCode <= installedCode && cachedLatestCode > 0L) {
                    prefs.edit().putBoolean("beta_locked", false).apply()
                } else if (locked) {
                    prefs.edit().putBoolean("beta_locked", true).apply()
                }
                handler.post {
                    if (locked && cachedLatestCode > installedCode) showBetaLockedScreen()
                    else {
                        AppDebugLog.record("WARN", "UPDATES", "Beta expiry check unavailable; using cached state: ${safeMessage(error)}")
                        android.util.Log.w("OmegAUpdates", "Beta expiry check unavailable; continuing with cached state", error)
                        requireBetaFirstLaunchPassword(installedCode)
                    }
                }
            }
        }
    }

    private fun scheduleBetaExpiry(release: MessengerRelease, installedCode: Long) {
        betaExpiryTask?.let { handler.removeCallbacks(it) }
        if (release.versionCode <= installedCode) return
        val delay = (release.publishedAtMillis + 2L * 24L * 60L * 60L * 1000L - release.serverNowMillis).coerceAtLeast(0L)
        val task = Runnable {
            ExternalPreferences.get(this@MainActivity, "omega_updates").edit()
                .putBoolean("beta_locked", true).apply()
            showBetaLockedScreen()
        }
        betaExpiryTask = task
        handler.postDelayed(task, delay)
    }

    private fun scheduleBetaReleaseMonitor(installedCode: Long) {
        betaMonitorTask?.let { handler.removeCallbacks(it) }
        val task = object : Runnable {
            override fun run() {
                if (isFinishing || currentScreen == "beta-locked") return
                io.execute {
                    try {
                        val latest = MessengerUpdates.latest("beta")
                        if (latest.versionCode > installedCode) {
                            handler.post {
                                val expired = latest.serverNowMillis >= latest.publishedAtMillis + 2L * 24L * 60L * 60L * 1000L
                                if (expired) {
                                    ExternalPreferences.get(this@MainActivity, "omega_updates").edit()
                                        .putBoolean("beta_locked", true).apply()
                                    showBetaLockedScreen()
                                } else scheduleBetaExpiry(latest, installedCode)
                            }
                        }
                    } catch (error: Exception) {
                        AppDebugLog.record("WARN", "UPDATES", "Periodic Beta release check failed: ${safeMessage(error)}")
                        android.util.Log.w("OmegAUpdates", "Periodic Beta release check failed", error)
                    }
                    handler.postDelayed(this, 15L * 60L * 1000L)
                }
            }
        }
        betaMonitorTask = task
        handler.postDelayed(task, 15L * 60L * 1000L)
    }

    private fun showBetaLockedScreen() {
        currentScreen = "beta-locked"
        polling = false
        handler.removeCallbacks(eventPoll)
        try { stopService(Intent(this, BackgroundMessagingService::class.java)) } catch (_: Exception) { }
        root.animate().cancel()
        root.removeAllViews()
        root.setBackgroundColor(page)
        root.addView(header("OmegA Messenger", null))
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(26), dp(30), dp(26), dp(30))
        }
        content.addView(label("Beta update required", 25, ink, true).apply {
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(12))
        })
        content.addView(label(
            "This Beta version has passed its 2-day update period. Install the latest Beta release to continue using Messenger.",
            14, muted, false
        ).apply {
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(22))
        })
        val update = actionButton("Check Beta Update")
        content.addView(update, LinearLayout.LayoutParams(-1, dp(50)))
        update.setOnClickListener { checkBetaUpdate(update) }
        content.addView(label("Your messages and saved data on this device are not deleted by this lock.", 12, muted, false).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, 0)
        })
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun checkBetaUpdate(button: Button) {
        button.isEnabled = false
        button.text = "Checking…"
        io.execute {
            try {
                val release = MessengerUpdates.latest("beta")
                val packageInfo = packageManager.getPackageInfo(packageName, 0)
                val installed = if (Build.VERSION.SDK_INT >= 28) packageInfo.longVersionCode
                    else {
                        @Suppress("DEPRECATION")
                        packageInfo.versionCode.toLong()
                    }
                val installedName = packageInfo.versionName.orEmpty()
                handler.post {
                    button.isEnabled = true
                    button.text = "Check Beta Update"
                    if (release.versionCode <= installed && release.versionName == installedName) {
                        toast("You're already using the latest Beta release.")
                    } else if (release.versionCode <= installed) {
                        dialogBuilder().setTitle("Newer Beta package required")
                            .setMessage(
                                "The latest Beta release (${release.versionName}) is not newer than the installed package ($installedName). Android cannot install it over the current app. Publish a newer Beta build to switch safely. Your app data will remain untouched."
                            )
                            .setPositiveButton("OK", null)
                            .show()
                    } else {
                        dialogBuilder().setTitle("OmegA Messenger Beta " + release.versionName)
                            .setMessage(
                                "Install the latest Beta release to unlock Messenger.\n\n" +
                                    "Reminder: the first launch after installing Beta requires a one-time password. Get it from Developer Contact if you don't know it.\n\n" +
                                    release.notes
                            )
                            .setNegativeButton("Later", null)
                            .setPositiveButton("Download") { _, _ -> downloadMessengerUpdate(release) }
                            .show()
                    }
                }
            } catch (error: Exception) {
                handler.post {
                    button.isEnabled = true
                    button.text = "Check Beta Update"
                    toast("Beta update check failed: " + safeMessage(error))
                }
            }
        }
    }

    private fun showStableLockedScreen() {
        currentScreen = "stable-locked"
        polling = false
        handler.removeCallbacks(eventPoll)
        try { stopService(Intent(this, BackgroundMessagingService::class.java)) } catch (_: Exception) { }
        root.animate().cancel()
        root.removeAllViews()
        root.setBackgroundColor(page)
        root.addView(header("OmegA Messenger", null))
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(26), dp(30), dp(26), dp(30))
        }
        content.addView(label("Update required", 25, ink, true).apply {
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(12))
        })
        content.addView(label(
            "This Stable version has passed its 3-day update period. Update OmegA Messenger to continue using Messenger.",
            14, muted, false
        ).apply {
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(22))
        })
        val update = actionButton("Check Stable Update")
        content.addView(update, LinearLayout.LayoutParams(-1, dp(50)))
        update.setOnClickListener { checkStableUpdate(update) }
        content.addView(label("Your messages and saved data on this device are not deleted by this lock.", 12, muted, false).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, 0)
        })
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun checkStableUpdate(button: Button) {
        button.isEnabled = false
        button.text = "Checking…"
        io.execute {
            try {
                val release = MessengerUpdates.latest("stable")
                val packageInfo = packageManager.getPackageInfo(packageName, 0)
                val installed = if (Build.VERSION.SDK_INT >= 28) packageInfo.longVersionCode
                    else {
                        @Suppress("DEPRECATION")
                        packageInfo.versionCode.toLong()
                    }
                val installedName = packageInfo.versionName.orEmpty()
                handler.post {
                    button.isEnabled = true
                    button.text = "Check Stable Update"
                    if (release.versionCode <= installed && release.versionName == installedName) {
                        toast("You're already using the latest Stable release.")
                    } else if (release.versionCode <= installed) {
                        dialogBuilder().setTitle("Newer Stable package required")
                            .setMessage(
                                "The latest Stable release (${release.versionName}) is older than the installed package ($installedName). Android cannot install it over the current app. Publish a newer Stable build to switch safely. Your app data will remain untouched."
                            )
                            .setPositiveButton("OK", null)
                            .show()
                    } else {
                        dialogBuilder().setTitle("OmegA Messenger " + release.versionName)
                            .setMessage("Install the latest Stable release to unlock Messenger.\n\n" + release.notes)
                            .setNegativeButton("Later", null)
                            .setPositiveButton("Download") { _, _ -> downloadMessengerUpdate(release) }
                            .show()
                    }
                }
            } catch (error: Exception) {
                handler.post {
                    button.isEnabled = true
                    button.text = "Check Stable Update"
                    toast("Stable update check failed: " + safeMessage(error))
                }
            }
        }
    }
    private fun restoreOrShowLogin() {
        if (!sessionRestoreStarted.compareAndSet(false, true)) return
        io.execute {
            val stored = try {
                SessionVault.load(this)
            } catch (error: Exception) {
                handler.post { showLogin("Saved session could not be read: ${safeMessage(error)}") }
                return@execute
            }
            if (stored == null) {
                handler.post { showLogin(null) }
                return@execute
            }

            var lastError: Exception? = null
            var restored: JSONObject? = null
            // Retry only transport/startup failures. Invalid or expired Facebook
            // cookies should fail promptly instead of making the user wait.
            for (attempt in 0 until 4) {
                try {
                    val active = FcaBridgeClient.call("sessionStatus", JSONObject(), 5_000)
                    val response = if (active.optString("userId").trim() == stored.userId) {
                        active
                    } else {
                        FcaBridgeClient.call("login", JSONObject().put("cookie", stored.cookie), 90_000)
                    }
                    val userId = response.optString("userId").trim()
                    if (userId.isBlank()) throw IOException("Session validation returned no account ID")
                    if (userId != stored.userId) throw IOException("Stored session account does not match the validated Facebook account")
                    val refreshedCookie = response.optString("cookie").trim()
                    if (refreshedCookie.isNotBlank() && refreshedCookie != stored.cookie) {
                        SessionVault.save(this, refreshedCookie, userId)
                    }
                    restored = response
                    break
                } catch (error: Exception) {
                    lastError = error
                    val message = (error.message ?: "").lowercase()
                    val transient = listOf(
                        "timeout", "timed out", "connection", "bridge", "socket", "network",
                        "closed", "reset", "temporar", "refused", "enotfound", "unknownhost",
                        "dns", "unreachable", "no route to host", "eai_again", "getaddrinfo",
                        "offline", "host is unresolved"
                    ).any { message.contains(it) }
                    if (!transient || attempt == 3) break
                    try { Thread.sleep(1_000L * (attempt + 1)) } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }

            val response = restored
            if (response == null) {
                val reason = lastError?.let { safeMessage(it) } ?: "Unknown session restore error"
                val message = (lastError?.message ?: "").lowercase()
                val networkUnavailable = listOf(
                    "timeout", "timed out", "connection", "bridge", "socket", "network",
                    "closed", "reset", "temporar", "refused", "enotfound", "unknownhost",
                    "dns", "unreachable", "no route to host", "eai_again", "getaddrinfo",
                    "offline", "host is unresolved"
                ).any { message.contains(it) }
                handler.post {
                    if (networkUnavailable) showSessionRestoreWaiting(reason)
                    else showLogin("Session restore failed: $reason")
                }
                return@execute
            }
            val userId = response.optString("userId").trim()
            handler.post {
                sessionRestoreRetryTask?.let(handler::removeCallbacks)
                sessionRestoreRetryTask = null
                syncFacebookCookies(response.optString("cookie").ifBlank { stored.cookie })
                sessionUserId = userId
                resumeE2EE(response.optString("cookie").ifBlank { stored.cookie }, userId)
                latestEventId = 0L
                notificationEvents.clear()
                foregroundNotifiedEvents.clear()
                if (isChatHeadWindow) routeToChatHeadConversation(intent) else showChats()
                startPolling()
            }
        }
    }

    private fun showSessionRestoreWaiting(reason: String) {
        currentScreen = "session-restore-waiting"
        polling = false
        handler.removeCallbacks(eventPoll)
        root.animate().cancel()
        root.removeAllViews()
        root.addView(header("Restoring saved session", null))
        root.addView(runtimeStatus)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(24), dp(28), dp(24))
        }
        content.addView(ProgressBar(this).apply { isIndeterminate = true },
            LinearLayout.LayoutParams(dp(44), dp(44)).apply { bottomMargin = dp(22) })
        content.addView(label("Waiting for internet connection", 20, ink, true).apply {
            gravity = Gravity.CENTER
        })
        content.addView(label(
            "Your saved Facebook session is safe. OmegA will retry automatically when the connection is available. You do not need to log in again.",
            14, muted, false
        ).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(14))
        })
        content.addView(label("Last connection error: $reason", 11, muted, false).apply {
            gravity = Gravity.CENTER
        })
        val retry = actionButton("Retry now")
        retry.setOnClickListener {
            sessionRestoreRetryTask?.let(handler::removeCallbacks)
            sessionRestoreRetryTask = null
            sessionRestoreStarted.set(false)
            restoreOrShowLogin()
        }
        content.addView(retry, LinearLayout.LayoutParams(-1, dp(48)).apply {
            topMargin = dp(22)
        })
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        sessionRestoreRetryTask?.let(handler::removeCallbacks)
        sessionRestoreRetryTask = Runnable {
            if (!isFinishing && !isDestroyed && currentScreen == "session-restore-waiting") {
                sessionRestoreStarted.set(false)
                restoreOrShowLogin()
            }
        }
        handler.postDelayed(sessionRestoreRetryTask!!, 10_000L)
        AppDebugLog.record("WARN", "SESSION", "Saved session retained; waiting to retry network restore")
    }

    private fun showLogin(errorText: String?) {
        currentScreen = "login"
        polling = false
        handler.removeCallbacks(eventPoll)
        selectedThreadId = ""
        selectedThreadIsNewConversation = false
        conversationStatusLabel = null
        conversationPresenceDot = null
        root.animate().cancel()
        root.removeAllViews()
        root.alpha = 0.94f
        root.animate().alpha(1f).setDuration(170).start()
        root.addView(header("OmegA Messenger", null))
        root.addView(runtimeStatus)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(20), dp(24), dp(24))
        }
        content.addView(label("Welcome to OmegA Messenger", 25, ink, true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, dp(8))
        })
        content.addView(label(
            "Sign in with your Facebook ID and password to continue.",
            14, muted, false
        ).apply {
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(22))
        })

        val facebookSignIn = actionButton("Continue with ID & password")
        content.addView(facebookSignIn, LinearLayout.LayoutParams(-1, dp(52)))
        facebookSignIn.setOnClickListener { showFacebookWebLogin() }

        if (!errorText.isNullOrBlank()) {
            content.addView(label(errorText.replace("FCA", "messaging service", ignoreCase = true), 12,
                Color.rgb(190, 55, 55), false).apply {
                setPadding(0, dp(14), 0, dp(8))
            })
        }

        val otherLoginToggle = TextView(this).apply {
            text = "Other login options  +"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(muted)
            background = selectableBackground(rounded(surface, 14), 14)
            isClickable = true
            isFocusable = true
            contentDescription = "Show other login options"
            setPadding(dp(14), dp(13), dp(14), dp(13))
        }
        content.addView(otherLoginToggle, LinearLayout.LayoutParams(-1, dp(46)).apply {
            topMargin = dp(18)
        })

        val appStatePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(14), 0, 0)
        }
        appStatePanel.addView(label("AppState / session cookie", 14, ink, true).apply {
            setPadding(0, 0, 0, dp(6))
        })
        appStatePanel.addView(label(
            "Use this only if you already have a session cookie from your own browser.",
            12, muted, false
        ).apply {
            setPadding(0, 0, 0, dp(10))
        })

        val cookieInput = EditText(this).apply {
            hint = "Paste AppState JSON or session cookie"
            textSize = 14f
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
            minLines = 3
            maxLines = 6
            setTextColor(ink)
            setHintTextColor(muted)
            background = rounded(surface, 14)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        appStatePanel.addView(cookieInput, LinearLayout.LayoutParams(-1, dp(112)))

        val status = label(
            "Your session is checked on this device and saved securely after successful validation.",
            12, muted, false
        ).apply {
            setPadding(0, dp(12), 0, dp(12))
        }
        appStatePanel.addView(status)

        val signIn = actionButton("Connect with AppState")
        appStatePanel.addView(signIn, LinearLayout.LayoutParams(-1, dp(48)))
        signIn.setOnClickListener {
            val cookieValue = cookieInput.text.toString().trim()
            if (cookieValue.isBlank()) {
                status.text = "Paste your AppState or session cookie to continue."
                return@setOnClickListener
            }
            signIn.isEnabled = false
            signIn.text = "Connecting…"
            status.text = "Validating your session…"
            io.execute {
                try {
                    val loginPayload = JSONObject()
                    if (cookieValue.startsWith("[")) {
                        // Preserve AppState cookie metadata (domain/path/expiry) instead of
                        // mis-sending a JSON array as one malformed Cookie header value.
                        val parsed = JSONArray(cookieValue)
                        if (parsed.length() == 0) throw IOException("AppState is empty")
                        loginPayload.put("appState", parsed)
                    } else {
                        loginPayload.put("cookie", cookieValue)
                    }
                    val result = FcaBridgeClient.call("login", loginPayload)
                    val cookie = result.optString("cookie")
                    val userId = result.optString("userId")
                    if (cookie.isBlank() || userId.isBlank()) throw IOException("Login did not return a reusable session")
                    SessionVault.save(this, cookie, userId)
                    handler.post {
                        cookieInput.setText("")
                        syncFacebookCookies(cookie)
                        sessionUserId = userId
                        resumeE2EE(cookie, userId)
                        latestEventId = 0L
                        notificationEvents.clear()
                foregroundNotifiedEvents.clear()
                        showChats()
                        startPolling()
                    }
                } catch (error: Exception) {
                    handler.post {
                        signIn.isEnabled = true
                        signIn.text = "Connect with AppState"
                        status.text = safeMessage(error).replace("FCA", "messaging service", ignoreCase = true)
                    }
                }
            }
        }
        content.addView(appStatePanel)
        otherLoginToggle.setOnClickListener {
            val opening = appStatePanel.visibility != View.VISIBLE
            appStatePanel.visibility = if (opening) View.VISIBLE else View.GONE
            otherLoginToggle.text = if (opening) "Other login options  −" else "Other login options  +"
            otherLoginToggle.contentDescription = if (opening) "Hide other login options" else "Show other login options"
        }

        content.addView(label(
            "Independent client. Not affiliated with Meta. Only sign in with your own account and never share your session cookie.",
            11, muted, false
        ).apply {
            setPadding(0, dp(22), 0, 0)
        })
        val scroll = ScrollView(this).apply { addView(content) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun clearFacebookAuthenticationCookies() {
        val manager = CookieManager.getInstance()
        // Clear only the authenticated account session. Keep Facebook's persistent
        // device-recognition cookies (for example datr/sb) and WebStorage intact.
        listOf("c_user", "xs").forEach { name ->
            manager.setCookie(
                "https://www.facebook.com",
                "$name=; Max-Age=0; Domain=.facebook.com; Path=/; Secure"
            )
        }
        manager.flush()
        AppDebugLog.record("INFO", "BROWSER", "Cleared Facebook auth cookies; preserved device-recognition state")
    }

    private fun syncFacebookCookies(cookieHeader: String) {
        val manager = CookieManager.getInstance()
        manager.setAcceptCookie(true)
        cookieHeader.split(";").forEach { raw ->
            val pair = raw.trim()
            val separatorIndex = pair.indexOf('=')
            if (separatorIndex <= 0) return@forEach
            val name = pair.substring(0, separatorIndex).trim()
            if (name.isBlank()) return@forEach
            manager.setCookie("https://www.facebook.com", "$pair; Domain=.facebook.com; Path=/; Secure")
        }
        manager.flush()
    }

    private fun buildE2EECookieHeader(cookieHeader: String, userId: String): String =
        FacebookCookieUtils.buildE2EECookieHeader(cookieHeader, userId)

    private fun isAllowedFacebookLoginUrl(uri: Uri): Boolean {
        val host = uri.host?.lowercase().orEmpty()
        return uri.scheme.equals("https", ignoreCase = true) &&
            (host == "facebook.com" || host.endsWith(".facebook.com")) &&
            (uri.port == -1 || uri.port == 443) &&
            uri.userInfo == null
    }

    private fun showFacebookWebLogin() {
        currentScreen = "facebook-web-login"
        polling = false
        handler.removeCallbacks(eventPoll)
        root.animate().cancel()
        root.removeAllViews()
        root.alpha = 0.94f
        root.animate().alpha(1f).setDuration(170).start()
        root.addView(header("Facebook sign-in", null))

        val webView = WebView(this)
        loginWebView = webView
        CookieManager.getInstance().setAcceptCookie(true)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.loadsImagesAutomatically = true
        webView.settings.allowFileAccess = false
        webView.settings.allowContentAccess = false
        webView.settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        val status = label("Open Facebook and complete sign-in, including any CAPTCHA or checkpoint.", 12, muted, false)
        val loginFrame = FrameLayout(this)
        loginFrame.addView(webView, FrameLayout.LayoutParams(-1, -1))
        val loginLoadingOverlay = FrameLayout(this).apply {
            setBackgroundColor(page)
            isClickable = true
            isFocusable = true
            visibility = View.VISIBLE
        }
        val loginLoadingContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        loginLoadingContent.addView(ProgressBar(this).apply { isIndeterminate = true },
            LinearLayout.LayoutParams(dp(42), dp(42)).apply { bottomMargin = dp(14) })
        loginLoadingContent.addView(label("Loading Facebook…", 14, ink, true))
        loginLoadingOverlay.addView(loginLoadingContent, FrameLayout.LayoutParams(-1, -1))
        loginFrame.addView(loginLoadingOverlay, FrameLayout.LayoutParams(-1, -1))
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: android.webkit.WebResourceRequest
            ): Boolean = !isAllowedFacebookLoginUrl(request.url)

            @Suppress("DEPRECATION")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                !isAllowedFacebookLoginUrl(Uri.parse(url))

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                loginLoadingOverlay.visibility = View.VISIBLE
                super.onPageStarted(view, url, favicon)
            }

            override fun onPageFinished(view: WebView, url: String) {
                loginLoadingOverlay.visibility = View.GONE
                status.text = if (url.contains("checkpoint", ignoreCase = true) || url.contains("two_factor", ignoreCase = true)) {
                    "Facebook security check detected. Complete it manually, then tap Continue."
                } else {
                    "Finish signing in on Facebook. When your account is open, tap Continue."
                }
            }
        }
        root.addView(loginFrame, LinearLayout.LayoutParams(-1, 0, 1f))
        webView.loadUrl("https://www.facebook.com/login/")

        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(16))
            setBackgroundColor(page)
        }
        footer.addView(status, LinearLayout.LayoutParams(-1, -2))
        val continueButton = actionButton("Continue to OmegA Messenger")
        footer.addView(continueButton, LinearLayout.LayoutParams(-1, dp(50)))
        continueButton.setOnClickListener {
            val cookie = CookieManager.getInstance().getCookie("https://www.facebook.com").orEmpty()
            val cookieUid = Regex("""(?:^|;\s*)c_user=([^;]+)""").find(cookie)?.groupValues?.getOrNull(1).orEmpty()
            val hasSession = cookieUid.isNotBlank() && Regex("""(?:^|;\s*)xs=([^;]+)""").containsMatchIn(cookie)
            if (!hasSession) {
                status.text = "Facebook session is not ready yet. Complete the login/checkpoint and try again."
                return@setOnClickListener
            }
            continueButton.isEnabled = false
            continueButton.text = "Connecting…"
            status.text = "Validating your Facebook session… "
            CookieManager.getInstance().flush()
            io.execute {
                try {
                    val result = FcaBridgeClient.call("login", JSONObject().put("cookie", cookie), 90_000)
                    val userId = result.optString("userId").trim()
                    val savedCookie = result.optString("cookie").ifBlank { cookie }
                    if (userId.isBlank()) throw IOException("Facebook login did not return a valid account ID")
                    if (userId != cookieUid) throw IOException("Facebook session identity did not match the signed-in account")
                    SessionVault.save(this, savedCookie, userId)
                    handler.post {
                        loginWebView?.stopLoading()
                        loginWebView?.destroy()
                        loginWebView = null
                        // Keep the shared WebView cookie jar so Facebook browser and
                        // native FCA inbox remain signed in to the same account.
                        syncFacebookCookies(savedCookie)
                        sessionUserId = userId
                        resumeE2EE(savedCookie, userId)
                        latestEventId = 0L
                        notificationEvents.clear()
                foregroundNotifiedEvents.clear()
                        showChats()
                        startPolling()
                    }
                } catch (error: Exception) {
                    handler.post {
                        continueButton.isEnabled = true
                        continueButton.text = "Continue to OmegA Messenger"
                        status.text = safeMessage(error)
                    }
                }
            }
        }
        root.addView(footer, LinearLayout.LayoutParams(-1, -2))
    }

    private fun cacheChatsScreenIfVisible() {
        if (currentScreen == "chats" && cachedChatsScreenChildren == null) {
            cachedChatsScreenChildren = (0 until root.childCount).map { root.getChildAt(it) }
        }
    }

    private fun showChats(folder: String = "INBOX", onThreadsLoaded: (() -> Unit)? = null) {
        val previousScreen = currentScreen
        val previousFolder = currentFolder
        saveConversationPosition()
        currentScreen = "chats"
        currentFolder = folder
        if (folder != previousFolder || previousScreen == "loading") threadVisibleLimit = 0
        threadLoadError = null
        threadNextCursor = null
        threadHasMore = false
        threadLoadMoreInFlight = false
        threadListGeneration++
        selectedThreadId = ""
        selectedThreadIsNewConversation = false
        conversationStatusLabel = null
        conversationPresenceDot = null
        root.animate().cancel()
        val cachedChildren = if (folder == previousFolder && previousScreen != "loading") cachedChatsScreenChildren else null
        if (cachedChildren != null) {
            root.removeAllViews()
            cachedChildren.forEach { child ->
                (child.parent as? ViewGroup)?.removeView(child)
                root.addView(child)
            }
            cachedChatsScreenChildren = null
            root.alpha = 1f
            messageListContainer = null
            messageScroll = null
            composer = null
            refreshThreads(onThreadsLoaded)
            return
        }
        cachedChatsScreenChildren = null
        root.removeAllViews()
        root.alpha = 1f

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(14), dp(16), dp(12))
        }
        val brandTitle = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        brandTitle.addView(label("OmegA", 27, Color.rgb(42, 157, 255), true))
        brandTitle.addView(label(" messenger", 27, ink, true))
        top.addView(brandTitle, LinearLayout.LayoutParams(0, -2, 1f))
        val facebook = label("f", 29, Color.rgb(24, 119, 242), true).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            background = rounded(surface, 16)
            setOnClickListener { showInAppBrowser("https://www.facebook.com/", "Facebook") }
            isClickable = true
            isFocusable = true
            contentDescription = "Open Facebook browser"
        }
        top.addView(facebook, LinearLayout.LayoutParams(dp(40), dp(40)).apply { leftMargin = dp(6) })
        val compose = label("✎", 23, ink, true).apply {
            gravity = Gravity.CENTER
            background = rounded(surface, 16)
            setOnClickListener { showNewMessageDialog() }
            isClickable = true
            isFocusable = true
            contentDescription = "New message"
        }
        top.addView(compose, LinearLayout.LayoutParams(dp(40), dp(40)).apply { leftMargin = dp(6) })
        val group = label("＋", 22, ink, true).apply {
            gravity = Gravity.CENTER
            background = rounded(surface, 16)
            setOnClickListener { showNewGroupDialog() }
            isClickable = true
            contentDescription = "Create group"
        }
        top.addView(group, LinearLayout.LayoutParams(dp(40), dp(40)).apply { leftMargin = dp(6) })
        if (isChatHeadWindow) {
            val minimize = premiumIconButton("–", "Minimize Chat Head", 42, false)
            top.addView(minimize, LinearLayout.LayoutParams(dp(38), dp(42)).apply { leftMargin = dp(4) })
            minimize.setOnClickListener { finishChatHeadWindow(removeBubble = false) }
            val close = premiumIconButton("×", "Close Chat Head", 42, false)
            top.addView(close, LinearLayout.LayoutParams(dp(38), dp(42)).apply { leftMargin = dp(4) })
            close.setOnClickListener { finishChatHeadWindow(removeBubble = true) }
        }
        root.addView(top)

        val search = EditText(this).apply {
            hint = "⌕  Search"
            textSize = 16f
            setSingleLine(true)
            setTextColor(ink)
            setHintTextColor(muted)
            background = rounded(surface, 28)
            setPadding(dp(18), 0, dp(18), 0)
            elevation = dp(1).toFloat()
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    searchQuery = s?.toString()?.trim().orEmpty()
                    searchRequestId++
                    remoteSearchResults = null
                    renderThreadRows()
                    searchRunnable?.let { handler.removeCallbacks(it) }
                    val query = searchQuery
                    if (query.length >= 2) {
                        val requestId = searchRequestId
                        val task = Runnable {
                            io.execute {
                                try {
                                    val result = FcaBridgeClient.call("searchThreads", JSONObject().put("query", query), 60000)
                                    val found = result.optJSONArray("threads") ?: JSONArray()
                                    handler.post {
                                        if (currentScreen == "chats" && searchQuery == query && searchRequestId == requestId) {
                                            remoteSearchResults = found
                                            renderThreadRows()
                                        }
                                    }
                                } catch (error: Exception) {
                                    handler.post {
                                        if (currentScreen == "chats" && searchQuery == query && searchRequestId == requestId) {
                                            toast("Search failed: ${safeMessage(error)}")
                                        }
                                    }
                                }
                            }
                        }
                        searchRunnable = task
                        handler.postDelayed(task, 450)
                    }
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        root.addView(search, LinearLayout.LayoutParams(-1, dp(48)).apply {
            setMargins(dp(16), dp(8), dp(16), dp(14))
        })

        val folders = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(12), dp(10))
        }
        listOf("INBOX" to "Chats", "ARCHIVED" to "Archived", "PENDING" to "Requests", "OTHER" to "Other").forEach { (key, title) ->
            val selected = currentFolder == key
            val chip = TextView(this).apply {
                text = title
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(if (selected) Color.WHITE else ink)
                background = selectableBackground(rounded(if (selected) blue else surface, 22), 22)
                setPadding(dp(16), dp(8), dp(16), dp(8))
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                setOnClickListener { showChats(key) }
                isClickable = true
            }
            folders.addView(chip, LinearLayout.LayoutParams(-2, dp(38)).apply { setMargins(dp(4), 0, dp(4), 0) })
        }
        root.addView(folders)

        threadRefreshIndicator = FrameLayout(this).apply {
            visibility = View.GONE
            addView(ProgressBar(this@MainActivity).apply {
                isIndeterminate = true
                indeterminateDrawable?.setTint(blue)
                contentDescription = "Refreshing conversations"
            }, FrameLayout.LayoutParams(dp(42), dp(42), Gravity.CENTER))
        }
        root.addView(threadRefreshIndicator, LinearLayout.LayoutParams(-1, dp(50)))

        val listHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(4), dp(18), dp(8))
        }
        listHeader.addView(label(if (currentFolder == "PENDING") "Message requests" else "Chats", 19, ink, true),
            LinearLayout.LayoutParams(0, -2, 1f))
        val markAll = actionButton("Mark all as read").apply {
            textSize = 12f
            minHeight = dp(36)
            minimumHeight = dp(36)
            setPadding(dp(10), 0, dp(10), 0)
        }
        markAll.setOnClickListener {
            markAll.isEnabled = false
            markAll.text = "Marking…"
            io.execute {
                try {
                    FcaBridgeClient.call("markReadAll", JSONObject(), 60000)
                    handler.post { toast("All conversations marked as read"); refreshThreads() }
                } catch (error: Exception) {
                    handler.post { toast("Could not mark all as read: " + safeMessage(error)) }
                } finally {
                    handler.post { markAll.isEnabled = true; markAll.text = "Mark all as read" }
                }
            }
        }
        listHeader.addView(markAll, LinearLayout.LayoutParams(-2, dp(36)))
        root.addView(listHeader)

        val scroll = object : ScrollView(this) {
            private var pullStartY = 0f
            private var pullStartX = 0f
            private var trackingPull = false
            private var refreshInProgress = false

            override fun onInterceptTouchEvent(event: android.view.MotionEvent): Boolean {
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        pullStartY = event.y
                        pullStartX = event.x
                        trackingPull = false
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val distance = event.y - pullStartY
                        val horizontal = kotlin.math.abs(event.x - pullStartX)
                        if (scrollY <= 0 && distance > dp(12) && distance > horizontal * 1.15f) {
                            trackingPull = true
                            return true
                        }
                    }
                }
                return if (trackingPull) true else super.onInterceptTouchEvent(event)
            }

            override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
                val wasTrackingPull = trackingPull
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val distance = event.y - pullStartY
                        if (trackingPull && distance > dp(12)) {
                            threadRefreshIndicator?.visibility = View.VISIBLE
                        }
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        val distance = event.y - pullStartY
                        if (trackingPull && distance >= dp(72) && !refreshInProgress) {
                            refreshInProgress = true
                            threadRefreshIndicator?.visibility = View.VISIBLE
                            refreshThreads {
                                refreshInProgress = false
                                threadRefreshIndicator?.visibility = View.GONE
                            }
                        } else {
                            threadRefreshIndicator?.visibility = View.GONE
                        }
                        trackingPull = false
                        pullStartY = 0f
                        pullStartX = 0f
                    }
                    android.view.MotionEvent.ACTION_CANCEL -> {
                        trackingPull = false
                        pullStartY = 0f
                        pullStartX = 0f
                        threadRefreshIndicator?.visibility = View.GONE
                    }
                }
                return if (wasTrackingPull) true else super.onTouchEvent(event)
            }
        }.apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        threadListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, dp(14), dp(12))
        }
        scroll.addView(threadListContainer)
        threadListScroll = scroll
        scroll.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            val content = scroll.getChildAt(0)
            // Start the next request close to the end of the conversation list.
            if (content != null && scrollY + scroll.height >= content.height - dp(180)) {
                loadMoreThreads()
            }
        }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(bottomBar())

        // Paint only the first adaptive page from the encrypted cache. Keep the
        // remaining cached rows on disk; cursor paging reveals them from the server
        // as the user scrolls instead of building a huge inbox view on first open.
        val cachedThreads = ThreadCache.load(this, sessionUserId, currentFolder) ?: JSONArray()
        val initialPageSize = calculateThreadPageSize()
        if (threadVisibleLimit <= 0) threadVisibleLimit = initialPageSize
        threadItems = JSONArray()
        for (index in 0 until minOf(cachedThreads.length(), initialPageSize)) {
            cachedThreads.optJSONObject(index)?.let { threadItems.put(JSONObject(it.toString())) }
        }
        threadNextCursor = threadCursorFromRows(threadItems)
        threadHasMore = cachedThreads.length() > threadItems.length()
        renderThreadRows()
        refreshThreads(onThreadsLoaded)
    }

    private fun scheduleEventDrivenInboxRefresh(minDelayMs: Long = 1_500L) {
        if (currentScreen == "conversation" || sessionUserId.isBlank() || eventDrivenInboxRefreshScheduled) return
        val elapsed = System.currentTimeMillis() - lastEventDrivenInboxRefreshAt
        val cooldown = (15_000L - elapsed).coerceAtLeast(0L)
        eventDrivenInboxRefreshScheduled = true
        handler.postDelayed(eventDrivenInboxRefreshTask, maxOf(minDelayMs, cooldown))
    }

    // Size each inbox page from the available app window plus a prefetch buffer.
    // This adapts to screen height instead of assuming a fixed conversation count.
    private fun calculateThreadPageSize(): Int {
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val windowHeightPx = root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val windowHeightDp = (windowHeightPx / density).toInt()
        val visibleEstimate = ((windowHeightDp - 170).coerceAtLeast(280) / 70f).toInt().coerceAtLeast(1)
        // Match Messenger: fetch only the rows that fit this app window.
        // The next page is requested from the conversation-list scroll position.
        return visibleEstimate.coerceIn(6, 24)
    }

    private fun refreshThreads(onComplete: (() -> Unit)? = null) {
        if (currentScreen != "chats") {
            onComplete?.invoke()
            return
        }
        if (eventDrivenInboxRefreshScheduled) {
            handler.removeCallbacks(eventDrivenInboxRefreshTask)
            eventDrivenInboxRefreshScheduled = false
        }
        if (sessionUserId.isBlank()) {
            onComplete?.invoke()
            return
        }
        if (!threadRefreshInFlight.compareAndSet(false, true)) {
            threadRefreshQueued = true
            if (onComplete != null) threadRefreshCallbacks.add(onComplete)
            return
        }
        val requestedFolder = currentFolder
        val requestedUser = sessionUserId
        val pageLimit = calculateThreadPageSize()
        threadIo.execute {
            try {
                // Navigation can happen after this request was queued. Do not let
                // an off-screen inbox request occupy the shared message I/O executor.
                if (sessionUserId != requestedUser || currentScreen != "chats" || currentFolder != requestedFolder) {
                    handler.post { finishThreadRefresh(onComplete) }
                    return@execute
                }
                // Paint the last encrypted snapshot first. The disk cache is
                // account-encrypted and can render while FCA/MQTT/E2EE reconnect.
                val cachedSnapshot = try {
                    ThreadCache.load(this, requestedUser, requestedFolder)
                } catch (_: Exception) {
                    null
                }
                if (cachedSnapshot != null && cachedSnapshot.length() > 0) {
                    val cachedForUi = JSONArray(cachedSnapshot.toString())
                    handler.post {
                        if (sessionUserId == requestedUser && currentScreen == "chats" &&
                            currentFolder == requestedFolder && threadItems.length() == 0) {
                            threadItems = cachedForUi
                            threadHasMore = threadHasMore || cachedForUi.length() > threadVisibleLimit
                            renderThreadRows()
                        }
                    }
                }

                val result = FcaBridgeClient.call(
                    "threads",
                    JSONObject().put("limit", pageLimit).put("folder", requestedFolder),
                    75_000
                )
                val fetched = result.optJSONArray("threads") ?: JSONArray()
                if (requestedFolder == "INBOX" && fetched.length() > 0) {
                    val muteThreadIds = (0 until fetched.length()).mapNotNull { index ->
                        fetched.optJSONObject(index)?.let { row ->
                            row.optString("threadID").ifBlank { row.optString("threadId") }
                                .takeIf { it.isNotBlank() && it != "null" }
                        }
                    }
                    NotificationMuteSync.refresh(this, requestedUser, muteThreadIds)
                }
                val encryptedThreads = if (requestedFolder == "INBOX") {
                    E2EEBridgeManager.getE2EEThreads(requestedUser)
                } else {
                    "[]"
                }
                // Cached E2EE metadata is independent of the live Noise socket.
                // Merge it before the live local-sync snapshot so names/photos
                // remain visible while the encrypted transport is reconnecting.
                var items = if (requestedFolder == "INBOX" && cachedSnapshot != null) {
                    mergeE2EEThreads(fetched, cachedSnapshot.toString())
                } else {
                    JSONArray(fetched.toString())
                }
                items = mergeE2EEThreads(items, encryptedThreads)
                val encryptedAdded = (items.length() - fetched.length()).coerceAtLeast(0)
                val nativeEncryptedCount = try { JSONArray(encryptedThreads).length() } catch (_: Exception) { 0 }
                AppDebugLog.record(
                    "INFO", "INBOX",
                    "Native Messenger local-sync E2EE threads=$nativeEncryptedCount; newly merged=$encryptedAdded"
                )
                val fetchedGroups = countGroupThreads(fetched)
                val fetchedDirect = fetched.length() - fetchedGroups
                val mergedGroups = countGroupThreads(items)
                val mergedDirect = items.length() - mergedGroups
                if (requestedFolder == "INBOX" && countDirectThreads(items) == 0) {
                    val cachedDirect = cachedSnapshot?.let { countDirectThreads(it) } ?: 0
                    if (cachedSnapshot != null && cachedDirect > 0) {
                        items = mergeCachedDirectThreads(items, cachedSnapshot)
                        AppDebugLog.record(
                            "WARN", "INBOX",
                            "Facebook returned ${fetched.length()} threads (groups=$fetchedGroups, direct=0); preserved $cachedDirect cached direct conversations"
                        )
                    } else {
                        AppDebugLog.record(
                            "WARN", "INBOX",
                            "Facebook returned ${fetched.length()} threads (groups=$fetchedGroups, direct=0); no cached direct conversations available"
                        )
                    }
                } else {
                    AppDebugLog.record(
                        "INFO", "INBOX",
                        "Facebook returned ${fetched.length()} threads (groups=$fetchedGroups, direct=$fetchedDirect); " +
                            "merged inbox=${items.length()} (groups=$mergedGroups, direct=$mergedDirect)"
                    )
                }
                handler.post {
                    if (sessionUserId == requestedUser && currentScreen == "chats" && currentFolder == requestedFolder) {
                        // Keep older pages already appended by scrolling when refreshing page one.
                        val previouslyLoaded = JSONArray(threadItems.toString())
                        val previousCursor = threadNextCursor
                        val previousHasMore = threadHasMore
                        val preserveOlderCursor = previousHasMore && previousCursor != null &&
                            previouslyLoaded.length() > fetched.length()
                        val refreshedItems = mergeThreadPages(items, previouslyLoaded)
                        threadItems = refreshedItems
                        val serverCursor = result.optLong("nextCursor").takeIf { it > 0L }
                        val fallbackCursor = threadCursorFromRows(fetched)
                        val serverHasMore = result.optBoolean("hasMore", false) || fetched.length() >= pageLimit
                        if (preserveOlderCursor) {
                            threadNextCursor = previousCursor
                            threadHasMore = true
                        } else {
                            threadNextCursor = serverCursor ?: if (serverHasMore) fallbackCursor else null
                            threadHasMore = serverHasMore && threadNextCursor != null
                        }
                        // Keep local-sync E2EE rows cached, but reveal them page by page.
                        threadHasMore = threadHasMore || threadItems.length() > threadVisibleLimit
                        AppDebugLog.record(
                            "INFO", "INBOX",
                            "Pagination ready: rows=${fetched.length()}, retained=${threadItems.length()}, " +
                                "pages=${result.optInt("pages", 0)}, hasMore=$threadHasMore, cursor=${threadNextCursor != null}"
                        )
                        threadLoadError = null
                        renderThreadRows()
                        val cacheSnapshot = JSONArray(refreshedItems.toString())
                        threadIo.execute {
                            try { ThreadCache.save(this, requestedUser, requestedFolder, cacheSnapshot) }
                            catch (error: Exception) {
                                AppDebugLog.record("WARN", "INBOX", "Merged inbox cache save failed: " + safeMessage(error).take(120))
                            }
                        }
                        if (requestedFolder == "INBOX") enrichInboxThreadProfiles(requestedUser, requestedFolder, refreshedItems)
                    } else if (requestedFolder == "INBOX") {
                        enrichInboxThreadProfiles(requestedUser, requestedFolder, items)
                    }
                    finishThreadRefresh(onComplete)
                }
            } catch (error: Exception) {
                handler.post {
                    if (sessionUserId == requestedUser && currentScreen == "chats" &&
                        currentFolder == requestedFolder && threadItems.length() == 0) {
                        threadLoadError = "Could not load conversations. Check your connection and pull down to retry."
                        renderThreadRows()
                        toast("Could not load conversations: ${safeMessage(error)}")
                    }
                    finishThreadRefresh(onComplete)
                }
            }
        }
    }

    private fun isGroupThread(thread: JSONObject): Boolean {
        val participants = thread.optJSONArray("participants") ?: JSONArray()
        val threadId = thread.optString("threadID", thread.optString("threadId", thread.optString("id")))
        val listedType = thread.optInt("threadType", thread.optInt("thread_type", thread.optInt("type", 0)))
        val threadType = effectiveThreadType(threadId, listedType)
        return thread.optBoolean("isGroup", false) ||
            threadType == 2 ||
            E2EEBridgeManager.isGroupThreadType(threadType) ||
            participants.length() > 2
    }

    private fun refreshE2EEInboxSnapshot() {
        val userId = sessionUserId
        if (userId.isBlank() || currentScreen != "chats" || currentFolder != "INBOX") return
        threadIo.execute {
            val encrypted = E2EEBridgeManager.getE2EEThreads(userId)
            handler.post {
                if (sessionUserId != userId || currentScreen != "chats" || currentFolder != "INBOX") return@post
                val merged = mergeE2EEThreads(threadItems, encrypted)
                if (merged.toString() == threadItems.toString()) return@post
                threadItems = merged
                threadHasMore = threadHasMore || merged.length() > threadVisibleLimit
                renderThreadRows()
                val snapshot = JSONArray(merged.toString())
                threadIo.execute {
                    try { ThreadCache.save(this, userId, "INBOX", snapshot) }
                    catch (error: Exception) {
                        AppDebugLog.record("WARN", "INBOX", "Encrypted inbox snapshot save failed: " + safeMessage(error).take(120))
                    }
                }
            }
        }
    }

    private fun countGroupThreads(items: JSONArray): Int {
        var count = 0
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            if (isGroupThread(item)) count++
        }
        return count
    }

    private fun countDirectThreads(items: JSONArray): Int = items.length() - countGroupThreads(items)

    private fun mergeCachedDirectThreads(fresh: JSONArray, cached: JSONArray): JSONArray {
        val merged = JSONArray()
        val seen = mutableSetOf<String>()
        for (index in 0 until fresh.length()) {
            val item = fresh.optJSONObject(index) ?: continue
            val id = item.optString("threadID")
            if (id.isBlank() || id == "null" || !seen.add(id)) continue
            merged.put(JSONObject(item.toString()))
        }
        for (index in 0 until cached.length()) {
            val item = cached.optJSONObject(index) ?: continue
            if (isGroupThread(item)) continue
            val id = item.optString("threadID")
            if (id.isBlank() || id == "null" || !seen.add(id)) continue
            merged.put(JSONObject(item.toString()))
        }
        return merged
    }

    private fun mergeE2EEThreads(fresh: JSONArray, rawThreads: String): JSONArray {
        val byId = linkedMapOf<String, JSONObject>()
        for (index in 0 until fresh.length()) {
            val item = fresh.optJSONObject(index) ?: continue
            val id = item.optString("threadID", item.optString("threadId", item.optString("id")))
            if (id.isNotBlank() && id != "null") byId[id] = JSONObject(item.toString())
        }
        val encrypted = try { JSONArray(rawThreads) } catch (_: Exception) { JSONArray() }
        for (index in 0 until encrypted.length()) {
            val source = encrypted.optJSONObject(index) ?: continue
            val id = source.optString("id").ifBlank { source.optString("threadID") }.trim()
            val type = source.optInt("type", source.optInt("threadType", source.optInt("thread_type", 0)))
            if (id.isBlank() || id == "null" || !E2EEBridgeManager.isE2EEThreadType(type)) continue
            val isGroup = E2EEBridgeManager.isGroupThreadType(type)
            val sourceName = source.optString("name").trim()
            val sourceSnippet = source.optString("snippet").trim()
            val serverThreadKey = source.optString("serverThreadKey").trim().ifBlank { id }
            val sourceParticipants = try { JSONArray(source.optJSONArray("participants")?.toString() ?: "[]") } catch (_: Exception) { JSONArray() }
            val rawTimestamp = source.optLong(
                "lastActivityTimestampMs",
                source.optLong("timestamp", source.optLong("lastMessageTimestamp", 0L))
            )
            val timestamp = if (rawTimestamp in 1 until 1_000_000_000_000L) rawTimestamp * 1000L else rawTimestamp
            // E2EE hybrid JIDs and Facebook inbox thread keys can be different IDs.
            // Match both identities so the normal inbox participant/avatar metadata is retained.
            val existingEntry = byId.entries.firstOrNull { (key, row) ->
                key == id || row.optString("threadID") == id ||
                    (serverThreadKey.isNotBlank() &&
                        (row.optString("threadID") == serverThreadKey ||
                            row.optString("serverThreadKey") == serverThreadKey))
            }
            val existingKey = existingEntry?.key
            val existing = existingEntry?.value
            if (existing != null) {
                if (existingKey != null && existingKey != id) byId.remove(existingKey)
                existing.put("threadID", id)
                existing.put("isE2EE", true)
                existing.put("threadType", type)
                existing.put("serverThreadKey", serverThreadKey)
                existing.put("isGroup", isGroup)
                val existingName = existing.optString("name").trim()
                val sourceDisplayName = sourceName.takeUnless { isEncryptedPlaceholderName(it) }.orEmpty()
                val participantDisplayName = participantTitle(sourceParticipants).takeUnless { it == "Messenger conversation" }.orEmpty()
                val isFallbackName = existingName.isBlank() || isEncryptedPlaceholderName(existingName)
                val resolvedDisplayName = sourceDisplayName.ifBlank { participantDisplayName }
                if (resolvedDisplayName.isNotBlank() && isFallbackName) existing.put("name", resolvedDisplayName)
                val existingParticipants = existing.optJSONArray("participants") ?: JSONArray()
                val hasFakeParticipant = existingParticipants.length() == 1 &&
                    participantId(existingParticipants.optJSONObject(0) ?: JSONObject()) == id
                if (sourceParticipants.length() > 0) {
                    // Drop only the synthetic thread-as-user row; preserve every real participant.
                    val participantBase = if (hasFakeParticipant) JSONArray() else existingParticipants
                    // Merge by participant ID instead of replacing/ignoring one source.
                    // FCA rows often have avatar URLs while E2EE rows carry the resolved name.
                    val mergedParticipants = mergeParticipantRecords(participantBase, sourceParticipants)
                    existing.put("participants", mergedParticipants)
                    val participantIDs = JSONArray()
                    for (participantIndex in 0 until mergedParticipants.length()) {
                        val participant = mergedParticipants.optJSONObject(participantIndex) ?: continue
                        val participantID = participantId(participant)
                        if (participantID.isNotBlank() && participantID != "null") participantIDs.put(participantID)
                    }
                    existing.put("participantIDs", participantIDs)
                }
                val existingTimestampRaw = maxOf(
                    existing.optLong("lastMessageTimestamp", 0L),
                    existing.optLong("timestamp", 0L),
                    existing.optLong("lastMessageTime", 0L),
                    existing.optLong("updatedTime", 0L),
                    existing.optLong("snippetTimestamp", 0L),
                    existing.optJSONObject("lastMessage")?.optLong("timestamp", 0L) ?: 0L
                )
                val existingTimestamp = if (existingTimestampRaw in 1 until 1_000_000_000_000L) {
                    existingTimestampRaw * 1000L
                } else existingTimestampRaw
                val currentSnippet = existing.optString("snippet").trim()
                val isPlaceholderSnippet = currentSnippet.isBlank() ||
                    currentSnippet.equals("End-to-end encrypted conversation", true)
                // A newer E2EE snapshot must replace an older preview; a delayed snapshot
                // must never roll a row back to an older message.
                if (sourceSnippet.isNotBlank() && !sourceSnippet.equals("End-to-end encrypted conversation", true) &&
                    (isPlaceholderSnippet || timestamp > existingTimestamp)) {
                    existing.put("snippet", sourceSnippet)
                }
                if (timestamp > existingTimestamp) {
                    existing.put("timestamp", timestamp)
                    existing.put("lastMessageTimestamp", timestamp)
                }
                continue
            }
            val participantDisplayName = participantTitle(sourceParticipants).takeUnless { it == "Messenger conversation" }.orEmpty()
            val displayName = sourceName.takeUnless { isEncryptedPlaceholderName(it) }.orEmpty()
                .ifBlank { participantDisplayName }
                .ifBlank { if (isGroup) "Encrypted group · ${id.takeLast(4)}" else "Encrypted chat · ${id.takeLast(4)}" }
            val participants = sourceParticipants
            val participantIDs = JSONArray()
            for (participantIndex in 0 until participants.length()) {
                val participant = participants.optJSONObject(participantIndex) ?: continue
                val participantID = participant.optString("userID").ifBlank { participant.optString("contactID") }
                if (participantID.isNotBlank() && participantID != "null") participantIDs.put(participantID)
            }
            val row = JSONObject()
                .put("threadID", id)
                .put("serverThreadKey", serverThreadKey)
                .put("name", displayName)
                .put("isGroup", isGroup)
                .put("threadType", type)
                .put("isE2EE", true)
                .put("timestamp", timestamp)
                .put("lastMessageTimestamp", timestamp)
                .put("snippet", sourceSnippet.ifBlank { "End-to-end encrypted conversation" })
                .put("participants", participants)
                .put("participantIDs", participantIDs)
                .put("unreadCount", 0)
                .put("folder", "INBOX")
            byId[id] = row
        }
        val ordered = byId.values.sortedByDescending { threadTimestampMillis(it) }
        val merged = JSONArray()
        ordered.forEach { merged.put(it) }
        return merged
    }

    private fun participantId(participant: JSONObject): String =
        participant.optString("userID")
            .ifBlank { participant.optString("userId") }
            .ifBlank { participant.optString("id") }
            .ifBlank { participant.optString("contactID") }
            .ifBlank { participant.optString("contactId") }

    private fun mergeParticipantRecords(primary: JSONArray, incoming: JSONArray): JSONArray {
        val merged = JSONArray()
        val indexes = linkedMapOf<String, Int>()
        for (index in 0 until primary.length()) {
            val person = primary.optJSONObject(index) ?: continue
            val copy = JSONObject(person.toString())
            val id = participantId(copy)
            if (id.isNotBlank()) indexes[id] = merged.length()
            merged.put(copy)
        }
        for (index in 0 until incoming.length()) {
            val person = incoming.optJSONObject(index) ?: continue
            val id = participantId(person)
            val existingIndex = indexes[id]
            if (id.isBlank() || existingIndex == null) {
                if (id.isNotBlank()) indexes[id] = merged.length()
                merged.put(JSONObject(person.toString()))
                continue
            }
            val target = merged.optJSONObject(existingIndex) ?: continue
            val keys = person.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = person.opt(key)
                if (value == null || value == JSONObject.NULL) continue
                val incomingText = value.toString().trim()
                if (incomingText.isBlank() || incomingText == "null") continue
                val current = target.opt(key)
                val currentText = current?.toString()?.trim().orEmpty()
                val isPhotoField = key in setOf("profilePicture", "thumbSrc", "profileUrl", "avatarUrl", "imageSrc", "photoUrl")
                val isNameField = key in setOf("name", "fullName", "firstName", "displayName")
                val currentIsPlaceholder = currentText.isBlank() || currentText.equals("Facebook user", true) ||
                    currentText.equals("Messenger conversation", true) || currentText.equals("Conversation Messenger", true)
                val shouldFill = current == null || current == JSONObject.NULL || currentText.isBlank() ||
                    (isNameField && currentIsPlaceholder && !incomingText.equals("Facebook user", true)) ||
                    (isPhotoField && !currentText.startsWith("http", true) && incomingText.startsWith("http", true))
                if (shouldFill) target.put(key, value)
            }
        }
        return merged
    }

    private fun enrichInboxThreadProfiles(userId: String, folder: String, snapshot: JSONArray) {
        if (userId.isBlank() || folder != "INBOX") return
        val source = try { JSONArray(snapshot.toString()) } catch (_: Exception) { return }
        profileIo.execute {
            try {
                val ids = linkedSetOf<String>()
                for (threadIndex in 0 until source.length()) {
                    val thread = source.optJSONObject(threadIndex) ?: continue
                    val participants = thread.optJSONArray("participants") ?: JSONArray()
                    val currentName = thread.optString("name")
                    val needsName = currentName.isBlank() || isEncryptedPlaceholderName(currentName) ||
                        currentName.equals("Facebook user", true)
                    val needsAvatar = !isGroupThread(thread) && !thread.optString("imageSrc").startsWith("http", true) &&
                        participantAvatar(participants).isBlank()
                    if (!needsName && !needsAvatar) continue
                    for (participantIndex in 0 until participants.length()) {
                        val person = participants.optJSONObject(participantIndex) ?: continue
                        val id = participantId(person)
                        if (id.isBlank() || id == userId || !id.all { it.isDigit() }) continue
                        val name = person.optString("name").ifBlank { person.optString("fullName") }
                        val photo = listOf("profilePicture", "thumbSrc", "profileUrl", "avatarUrl", "imageSrc", "photoUrl")
                            .map { person.optString(it) }.firstOrNull { it.startsWith("http", true) }.orEmpty()
                        if ((needsName && (name.isBlank() || isEncryptedPlaceholderName(name) || name.equals("Facebook user", true))) ||
                            (needsAvatar && photo.isBlank())) ids.add(id)
                    }
                    if (!isGroupThread(thread)) {
                        val directId = thread.optString("threadID").ifBlank { thread.optString("threadId") }
                            .ifBlank { thread.optString("serverThreadKey") }
                        if (directId.isNotBlank() && directId != userId && directId.all { it.isDigit() }) ids.add(directId)
                    }
                }
                if (ids.isEmpty()) return@execute
                val lookupNow = System.currentTimeMillis()
                val lookupIds = synchronized(profileLookupLock) {
                    ids.take(200).filter { id ->
                        val key = "$userId:$id"
                        (profileLookupRetryAfter[key] ?: 0L) <= lookupNow && profileLookupInFlight.add(key)
                    }
                }
                if (lookupIds.isEmpty()) return@execute
                val response = try {
                    FcaBridgeClient.call("userInfo", JSONObject().put("userIds", JSONArray(lookupIds)), 25_000)
                } catch (error: Exception) {
                    synchronized(profileLookupLock) {
                        val retryAt = System.currentTimeMillis() + 30_000L
                        lookupIds.forEach { id ->
                            val key = "$userId:$id"
                            profileLookupInFlight.remove(key)
                            profileLookupRetryAfter[key] = retryAt
                        }
                    }
                    throw error
                }
                synchronized(profileLookupLock) {
                    val retryAt = System.currentTimeMillis() + 5 * 60_000L
                    lookupIds.forEach { id ->
                        val key = "$userId:$id"
                        profileLookupInFlight.remove(key)
                        profileLookupRetryAfter[key] = retryAt
                    }
                    if (profileLookupRetryAfter.size > 1000) {
                        profileLookupRetryAfter.entries.removeAll { it.value <= lookupNow }
                    }
                }
                val users = response.optJSONObject("users") ?: JSONObject()
                var changed = false
                var enriched = 0
                for (threadIndex in 0 until source.length()) {
                    val thread = source.optJSONObject(threadIndex) ?: continue
                    val participants = thread.optJSONArray("participants") ?: JSONArray()
                    val isGroup = isGroupThread(thread)
                    if (!isGroup) {
                        val directId = thread.optString("threadID").ifBlank { thread.optString("threadId") }
                            .ifBlank { thread.optString("serverThreadKey") }
                        val profile = users.optJSONObject(directId)
                        val hasParticipant = (0 until participants.length()).any { participantId(participants.optJSONObject(it) ?: JSONObject()) == directId }
                        if (profile != null && !hasParticipant && directId.isNotBlank() && directId != userId) {
                            val photo = profile.optString("thumbSrc").ifBlank { profile.optString("profileUrl") }
                            participants.put(JSONObject().put("userID", directId).put("name", profile.optString("name"))
                                .put("profilePicture", photo).put("thumbSrc", photo))
                            thread.put("participants", participants)
                            changed = true
                        }
                    }
                    for (participantIndex in 0 until participants.length()) {
                        val person = participants.optJSONObject(participantIndex) ?: continue
                        val profile = users.optJSONObject(participantId(person)) ?: continue
                        val name = profile.optString("name").ifBlank { profile.optString("fullName") }
                            .ifBlank { profile.optString("firstName") }.trim()
                        val photo = profile.optString("thumbSrc").ifBlank { profile.optString("profileUrl") }
                            .ifBlank { profile.optString("profilePicture") }.trim()
                        var personChanged = false
                        val current = person.optString("name").trim()
                        if (name.isNotBlank() && (current.isBlank() || current.equals("Facebook user", true) || isEncryptedPlaceholderName(current))) {
                            person.put("name", name); personChanged = true
                        }
                        val currentPhoto = listOf("profilePicture", "thumbSrc", "profileUrl", "avatarUrl", "imageSrc", "photoUrl")
                            .map { person.optString(it) }.firstOrNull { it.startsWith("http", true) }.orEmpty()
                        if (photo.startsWith("http", true) && currentPhoto.isBlank()) {
                            person.put("profilePicture", photo); person.put("thumbSrc", photo); personChanged = true
                        }
                        if (personChanged) { changed = true; enriched++ }
                    }
                    val title = thread.optString("name").trim()
                    if (title.isBlank() || isEncryptedPlaceholderName(title) || title.equals("Facebook user", true)) {
                        val resolved = participantTitle(participants)
                        if (resolved.isNotBlank() && resolved != "Messenger conversation") {
                            thread.put("name", resolved); changed = true
                        }
                    }
                    if (!isGroup && !thread.optString("imageSrc").startsWith("http", true)) {
                        val avatar = participantAvatar(participants)
                        if (avatar.startsWith("http", true)) { thread.put("imageSrc", avatar); changed = true }
                    }
                }
                if (!changed || sessionUserId != userId) return@execute
                AppDebugLog.record("INFO", "INBOX", "Resolved inbox participant profiles (updated=$enriched, lookedUp=${lookupIds.size})")
                handler.post {
                    if (sessionUserId == userId && currentScreen == "chats" && currentFolder == folder) {
                        val merged = mergeThreadPages(source, threadItems)
                        threadItems = merged
                        renderThreadRows()
                        val snapshot = JSONArray(merged.toString())
                        threadIo.execute {
                            try { ThreadCache.save(this, userId, folder, snapshot) }
                            catch (error: Exception) {
                                AppDebugLog.record("WARN", "INBOX", "Enriched inbox cache save failed: " + safeMessage(error).take(120))
                            }
                        }
                    }
                }
            } catch (error: Exception) {
                AppDebugLog.record("WARN", "INBOX", "Inbox profile enrichment unavailable: " + safeMessage(error).take(120))
            }
        }
    }

    private fun isConversationMuted(threadId: String): Boolean =
        NotificationMuteSync.isMuted(this, sessionUserId, threadId, findThread(threadId))

    private fun finishThreadRefresh(onComplete: (() -> Unit)?) {
        threadRefreshInFlight.set(false)
        onComplete?.invoke()
        val callbacks = threadRefreshCallbacks.toList()
        threadRefreshCallbacks.clear()
        callbacks.forEach { it.invoke() }
        // If an event arrived during the previous request, run one fresh fetch
        // after it completes instead of silently dropping the newer inbox state.
        if (threadRefreshQueued) {
            threadRefreshQueued = false
            if (sessionUserId.isNotBlank() && currentScreen == "chats") {
                scheduleEventDrivenInboxRefresh(1_500L)
            }
        }
    }

    private fun mergeThreadPages(primary: JSONArray, secondary: JSONArray): JSONArray {
        val byId = linkedMapOf<String, JSONObject>()
        fun threadId(row: JSONObject): String =
            row.optString("threadID").ifBlank { row.optString("threadId") }.ifBlank { row.optString("id") }
        fun identity(row: JSONObject): String {
            val serverKey = row.optString("serverThreadKey").ifBlank { row.optString("server_thread_key") }
            return serverKey.takeUnless { it.isBlank() || it == "null" || it == "0" } ?: threadId(row)
        }
        for (source in listOf(primary, secondary)) {
            for (index in 0 until source.length()) {
                val item = source.optJSONObject(index) ?: continue
                val id = threadId(item)
                val key = identity(item)
                if (id.isBlank() || id == "null" || key.isBlank() || key == "null") continue
                val current = byId[key]
                if (current == null) byId[key] = JSONObject(item.toString())
                else byId[key] = mergeThreadRowMetadata(current, item)
            }
        }
        return JSONArray().apply { byId.values.forEach { put(it) } }
    }

    private fun mergeThreadRowMetadata(primary: JSONObject, fallback: JSONObject): JSONObject {
        val merged = JSONObject(primary.toString())
        val primaryTimestamp = threadTimestampMillis(primary)
        val fallbackTimestamp = threadTimestampMillis(fallback)
        if (fallbackTimestamp > primaryTimestamp) {
            val snippet = fallback.optString("snippet").trim()
            if (snippet.isNotBlank() && snippet != "null" &&
                !snippet.equals("End-to-end encrypted conversation", true) &&
                !snippet.equals("Encrypted", true)) merged.put("snippet", snippet)
            fallback.optJSONObject("lastMessage")?.let { merged.put("lastMessage", JSONObject(it.toString())) }
            merged.put("timestamp", fallbackTimestamp)
            merged.put("lastMessageTimestamp", fallbackTimestamp)
        }
        val keys = fallback.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key == "participants" || key == "participantIDs" || key == "lastMessage") continue
            val incoming = fallback.opt(key) ?: continue
            if (incoming == JSONObject.NULL) continue
            val incomingText = incoming.toString().trim()
            if (incomingText.isBlank() || incomingText == "null") continue
            val current = merged.opt(key)
            val currentText = current?.toString()?.trim().orEmpty()
            val placeholderName = key == "name" &&
                (currentText.isBlank() || isEncryptedPlaceholderName(currentText) || currentText.equals("Facebook user", true))
            val placeholderSnippet = key == "snippet" &&
                (currentText.isBlank() || currentText.equals("End-to-end encrypted conversation", true))
            val photoField = key in setOf("imageSrc", "profilePicture", "thumbSrc", "profileUrl", "avatarUrl", "photoUrl")
            val shouldFill = current == null || current == JSONObject.NULL || currentText.isBlank() ||
                (placeholderName && !isEncryptedPlaceholderName(incomingText) && !incomingText.equals("Facebook user", true)) ||
                (placeholderSnippet && !incomingText.equals("End-to-end encrypted conversation", true)) ||
                (photoField && !currentText.startsWith("http", true) && incomingText.startsWith("http", true)) ||
                (key == "threadType" && merged.optInt("threadType", 0) == 0 && incomingText.toIntOrNull() != null)
            if (shouldFill) merged.put(key, incoming)
        }
        val p1 = primary.optJSONArray("participants") ?: JSONArray()
        val p2 = fallback.optJSONArray("participants") ?: JSONArray()
        if (p2.length() > 0) merged.put("participants", mergeParticipantRecords(p1, p2))
        if (merged.optBoolean("isE2EE", false) || fallback.optBoolean("isE2EE", false)) {
            merged.put("isE2EE", true)
            val nativeType = fallback.optInt("threadType", fallback.optInt("type", 0))
            if (E2EEBridgeManager.isE2EEThreadType(nativeType)) merged.put("threadType", nativeType)
        }
        if (merged.optBoolean("isEncrypted", false) || fallback.optBoolean("isEncrypted", false)) merged.put("isEncrypted", true)
        if (merged.optBoolean("isGroup", false) || fallback.optBoolean("isGroup", false)) merged.put("isGroup", true)
        if (merged.optString("serverThreadKey").let { it.isBlank() || it == "null" || it == "0" }) {
            fallback.optString("serverThreadKey").takeIf { it.isNotBlank() && it != "null" }?.let { merged.put("serverThreadKey", it) }
        }
        return merged
    }

    private fun threadTimestampMillis(thread: JSONObject): Long =
        listOf("lastMessageTimestamp", "lastMessageTime", "updatedTime", "timestamp",
            "snippetTimestamp", "lastActivityTimestampMs")
            .mapNotNull { parseTimestampMillis(thread.optString(it)) }
            .maxOrNull() ?: 0L

    private fun threadCursorFromRows(rows: JSONArray): Long? {
        val timestampFields = listOf(
            "timestamp", "lastMessageTimestamp", "lastMessageTime", "updatedTime",
            "lastActivityTimestampMs"
        )
        for (index in rows.length() - 1 downTo 0) {
            val row = rows.optJSONObject(index) ?: continue
            val value = timestampFields.asSequence()
                .mapNotNull { key ->
                    row.optString(key).trim().takeIf { it.isNotBlank() && it != "null" }?.toLongOrNull()
                }
                .firstOrNull { it > 0L }
            if (value != null) return value
        }
        return null
    }

    private fun loadMoreThreads(fillVisiblePage: Boolean = false) {
        if (!threadHasMore || threadLoadMoreInFlight || sessionUserId.isBlank() || currentScreen != "chats") return
        val pageLimit = calculateThreadPageSize()

        // Reveal cached E2EE rows on demand. While filling a short first page,
        // reveal only one row at a time so the initial screen never grows past
        // its screen-fit limit.
        if (threadItems.length() > threadVisibleLimit) {
            val revealCount = if (fillVisiblePage) 1 else pageLimit
            threadVisibleLimit = minOf(threadItems.length(), threadVisibleLimit + revealCount)
            threadHasMore = threadItems.length() > threadVisibleLimit || threadNextCursor != null
            renderThreadRows()
            return
        }

        val cursor = threadNextCursor ?: threadCursorFromRows(threadItems)
        if (cursor == null) {
            threadHasMore = false
            renderThreadRows()
            return
        }
        val requestedUser = sessionUserId
        val requestedFolder = currentFolder
        val requestGeneration = threadListGeneration
        val existing = JSONArray(threadItems.toString())
        val targetVisibleLimit = if (fillVisiblePage) threadVisibleLimit
            else (threadVisibleLimit + pageLimit).coerceAtMost(10_000)
        threadLoadMoreInFlight = true
        renderThreadRows()
        threadIo.execute {
            try {
                val result = FcaBridgeClient.call(
                    "threads", JSONObject().put("limit", pageLimit).put("folder", requestedFolder).put("before", cursor), 75_000
                )
                val older = result.optJSONArray("threads") ?: JSONArray()
                val seenIds = mutableSetOf<String>()
                for (index in 0 until existing.length()) {
                    val row = existing.optJSONObject(index) ?: continue
                    val id = row.optString("threadID").ifBlank { row.optString("threadId") }.ifBlank { row.optString("id") }
                    if (id.isNotBlank() && id != "null") seenIds.add(id)
                }
                var added = 0
                for (index in 0 until older.length()) {
                    val row = older.optJSONObject(index) ?: continue
                    val id = row.optString("threadID").ifBlank { row.optString("threadId") }.ifBlank { row.optString("id") }
                    if (id.isNotBlank() && id != "null" && seenIds.add(id)) added++
                }
                val merged = mergeThreadPages(existing, older)
                val encrypted = if (requestedFolder == "INBOX") E2EEBridgeManager.getE2EEThreads(requestedUser) else "[]"
                val items = mergeE2EEThreads(merged, encrypted)
                if (items.length() > 0) ThreadCache.save(this, requestedUser, requestedFolder, items)
                val nextCursor = result.optLong("nextCursor").takeIf { it > 0L }
                    ?: threadCursorFromRows(older)
                val canContinue = result.optBoolean("hasMore", false) &&
                    nextCursor != null && nextCursor != cursor && older.length() > 0
                AppDebugLog.record(if (added > 0) "INFO" else "WARN", "INBOX",
                    "Older conversation page: received=${older.length()}, added=$added, pages=${result.optInt("pages", 0)}, " +
                        "cursorAdvanced=${nextCursor != null && nextCursor != cursor}, hasMore=${canContinue}")
                handler.post {
                    if (threadListGeneration == requestGeneration && sessionUserId == requestedUser &&
                        currentScreen == "chats" && currentFolder == requestedFolder) {
                        threadItems = items
                        threadVisibleLimit = targetVisibleLimit
                        threadNextCursor = if (canContinue) nextCursor else null
                        threadHasMore = canContinue || items.length() > threadVisibleLimit
                        threadLoadMoreInFlight = false
                        renderThreadRows()
                        if (requestedFolder == "INBOX") enrichInboxThreadProfiles(requestedUser, requestedFolder, items)
                    }
                }
            } catch (error: Exception) {
                handler.post {
                    if (threadListGeneration == requestGeneration) {
                        threadLoadMoreInFlight = false
                        renderThreadRows()
                        toast("Could not load older conversations: ${safeMessage(error)}")
                    }
                }
            }
        }
    }

    private fun cachedThreadPreview(threadId: String): Pair<String, Long>? {
        val messages = messageMemoryCache[threadId] ?: return null
        var latest: JSONObject? = null
        var latestTimestamp = 0L
        for (index in 0 until messages.length()) {
            val message = messages.optJSONObject(index) ?: continue
            val timestamp = message.optLong("timestamp", message.optLong("timestampMs", 0L))
            if (timestamp >= latestTimestamp) { latestTimestamp = timestamp; latest = message }
        }
        val message = latest ?: return null
        val body = message.optString("body").ifBlank { message.optString("text") }.trim()
        val previewBody = if (body.isNotBlank()) body.replace(Regex("\\s+"), " ").take(120) else {
            val attachments = message.optJSONArray("attachments") ?: JSONArray()
            when (attachments.optJSONObject(0)?.let { attachmentDisplayType(it) }) {
                "image" -> "Photo"
                "video" -> "Video"
                "audio", "voice" -> "Voice message"
                "sticker" -> "Sticker"
                else -> if (attachments.length() > 0) "Attachment" else ""
            }
        }
        if (previewBody.isBlank()) return null
        val prefix = if (message.optString("senderID") == sessionUserId) "You: " else ""
        return (prefix + previewBody) to latestTimestamp
    }

    private fun threadDisplayTitle(thread: JSONObject, participants: JSONArray): String {
        // Messenger stores per-person nicknames separately from the conversation title.
        // Apply them only to one-to-one chats; group titles must remain the group name.
        if (!isGroupThread(thread)) {
            val peer = (0 until participants.length()).asSequence()
                .mapNotNull { participants.optJSONObject(it) }
                .firstOrNull { participantId(it).isNotBlank() && participantId(it) != sessionUserId }
            val peerId = peer?.let(::participantId).orEmpty().ifBlank {
                thread.optString("threadID").ifBlank { thread.optString("threadId") }
            }.takeIf { it.isNotBlank() && it != sessionUserId }.orEmpty()

            fun usableNickname(value: String): String =
                value.trim().takeIf {
                    it.isNotBlank() && it != "null" &&
                        !it.equals("Facebook user", true) &&
                        !isEncryptedPlaceholderName(it)
                }.orEmpty()

            peer?.let { person ->
                for (key in arrayOf("nickname", "customNickname", "userNickname", "custom_nickname")) {
                    usableNickname(person.optString(key)).takeIf { it.isNotBlank() }?.let { return it }
                }
            }
            if (peerId.isNotBlank()) {
                for (key in arrayOf("nicknames", "nicknameMap", "customNicknames", "participantNicknames")) {
                    val mapping = thread.optJSONObject(key)
                    val mapped = mapping?.opt(peerId)
                    val nickname = when (mapped) {
                        is String -> mapped
                        is JSONObject -> mapped.optString("nickname")
                            .ifBlank { mapped.optString("name") }
                            .ifBlank { mapped.optString("value") }
                        else -> ""
                    }
                    usableNickname(nickname).takeIf { it.isNotBlank() }?.let { return it }

                    val records = thread.optJSONArray(key)
                    for (index in 0 until (records?.length() ?: 0)) {
                        val record = records?.optJSONObject(index) ?: continue
                        val id = record.optString("userID").ifBlank { record.optString("userId") }
                            .ifBlank { record.optString("id") }.ifBlank { record.optString("participantId") }
                        if (id != peerId) continue
                        val value = record.optString("nickname").ifBlank { record.optString("name") }
                            .ifBlank { record.optString("value") }
                        usableNickname(value).takeIf { it.isNotBlank() }?.let { return it }
                    }
                }
            }
        }
        return thread.optString("name").takeIf {
            it.isNotBlank() && it != "null" && !isEncryptedPlaceholderName(it)
        } ?: participantTitle(participants)
    }

    private fun renderThreadRows() {
        val container = threadListContainer ?: return
        val previousScrollY = threadListScroll?.scrollY ?: 0
        container.removeAllViews()
        val query = searchQuery.lowercase()
        var shown = 0
        val source = if (query.isNotEmpty() && remoteSearchResults != null) remoteSearchResults!! else threadItems
        val renderLimit = if (query.isEmpty() && remoteSearchResults == null) {
            threadVisibleLimit.takeIf { it > 0 } ?: calculateThreadPageSize()
        } else Int.MAX_VALUE
        for (index in 0 until source.length()) {
            if (shown >= renderLimit) break
            val thread = source.optJSONObject(index) ?: continue
            val id = thread.optString("threadID")
            if (id.isBlank() || id == "null") continue
            val participants = thread.optJSONArray("participants") ?: JSONArray()
            val title = threadDisplayTitle(thread, participants)
            val isServerMuted = NotificationMuteSync.isMuted(this, sessionUserId, id, thread)
            val snippet = thread.optString("snippet").trim().takeIf { it.isNotBlank() && it != "null" }.orEmpty()
            val cachedPreview = cachedThreadPreview(id)
            val threadTimestamp = listOf(thread.optString("lastMessageTimestamp"), thread.optString("lastMessageTime"),
                thread.optString("updatedTime"), thread.optString("timestamp"), thread.optString("snippetTimestamp"))
                .firstNotNullOfOrNull { it.toLongOrNull()?.let { value -> if (value < 1_000_000_000_000L) value * 1000L else value } } ?: 0L
            val preview = when {
                cachedPreview != null && (snippet.isBlank() || snippet.equals("End-to-end encrypted conversation", true) ||
                    cachedPreview.second >= threadTimestamp) -> cachedPreview.first
                snippet.isNotBlank() -> snippet
                else -> "No messages yet"
            }
            val avatarUrl = thread.optString("imageSrc").takeIf { it.startsWith("http") } ?: participantAvatar(participants)
            val rowThreadType = thread.optInt("threadType", thread.optInt("thread_type", thread.optInt("type", 0)))
            val isGroup = thread.optBoolean("isGroup", false) ||
                E2EEBridgeManager.isGroupThreadType(rowThreadType) || participants.length() > 2
            val presencePeerId = if (isGroup) "" else presenceParticipantIds(thread)
                .firstOrNull { it != sessionUserId } ?: id
            val isActive = presenceByUserId[presencePeerId]?.statusCode == 2
            val unreadCount = thread.optInt("unreadCount", thread.optInt("unreadMessages", 0)).coerceAtLeast(0)
            val lastMessage = thread.optJSONObject("lastMessage")
            val timestampRaw = listOf(
                thread.optString("lastMessageTimestamp"),
                thread.optString("lastMessageTime"),
                thread.optString("updatedTime"),
                thread.optString("timestamp"),
                thread.optString("snippetTimestamp"),
                lastMessage?.optString("timestamp").orEmpty()
            ).firstOrNull { it.isNotBlank() && it != "null" }.orEmpty()
            val timeLabel = formatConversationTimestamp(timestampRaw)
            if (query.isNotEmpty() && remoteSearchResults == null && !title.lowercase().contains(query) && !preview.lowercase().contains(query)) continue
            container.addView(chatRow(
                title, preview, unreadCount, timeLabel, avatarUrl, isGroup,
                onClick = { openConversation(id, title) },
                onLongClick = { showConversationListMenu(thread) },
                isActive = isActive,
                isMuted = isServerMuted
            ))
            if (currentFolder == "PENDING" || currentFolder == "OTHER") {
                val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END; setPadding(0, 0, 0, dp(8)) }
                val accept = actionButton("Accept").apply { textSize = 12f }
                val reject = actionButton("Move to Other").apply { textSize = 12f; background = rounded(Color.rgb(190, 55, 55), 22) }
                controls.addView(accept, LinearLayout.LayoutParams(0, dp(38), 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
                controls.addView(reject, LinearLayout.LayoutParams(0, dp(38), 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
                accept.setOnClickListener { handleRequest(id, true) }
                reject.setOnClickListener { handleRequest(id, false) }
                container.addView(controls)
            }
            shown++
        }
        if (shown == 0) {
            container.addView(label(
                if (query.isEmpty()) threadLoadError ?: "No conversations were returned for this account." else "No matching conversations.",
                14, muted, false
            ).apply { setPadding(dp(8), dp(24), dp(8), dp(24)) })
        }
        if (threadLoadMoreInFlight) {
            val paginationFooter = FrameLayout(this).apply {
                minimumHeight = dp(56)
                contentDescription = "Loading more conversations"
            }
            paginationFooter.addView(ProgressBar(
                this, null, android.R.attr.progressBarStyle
            ).apply {
                isIndeterminate = true
                indeterminateDrawable?.setTint(blue)
                contentDescription = "Loading more conversations"
            }, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
            container.addView(paginationFooter, LinearLayout.LayoutParams(-1, dp(56)))
        }
        threadListScroll?.post {
            val view = threadListScroll
            if (view != null) {
                view.scrollTo(0, previousScrollY.coerceAtMost((container.height - view.height).coerceAtLeast(0)))
                if (query.isEmpty() && remoteSearchResults == null && shown < renderLimit &&
                    threadHasMore && !threadLoadMoreInFlight && container.height <= view.height + dp(180)) {
                    loadMoreThreads(fillVisiblePage = true)
                }
            }
        }
    }

    private fun handleRequest(threadId: String, accept: Boolean) {
        io.execute {
            try {
                FcaBridgeClient.call("messageRequest", JSONObject().put("threadId", threadId).put("accept", accept), 60000)
                handler.post { toast(if (accept) "Request accepted" else "Request declined"); refreshThreads() }
            } catch (error: Exception) {
                handler.post { toast("Request action failed: " + safeMessage(error)) }
            }
        }
    }

    private fun saveConversationPosition() {
        if (currentScreen != "conversation" || selectedThreadId.isBlank()) return
        val position = messageScroll?.scrollY ?: return
        conversationScrollPositions[selectedThreadId] = position
        ExternalPreferences.get(this@MainActivity, "omega_conversation_state")
            .edit().putInt("scroll_$selectedThreadId", position).apply()
    }

    private fun openConversation(requestedThreadId: String, title: String, newConversation: Boolean = false) {
        var threadId = requestedThreadId
        var displayTitle = title
        val nativeEncryptedThread = resolveCachedE2EEThreadForPeer(requestedThreadId)
        if (nativeEncryptedThread != null) {
            val canonicalId = nativeEncryptedThread.optString("threadID").ifBlank { nativeEncryptedThread.optString("id") }
            if (canonicalId.isNotBlank() && canonicalId != "null") threadId = canonicalId
            threadItems = mergeE2EEThreads(threadItems, JSONArray().put(nativeEncryptedThread).toString())
            val nativeRow = findThread(threadId) ?: nativeEncryptedThread
            val resolvedName = threadDisplayTitle(nativeRow, nativeRow.optJSONArray("participants") ?: JSONArray())
            if (resolvedName.isNotBlank() && resolvedName != "Messenger conversation") displayTitle = resolvedName
            val snapshot = JSONArray(threadItems.toString())
            val accountId = sessionUserId
            threadIo.execute {
                try { ThreadCache.save(this, accountId, "INBOX", snapshot) }
                catch (error: Exception) {
                    AppDebugLog.record("WARN", "E2EE", "Resolved friend conversation cache save failed: " + safeMessage(error).take(120))
                }
            }
            AppDebugLog.record("INFO", "E2EE", "Friend-list conversation resolved to Messenger's native encrypted thread")
        } else if (newConversation && E2EEBridgeManager.isConnected(sessionUserId)) {
            AppDebugLog.record("INFO", "E2EE", "New friend conversation has no native encrypted thread metadata yet; preserving Messenger's thread classification")
        }
        if (currentScreen == "chats" && cachedChatsScreenChildren == null) {
            cachedChatsScreenChildren = (0 until root.childCount).map { root.getChildAt(it) }
        }
        saveConversationPosition()
        val restoredPosition = conversationScrollPositions[threadId]
            ?: ExternalPreferences.get(this@MainActivity, "omega_conversation_state")
                .getInt("scroll_$threadId", -1).takeIf { it >= 0 }
        val inMemorySnapshot = messageMemoryCache[threadId]
        val openingThread = findThread(threadId)
        val openingThreadType = openingThread?.let {
            it.optInt("threadType", it.optInt("thread_type", it.optInt("type", 0)))
        } ?: 0
        currentScreen = "conversation"
        selectedThreadId = threadId
        selectedThreadIsNewConversation = newConversation && openingThread == null
        conversationStatusLabel = null
        conversationPresenceDot = null
        if (isChatHeadWindow) {
            intent.putExtra(ChatHeadActivity.EXTRA_THREAD_ID, threadId)
            intent.putExtra(ChatHeadActivity.EXTRA_THREAD_NAME, displayTitle)
        }
        lastConversationRefreshAt = System.currentTimeMillis()
        selectedThreadName = displayTitle
        // Reuse the in-memory snapshot immediately; disk and network refreshes stay in the background.
        currentMessages = inMemorySnapshot ?: JSONArray()
        loadingOlderMessages = false
        // Match Stable pagination for ordinary chats; encrypted history owns its
        // separate archive cursor and must not inherit the FCA older-page state.
        hasMoreMessages = !isE2EEThread(threadId, openingThread, openingThreadType)
        oldestMessagesButton = null
        messageRefreshRequestId++
        selectionMode = false
        selectedMessageIds.clear()
        root.animate().cancel()
        root.removeAllViews()
        root.alpha = 1f
        val thread = openingThread
        val participants = thread?.optJSONArray("participants") ?: JSONArray()
        val currentThreadType = openingThreadType
        val uniqueMentionIds = mutableSetOf<String>()
        mentionMembers = (0 until participants.length()).mapNotNull { participants.optJSONObject(it) }
            .filter { member ->
                val id = member.optString("userID").ifBlank { member.optString("id") }.ifBlank { member.optString("userId") }
                id.isNotBlank() && id != sessionUserId && uniqueMentionIds.add(id)
            }.toMutableList()
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setBackgroundColor(page)
        }
        val back = actionButton("‹")
        headerRow.addView(back, LinearLayout.LayoutParams(dp(42), dp(42)))
        back.setOnClickListener { showChats(currentFolder) }
        val photo = thread?.optString("imageSrc").orEmpty().ifBlank { participantAvatar(participants) }
            .ifBlank { if (isChatHeadWindow) intent.getStringExtra(ChatHeadActivity.EXTRA_AVATAR_URL).orEmpty() else "" }
        val avatarSlot = FrameLayout(this).apply { clipChildren = false; clipToPadding = false }
        avatarSlot.addView(avatarView(photo, displayTitle, 42), FrameLayout.LayoutParams(-1, -1))
        val presenceDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(46, 204, 113))
                setStroke(dp(2), surface)
            }
            visibility = View.GONE
        }
        conversationPresenceDot = presenceDot
        avatarSlot.addView(presenceDot, FrameLayout.LayoutParams(dp(13), dp(13), Gravity.BOTTOM or Gravity.END))
        headerRow.addView(avatarSlot, LinearLayout.LayoutParams(dp(42), dp(42)).apply {
            setMargins(dp(8), 0, dp(10), 0)
        })
        val titleColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleColumn.addView(label(displayTitle, 17, ink, true).apply { maxLines = 1 })
        val statusLabel = label(conversationPresenceText(threadId, thread), 11, muted, false)
        conversationStatusLabel = statusLabel
        titleColumn.addView(statusLabel)
        headerRow.addView(titleColumn, LinearLayout.LayoutParams(0, -2, 1f))
        val refresh = premiumIconButton("⟳", "Refresh messages", 44, true)
        headerRow.addView(refresh, LinearLayout.LayoutParams(dp(42), dp(42)).apply { setMargins(0, 0, dp(6), 0) })
        refresh.setOnClickListener {
            refresh.isEnabled = false
            refresh.text = "…"
            refreshMessages(threadId) {
                if (threadId == selectedThreadId) {
                    refresh.isEnabled = true
                    refresh.text = "↻"
                }
            }
        }
        updateConversationPresence()
        if (isE2EEThread(threadId, thread, currentThreadType)) {
            headerRow.addView(label("🔒", 17, blue, true).apply {
                contentDescription = "End-to-end encrypted conversation"
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(dp(34), dp(42)).apply { setMargins(0, 0, dp(6), 0) })
        }
        val details = premiumIconButton("⋮", "Conversation options", 44, true)
        headerRow.addView(details, LinearLayout.LayoutParams(dp(42), dp(42)))
        details.setOnClickListener { showConversationMenu(thread) }
        if (isChatHeadWindow) {
            val minimize = premiumIconButton("–", "Minimize Chat Head", 42, false)
            headerRow.addView(minimize, LinearLayout.LayoutParams(dp(38), dp(42)).apply { leftMargin = dp(4) })
            minimize.setOnClickListener { finishChatHeadWindow(removeBubble = false) }
            val close = premiumIconButton("×", "Close Chat Head", 42, false)
            headerRow.addView(close, LinearLayout.LayoutParams(dp(38), dp(42)).apply { leftMargin = dp(4) })
            close.setOnClickListener { finishChatHeadWindow(removeBubble = true) }
        }
        root.addView(headerRow)
        val conversationRefreshIndicator = FrameLayout(this).apply {
            visibility = View.GONE
            addView(ProgressBar(this@MainActivity).apply {
                isIndeterminate = true
                indeterminateDrawable?.setTint(blue)
                contentDescription = "Refreshing messages"
            }, FrameLayout.LayoutParams(dp(42), dp(42), Gravity.CENTER))
        }
        root.addView(conversationRefreshIndicator)
        selectionBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(10), dp(4), dp(10), dp(4)); visibility = View.GONE }
        root.addView(selectionBar)
        val scroll = object : ScrollView(this) {
            private var pullStartY = 0f
            private var pullStartX = 0f
            private var trackingPull = false

            override fun onInterceptTouchEvent(event: android.view.MotionEvent): Boolean {
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        pullStartY = event.y
                        pullStartX = event.x
                        trackingPull = false
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val distance = event.y - pullStartY
                        val horizontal = kotlin.math.abs(event.x - pullStartX)
                        if (scrollY <= 0 && distance > dp(12) && distance > horizontal * 1.15f) {
                            trackingPull = true
                            return true
                        }
                    }
                }
                return if (trackingPull) true else super.onInterceptTouchEvent(event)
            }

            override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val distance = event.y - pullStartY
                        if (trackingPull && distance > dp(12)) {
                            conversationRefreshIndicator.visibility = View.VISIBLE
                        }
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        val distance = event.y - pullStartY
                        if (trackingPull && distance >= dp(76) && !conversationRefreshInProgress) {
                            conversationRefreshInProgress = true
                            conversationRefreshIndicator.visibility = View.VISIBLE
                            refreshMessages(threadId) {
                                conversationRefreshInProgress = false
                                if (threadId == selectedThreadId) conversationRefreshIndicator.visibility = View.GONE
                            }
                        } else if (!conversationRefreshInProgress) {
                            conversationRefreshIndicator.visibility = View.GONE
                        }
                        trackingPull = false
                        pullStartY = 0f
                        pullStartX = 0f
                    }
                    android.view.MotionEvent.ACTION_CANCEL -> {
                        trackingPull = false
                        pullStartY = 0f
                        pullStartX = 0f
                        if (!conversationRefreshInProgress) conversationRefreshIndicator.visibility = View.GONE
                    }
                }
                return super.onTouchEvent(event)
            }
        }.apply { isFillViewport = true }
        messageListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(12))
        }
        scroll.addView(messageListContainer)
        // Bind the new ScrollView before rendering so the previous conversation's view
        // can never receive a restore or scroll command.
        messageScroll = scroll
        if (currentMessages.length() > 0) renderMessages(currentMessages, scrollToBottom = false)
        else messageListContainer?.addView(messageLoadingRow("Loading messages…"))
        // Restore immediately without a smooth-scroll animation. A first open starts at latest.
        if (currentMessages.length() > 0) {
            scroll.post {
                val maxScroll = ((scroll.getChildAt(0)?.height ?: 0) - scroll.height).coerceAtLeast(0)
                val target = restoredPosition?.coerceAtMost(maxScroll) ?: maxScroll
                scroll.scrollTo(0, target)
                conversationScrollPositions[threadId] = scroll.scrollY
            }
        }
        val conversationFrame = FrameLayout(this)
        conversationFrame.addView(scroll, FrameLayout.LayoutParams(-1, -1))
        val oldestButton = actionButton("↑").apply {
            contentDescription = "Go to oldest loaded messages"
            visibility = if (currentMessages.length() > 0 &&
                ((messageRenderStartIndices[threadId] ?: 0) > 0 || hasMoreMessages)) View.VISIBLE else View.GONE
            setOnClickListener { jumpToOldestLoadedMessages(scroll) }
        }
        oldestMessagesButton = oldestButton
        val latestButton = actionButton("↓").apply {
            contentDescription = "Go to latest message"
            visibility = View.GONE
            setOnClickListener { renderMessages(currentMessages, scrollToBottom = true) }
        }
        conversationFrame.addView(oldestButton, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.END).apply {
            setMargins(0, dp(12), dp(12), 0)
        })
        conversationFrame.addView(latestButton, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, dp(14), dp(14))
        })
        scroll.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            if (scrollY <= dp(72) && currentScreen == "conversation" && !jumpingToOldestLoadedMessages && !loadingOlderMessages && hasMoreMessages) {
                loadOlderMessages(threadId)
            }
            val child = scroll.getChildAt(0)
            val atBottom = child != null && scrollY + scroll.height >= child.height - dp(48)
            latestButton.visibility = if (atBottom) View.GONE else View.VISIBLE
        }
        root.addView(conversationFrame, LinearLayout.LayoutParams(-1, 0, 1f))

        mentionSuggestions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = rounded(surface, 14)
        }
        root.addView(mentionSuggestions, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(dp(10), dp(2), dp(10), dp(2))
        })

        attachmentPreviewRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = rounded(surface, 14)
        }
        root.addView(attachmentPreviewRow, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(dp(12), dp(4), dp(12), dp(2))
        })

        replyPreviewRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(14), dp(7), dp(10), dp(7))
            background = rounded(surface, 12)
        }
        root.addView(replyPreviewRow, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(dp(10), dp(4), dp(10), 0)
        })

        val composerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(7), dp(12), dp(8))
        }
        val attach = premiumIconButton("+", "Add attachment", 48, true)
        composerRow.addView(attach, LinearLayout.LayoutParams(dp(44), dp(44)))
        val inputShell = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(if (themeMode == "LIGHT") Color.rgb(241, 243, 246) else Color.rgb(29, 29, 31), 26)
            setPadding(dp(12), dp(2), dp(7), dp(2))
        }
        composer = EditText(this).apply {
            hint = "Message"
            textSize = 16f
            setTextColor(ink)
            setHintTextColor(muted)
            background = null
            setPadding(dp(3), dp(9), dp(3), dp(9))
            minLines = 1
            maxLines = 4
            imeOptions = EditorInfo.IME_ACTION_SEND
            isSingleLine = false
        }
        installComposerFormattingToolbar(composer!!)
        inputShell.addView(composer, LinearLayout.LayoutParams(0, -2, 1f))
        val camera = premiumIconButton("⌑", "Add photo or file", 38, false)
        inputShell.addView(camera, LinearLayout.LayoutParams(dp(38), dp(40)))
        val emoji = premiumIconButton("☻", "Choose emoji", 38, false)
        inputShell.addView(emoji, LinearLayout.LayoutParams(dp(38), dp(40)))
        composerRow.addView(inputShell, LinearLayout.LayoutParams(0, -2, 1f).apply {
            setMargins(dp(9), 0, dp(9), 0)
        })
        sendStatus = label("", 11, muted, false).apply {
            visibility = View.GONE
            setPadding(dp(14), dp(2), dp(8), dp(2))
        }
        root.addView(sendStatus, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(dp(18), 0, dp(18), dp(2))
        })
        val send = premiumActionButton("➤")
        sendButton = send
        composerRow.addView(send, LinearLayout.LayoutParams(dp(44), dp(44)))
        root.addView(composerRow)

        composer?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                updateMentionSuggestions()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        attach.setOnClickListener { chooseAttachment() }
        camera.setOnClickListener { chooseAttachment() }
        emoji.setOnClickListener { showComposerEmojiPicker(emoji) }
        send.setOnClickListener { sendCurrentMessage() }
        composer?.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendCurrentMessage()
                true
            } else false
        }
        if (inMemorySnapshot != null && inMemorySnapshot.length() > 0) {
            // Render the in-memory snapshot immediately, then reconcile it with the
            // durable encrypted snapshot so older cached pages are never skipped.
            io.execute {
                val cached = try {
                    normalizeMessageOrder(MessageCache.load(this, sessionUserId, threadId) ?: JSONArray())
                } catch (error: Exception) {
                    android.util.Log.w("OmegAMessages", "Message cache reconciliation failed", error)
                    JSONArray()
                }
                handler.post {
                    if (threadId != selectedThreadId || currentScreen != "conversation" || cached.length() == 0) return@post
                    val previousContentHeight = messageListContainer?.height ?: 0
                    val previousScrollY = messageScroll?.scrollY ?: 0
                    val wasAtBottom = messageScroll?.let { view ->
                        val child = view.getChildAt(0)
                        child != null && view.scrollY + view.height >= child.height - dp(48)
                    } ?: true
                    val merged = mergeMessages(cached, currentMessages)
                    if (merged.toString() != currentMessages.toString()) {
                        val initialStart = (inMemorySnapshot.length() - messageRenderWindowSize).coerceAtLeast(0)
                        if (messageRenderStartIndices[threadId] == initialStart) {
                            messageRenderStartIndices[threadId] = (merged.length() - messageRenderWindowSize).coerceAtLeast(0)
                        }
                        currentMessages = merged
                        messageMemoryCache[threadId] = merged
                        renderMessages(merged, scrollToBottom = false)
                        restoreMessageViewportAfterHistoryMerge(
                            threadId, previousContentHeight, previousScrollY, wasAtBottom
                        )
                    }
                }
            }
            // Keep the network refresh quiet; cached history stays visible while it runs.
            refreshMessages(threadId)
            maybeLoadE2EEHistory(threadId)
        } else {
            // First open: restore the encrypted snapshot before starting the network refresh.
            io.execute {
                val cached = try {
                    normalizeMessageOrder(MessageCache.load(this, sessionUserId, threadId) ?: JSONArray())
                } catch (error: Exception) {
                    android.util.Log.w("OmegAMessages", "Message cache read failed", error)
                    JSONArray()
                }
                handler.post {
                    if (threadId != selectedThreadId || currentScreen != "conversation") return@post
                    if (cached.length() > 0) {
                        currentMessages = mergeMessages(cached, currentMessages)
                        messageMemoryCache[threadId] = JSONArray(currentMessages.toString())
                        renderMessages(currentMessages, scrollToBottom = restoredPosition == null)
                        if (restoredPosition != null) {
                            messageScroll?.post {
                                val view = messageScroll ?: return@post
                                val maxScroll = ((view.getChildAt(0)?.height ?: 0) - view.height).coerceAtLeast(0)
                                view.scrollTo(0, restoredPosition.coerceAtMost(maxScroll))
                                conversationScrollPositions[threadId] = view.scrollY
                            }
                        }
                    }
                    refreshMessages(threadId)
                    maybeLoadE2EEHistory(threadId)
                }
            }
        }
    }

    private fun resolveUnlistedConversation(threadId: String, requestId: Int) {
        io.execute {
            try {
                val response = FcaBridgeClient.call(
                    "threadMuteStatus",
                    JSONObject().put("threadIds", JSONArray().put(threadId)),
                    45_000
                )
                val info = response.optJSONObject("threads")?.optJSONObject(threadId)
                handler.post {
                    val stillCurrent = threadId == selectedThreadId &&
                        requestId == messageRefreshRequestId && currentScreen == "conversation"
                    if (!stillCurrent) {
                        finishMessageRefresh(threadId)
                        return@post
                    }
                    if (info == null) {
                        // A genuine new friend conversation has no server thread yet.
                        // Do not ask history endpoints to load a thread that does not exist.
                        selectedThreadIsNewConversation = true
                        hasMoreMessages = false
                        currentMessages = JSONArray()
                        messageMemoryCache[threadId] = JSONArray()
                        messageListContainer?.removeAllViews()
                        messageListContainer?.addView(label("No messages yet", 13, muted, false).apply {
                            gravity = Gravity.CENTER
                            setPadding(dp(8), dp(24), dp(8), dp(24))
                        })
                        AppDebugLog.record("INFO", "MESSAGES", "Friend conversation lookup confirmed no existing server thread; history request skipped")
                        finishMessageRefresh(threadId)
                        return@post
                    }

                    val row = JSONObject(info.toString())
                    val resolvedId = info.optString("threadID").takeIf { it.isNotBlank() && it != "null" } ?: threadId
                    row.put("threadID", resolvedId)
                    row.put("threadType", info.optInt("threadType", if (info.optBoolean("isGroup", false)) 2 else 1))
                    row.put("isGroup", info.optBoolean("isGroup", false))
                    if (selectedThreadIsNewConversation && !info.optBoolean("isGroup", false)) {
                        row.put("e2eePeerId", threadId)
                        row.put("serverThreadKey", threadId)
                    }
                    val participants = JSONArray()
                    val people = info.optJSONArray("userInfo") ?: JSONArray()
                    for (index in 0 until people.length()) {
                        val person = people.optJSONObject(index) ?: continue
                        val id = person.optString("id").ifBlank { person.optString("userID") }
                        if (id.isBlank() || id == "null") continue
                        val photo = person.optString("thumbSrc").ifBlank { person.optString("profileUrl") }
                        participants.put(JSONObject()
                            .put("userID", id)
                            .put("id", id)
                            .put("name", person.optString("name").ifBlank { person.optString("firstName") })
                            .put("profilePicture", photo)
                            .put("thumbSrc", photo))
                    }
                    if (participants.length() > 0) row.put("participants", participants)
                    val resolvedName = info.optString("name").takeIf { it.isNotBlank() && it != "null" }
                        ?: info.optString("threadName").takeIf { it.isNotBlank() && it != "null" }
                    if (resolvedName != null) row.put("name", resolvedName)
                    threadItems = mergeThreadPages(threadItems, JSONArray().put(row))
                    // Keep the new-friend intent until the first encrypted send when
                    // Facebook metadata has only exposed a legacy thread shell.
                    selectedThreadIsNewConversation = selectedThreadIsNewConversation &&
                        !isE2EEThread(resolvedId, row, row.optInt("threadType", 0))
                    if (resolvedName != null) selectedThreadName = resolvedName
                    if (resolvedId != threadId) selectedThreadId = resolvedId

                    val snapshot = JSONArray(threadItems.toString())
                    val accountId = sessionUserId
                    threadIo.execute {
                        try { ThreadCache.save(this, accountId, "INBOX", snapshot) }
                        catch (error: Exception) {
                            AppDebugLog.record("WARN", "INBOX", "Recovered friend conversation cache save failed: " + safeMessage(error).take(120))
                        }
                    }
                    AppDebugLog.record("INFO", "INBOX", "Recovered an unlisted friend conversation from server thread metadata")
                    finishMessageRefresh(threadId)
                    refreshMessages(resolvedId)
                }
            } catch (error: Exception) {
                handler.post {
                    if (threadId == selectedThreadId && requestId == messageRefreshRequestId &&
                        currentScreen == "conversation") {
                        messageListContainer?.removeAllViews()
                        messageListContainer?.addView(label("Couldn't check this conversation. Tap to retry.", 13, muted, false).apply {
                            gravity = Gravity.CENTER
                            setPadding(dp(8), dp(20), dp(8), dp(20))
                            setOnClickListener { refreshMessages(threadId) }
                        })
                        AppDebugLog.record("WARN", "MESSAGES", "Unlisted friend conversation lookup failed: " + safeMessage(error).take(160))
                    }
                    finishMessageRefresh(threadId)
                }
            }
        }
    }

    private fun isFacebookHistoryRateLimitError(error: Throwable): Boolean {
        val detail = safeMessage(error)
        return detail.contains("1675004") ||
            detail.contains("rate limit", ignoreCase = true) ||
            detail.contains("too many requests", ignoreCase = true) ||
            detail.contains("throttl", ignoreCase = true)
    }

    private fun isFacebookHistoryRateLimitActive(): Boolean =
        android.os.SystemClock.elapsedRealtime() < facebookHistoryRateLimitUntilElapsedMs

    private fun recordFacebookHistoryRateLimit(error: Throwable) {
        if (!isFacebookHistoryRateLimitError(error)) return
        val now = android.os.SystemClock.elapsedRealtime()
        val remaining = (facebookHistoryRateLimitUntilElapsedMs - now).coerceAtLeast(0L)
        val delay = if (remaining > 0L) remaining else facebookHistoryRateLimitBackoffMs
        facebookHistoryRateLimitUntilElapsedMs = now + delay
        facebookHistoryRateLimitBackoffMs = (delay * 2L).coerceAtMost(15L * 60L * 1000L)
        // A queued MQTT refresh must not immediately re-enter the rate-limited API.
        messageRefreshQueuedThreadId = ""
        AppDebugLog.record("WARN", "MESSAGES", "Facebook history rate limit; pausing history requests for ${delay / 1000L}s")
    }

    private fun clearFacebookHistoryRateLimit() {
        facebookHistoryRateLimitUntilElapsedMs = 0L
        facebookHistoryRateLimitBackoffMs = 60_000L
    }

    private fun refreshMessages(threadId: String, onComplete: (() -> Unit)? = null) {
        if (threadId != selectedThreadId) { onComplete?.invoke(); return }
        val activeThread = findThread(threadId)
        val activeThreadType = activeThread?.let {
            it.optInt("threadType", it.optInt("thread_type", it.optInt("type", 0)))
        } ?: 0
        // Facebook's 1675004 throttle is shared by ordinary FCA history requests
        // across direct and group chats. E2EE uses a separate archive transport.
        if (isFacebookHistoryRateLimitActive() &&
            !isE2EEThread(threadId, activeThread, activeThreadType)) {
            // A manual older-history tap must not silently disappear during the
            // account-wide Facebook cooldown. Queue one retry for this thread
            // after the cooldown expires, while avoiding another throttled call.
            val remainingMs = (facebookHistoryRateLimitUntilElapsedMs -
                android.os.SystemClock.elapsedRealtime()).coerceAtLeast(250L)
            if (olderHistoryRetryThreadId != threadId) {
                olderHistoryRetryRunnable?.let { handler.removeCallbacks(it) }
                olderHistoryRetryThreadId = threadId
                val retry = Runnable {
                    olderHistoryRetryRunnable = null
                    val retryThreadId = olderHistoryRetryThreadId
                    olderHistoryRetryThreadId = ""
                    if (retryThreadId == selectedThreadId &&
                        currentScreen == "conversation" && hasMoreMessages) {
                        loadOlderMessages(retryThreadId)
                    }
                }
                olderHistoryRetryRunnable = retry
                handler.postDelayed(retry, remainingMs + 250L)
            }
            val waitSeconds = ((remainingMs + 999L) / 1000L).coerceAtLeast(1L)
            AppDebugLog.record("INFO", "MESSAGES",
                "Manual older-history request queued until Facebook cooldown expires (${waitSeconds}s)")
            toast("Facebook is pausing message history. Older messages will retry in about ${waitSeconds}s.")
            onComplete?.invoke()
            return
        }
        if (messageRefreshInFlightThreadId.isNotBlank()) {
            // Coalesce bursts of MQTT events. Keep only one follow-up fetch per
            // currently selected conversation; never let overlapping responses
            // race and invalidate one another.
            messageRefreshQueuedThreadId = threadId
            if (onComplete != null) messageRefreshCallbacks.add(onComplete)
            return
        }
        messageRefreshInFlightThreadId = threadId
        if (onComplete != null) messageRefreshCallbacks.add(onComplete)
        val wasAtBottom = messageScroll?.let { scroll ->
            val child = scroll.getChildAt(0)
            child != null && scroll.scrollY + scroll.height >= child.height - dp(48)
        } ?: true
        val requestId = ++messageRefreshRequestId
        if (isE2EEThread(threadId, activeThread, activeThreadType)) {
            val historyRestored = isE2EEHistoryRestored(sessionUserId)
            if (historyRestored && E2EEBridgeManager.isConnected(sessionUserId)) {
                maybeLoadE2EEHistory(threadId, force = true)
            } else if (currentMessages.length() == 0) {
                messageListContainer?.removeAllViews()
                val explanation = if (E2EEBridgeManager.isConnected(sessionUserId)) {
                    "Encrypted history needs Messenger Secure Storage restore. Use Menu → Restore old encrypted messages."
                } else {
                    "Connecting to Messenger encrypted messaging…"
                }
                messageListContainer?.addView(label(explanation, 13, muted, false).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(18), dp(24), dp(18), dp(24))
                })
            }
            handler.post {
                val stillCurrent = threadId == selectedThreadId &&
                    requestId == messageRefreshRequestId && currentScreen == "conversation"
                if (stillCurrent) markRead(threadId)
                finishMessageRefresh(threadId)
            }
            return
        }
        if (selectedThreadIsNewConversation && findThread(threadId) == null) {
            resolveUnlistedConversation(threadId, requestId)
            return
        }
        io.execute {
            try {
                var historyResult: JSONObject? = null
                var historyError: Exception? = null
                for (attempt in 0..1) {
                    try {
                        historyResult = FcaBridgeClient.call("messages", JSONObject().put("threadId", threadId).put("limit", 30))
                        historyError = null
                        break
                    } catch (error: Exception) {
                        historyError = error
                        val errorText = error.message.orEmpty()
                        val retryableShapeError = errorText.contains("invalid message_thread response", ignoreCase = true) ||
                            errorText.contains("unsupported Facebook response envelope", ignoreCase = true)
                        val retryableTransportError = listOf(
                            "timeout", "timed out", "socket", "connection reset", "econnreset",
                            "etimedout", "eai_again", "temporarily unavailable", "http 5", "429",
                            "GraphQL and Mercury history queries failed"
                        ).any { errorText.contains(it, ignoreCase = true) }
                        if (attempt == 0 && (retryableShapeError || retryableTransportError)) {
                            try { Thread.sleep(900L) } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                throw IOException("Message history retry was interrupted")
                            }
                        } else {
                            throw error
                        }
                    }
                }
                val result = historyResult ?: throw (historyError ?: IOException("Message history returned no response"))
                val messages = normalizeMessageOrder(result.optJSONArray("messages") ?: JSONArray())
                AppDebugLog.record(
                    "INFO", "MESSAGES",
                    "History page: received=${messages.length()}, pages=${result.optInt("pages", 1)}, " +
                        "hasMore=${result.optBoolean("hasMore", false)}, " +
                        "oldestTimestamp=${messages.optJSONObject(0)?.let { messageTimestampMillis(it) } ?: 0L}"
                )
                for (messageIndex in 0 until messages.length()) {
                    val item = messages.optJSONObject(messageIndex) ?: continue
                    val attachments = item.optJSONArray("attachments") ?: JSONArray()
                    if (item.optString("senderID") == sessionUserId && attachments.length() > 0) {
                        val mentionValue = item.opt("mentions")
                        val mentionCount = when (mentionValue) {
                            is JSONObject -> mentionValue.length()
                            is JSONArray -> mentionValue.length()
                            else -> 0
                        }
                        AppDebugLog.record("INFO", "MENTION", "History echo: attachment=true, mentionCount=$mentionCount, everyoneText=${item.optString("body").contains("@everyone", true)}")
                    }
                }
                handler.post {
                    val stillCurrent = threadId == selectedThreadId &&
                        requestId == messageRefreshRequestId && currentScreen == "conversation"
                    if (stillCurrent && !(messages.length() == 0 && currentMessages.length() > 0)) {
                        clearFacebookHistoryRateLimit()
                        val mergedMessages = mergeMessages(currentMessages, messages)
                        val messagesChanged = mergedMessages.toString() != currentMessages.toString()
                        val previousHasMoreMessages = hasMoreMessages
                        currentMessages = mergedMessages
                        if (messages.length() > 0) {
                            hasMoreMessages = result.optBoolean("hasMore", false) || messages.length() >= 30 || currentMessages.length() > messages.length()
                        } else if (currentMessages.length() == 0) {
                            hasMoreMessages = false
                            oldestMessagesButton?.visibility = View.GONE
                        }
                        if (messages.length() > 0) {
                            try { MessageCache.save(this, sessionUserId, threadId, currentMessages) }
                            catch (error: Exception) { android.util.Log.w("OmegAMessages", "Message cache save failed", error) }
                        }
                        if (!messagesChanged && currentMessages.length() > 0) {
                            messageMemoryCache[threadId] = JSONArray(currentMessages.toString())
                            if (previousHasMoreMessages != hasMoreMessages) {
                                renderMessages(currentMessages, scrollToBottom = wasAtBottom)
                            }
                        } else if (currentMessages.length() == 0) {
                            messageListContainer?.removeAllViews()
                            messageListContainer?.addView(label("No messages yet", 13, muted, false).apply {
                                gravity = Gravity.CENTER
                                setPadding(dp(8), dp(24), dp(8), dp(24))
                            })
                        } else renderMessages(currentMessages, scrollToBottom = wasAtBottom)
                        if (threadId == selectedThreadId && currentScreen == "conversation") markRead(threadId)
                    } else if (stillCurrent && messages.length() == 0 && currentMessages.length() == 0) {
                        messageListContainer?.removeAllViews()
                        messageListContainer?.addView(label("No messages yet", 13, muted, false).apply {
                            gravity = Gravity.CENTER
                            setPadding(dp(8), dp(24), dp(8), dp(24))
                        })
                    }
                    finishMessageRefresh(threadId)
                }
            } catch (error: Exception) {
                AppDebugLog.record("ERROR", "MESSAGES", "History load failed after retry: " + safeMessage(error))
                handler.post {
                    val rateLimited = isFacebookHistoryRateLimitError(error)
                    if (rateLimited) recordFacebookHistoryRateLimit(error)
                    if (threadId == selectedThreadId && currentMessages.length() == 0) {
                        messageListContainer?.removeAllViews()
                        val message = if (rateLimited) {
                            "Facebook is temporarily limiting message history. Try again after a short pause."
                        } else {
                            "Could not load messages. Tap to retry."
                        }
                        messageListContainer?.addView(label(message, 13, muted, false)
                            .apply {
                                setPadding(dp(8), dp(20), dp(8), dp(20))
                                if (!rateLimited) setOnClickListener { refreshMessages(threadId) }
                            })
                        if (!rateLimited) toast("Could not load messages: ${safeMessage(error)}")
                    }
                    finishMessageRefresh(threadId)
                }
            }
        }
    }

    private fun finishMessageRefresh(completedThreadId: String) {
        if (messageRefreshInFlightThreadId != completedThreadId) return
        messageRefreshInFlightThreadId = ""
        val callbacks = messageRefreshCallbacks.toList()
        messageRefreshCallbacks.clear()
        callbacks.forEach { it.invoke() }
        val queuedThreadId = messageRefreshQueuedThreadId
        messageRefreshQueuedThreadId = ""
        if (queuedThreadId.isNotBlank() && queuedThreadId == selectedThreadId &&
            currentScreen == "conversation") {
            refreshMessages(queuedThreadId)
        }
    }

    private fun jumpToOldestLoadedMessages(scroll: ScrollView) {
        if (currentScreen != "conversation") return
        // Jump only within the messages already in memory; do not fetch another page.
        // Suppress the near-top pagination listener for this immediate programmatic jump.
        jumpingToOldestLoadedMessages = true
        messageRenderStartIndices[selectedThreadId] = 0
        renderMessages(currentMessages, scrollToBottom = false)
        scroll.post {
            scroll.scrollTo(0, 0)
            // Keep pagination suppressed through the next UI frames so this jump
            // never starts an unnecessary older-message request.
            scroll.postDelayed({
                if (currentScreen == "conversation") jumpingToOldestLoadedMessages = false
            }, 400L)
        }
    }

    private fun loadOlderMessages(threadId: String, onComplete: (() -> Unit)? = null) {
        if (threadId != selectedThreadId || !hasMoreMessages || currentMessages.length() == 0) {
            onComplete?.invoke()
            return
        }
        if (loadingOlderMessages) {
            handler.postDelayed({ loadOlderMessages(threadId, onComplete) }, 180)
            return
        }
        val renderedStart = (messageRenderStartIndices[threadId] ?: (currentMessages.length() - messageRenderWindowSize).coerceAtLeast(0))
            .coerceIn(0, currentMessages.length())
        if (renderedStart > 0) {
            val container = messageListContainer ?: run { onComplete?.invoke(); return }
            val oldHeight = container.height
            val oldScrollY = messageScroll?.scrollY ?: 0
            loadingOlderMessages = true
            val expandedStart = (renderedStart - messageRenderWindowSize).coerceAtLeast(0)
            messageRenderWindowSizes[threadId] = (messageRenderWindowSizes[threadId] ?: messageRenderWindowSize) + (renderedStart - expandedStart)
            messageRenderStartIndices[threadId] = expandedStart
            renderMessages(currentMessages, scrollToBottom = false)
            messageScroll?.post {
                val delta = (container.height - oldHeight).coerceAtLeast(0)
                messageScroll?.scrollTo(0, oldScrollY + delta)
                loadingOlderMessages = false
                onComplete?.invoke()
            } ?: run { loadingOlderMessages = false; onComplete?.invoke() }
            return
        }
        val activeThread = findThread(threadId)
        val activeThreadType = activeThread?.let {
            it.optInt("threadType", it.optInt("thread_type", it.optInt("type", 0)))
        } ?: 0
        // Local cached pages above remain scrollable during cooldown. Only pause
        // the network-backed FCA page; encrypted archive paging is independent.
        if (isFacebookHistoryRateLimitActive() &&
            !isE2EEThread(threadId, activeThread, activeThreadType)) {
            onComplete?.invoke()
            return
        }
        val oldest = currentMessages.optJSONObject(0) ?: run { onComplete?.invoke(); return }
        val before = messageTimestampMillis(oldest) ?: 0L
        if (before <= 0L) {
            hasMoreMessages = false
            renderMessages(currentMessages, scrollToBottom = false)
            onComplete?.invoke()
            return
        }
        loadingOlderMessages = true
        val container = messageListContainer ?: run { loadingOlderMessages = false; onComplete?.invoke(); return }
        // Keep a compact spinner in the visible conversation viewport while the
        // older page is fetched. A text row at index 0 can be clipped above the
        // viewport during scroll restoration, making pagination look instantaneous.
        val indicator = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateDrawable?.setTint(blue)
            contentDescription = "Loading older messages"
            elevation = dp(4).toFloat()
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(surface)
            }
        }
        val indicatorHost = FrameLayout(this).apply {
            addView(indicator, FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER))
        }
        container.addView(indicatorHost, 0, LinearLayout.LayoutParams(-1, dp(52)))
        val oldHeight = container.height
        val oldScrollY = messageScroll?.scrollY ?: 0
        if (isE2EEThread(threadId, activeThread, activeThreadType)) {
            val historyRestored = isE2EEHistoryRestored(sessionUserId)
            if (!historyRestored || !E2EEBridgeManager.isConnected(sessionUserId)) {
                loadingOlderMessages = false
                container.removeView(indicatorHost)
                toast("Restore Messenger Secure Storage history before loading older encrypted messages.")
                onComplete?.invoke()
                return
            }
            val serverThreadKey = activeThread?.optString("serverThreadKey")?.takeIf { it.isNotBlank() && it != "null" } ?: threadId
            E2EEBridgeManager.fetchHistory(
                sessionUserId, threadId, serverThreadKey,
                isE2EEGroupThread(threadId, activeThread, activeThreadType),
                before, 50
            ) { raw, error ->
                handler.post {
                    if (threadId != selectedThreadId) {
                        loadingOlderMessages = false
                        container.removeView(indicatorHost)
                        onComplete?.invoke()
                        return@post
                    }
                    loadingOlderMessages = false
                    container.removeView(indicatorHost)
                    if (error != null) {
                        AppDebugLog.record("WARN", "E2EE", "Older encrypted history page failed: " + error.take(160))
                        toast("Older encrypted messages failed: " + error.take(160))
                        onComplete?.invoke()
                        return@post
                    }
                    try {
                        val (older, hasMoreBefore) = parseE2EEHistoryPage(raw.orEmpty(), threadId)
                        hasMoreMessages = (hasMoreBefore || older.length() >= 50) && older.length() > 0
                        if (older.length() == 0) {
                            hasMoreMessages = false
                            renderMessages(currentMessages, scrollToBottom = false)
                            onComplete?.invoke()
                            return@post
                        }
                        val merged = mergeMessages(older, currentMessages)
                        val newlyAdded = (merged.length() - currentMessages.length()).coerceAtLeast(0)
                        messageRenderWindowSizes[threadId] = (messageRenderWindowSizes[threadId] ?: messageRenderWindowSize) + newlyAdded
                        currentMessages = merged
                        messageMemoryCache[threadId] = JSONArray(merged.toString())
                        try { MessageCache.save(this, sessionUserId, threadId, merged) }
                        catch (saveError: Exception) {
                            AppDebugLog.recordException("WARN", "E2EE", "Encrypted history cache save failed", saveError)
                        }
                        renderMessages(merged, scrollToBottom = false)
                        messageScroll?.post {
                            val delta = (container.height - oldHeight).coerceAtLeast(0)
                            messageScroll?.scrollTo(0, oldScrollY + delta)
                            onComplete?.invoke()
                        }
                    } catch (parseError: Exception) {
                        AppDebugLog.recordException("WARN", "E2EE", "Older encrypted history response could not be parsed", parseError)
                        toast("Could not read older encrypted messages.")
                        onComplete?.invoke()
                    }
                }
            }
            return
        }
        io.execute {
            try {
                val result = FcaBridgeClient.call("messages", JSONObject().put("threadId", threadId).put("limit", 30).put("before", before))
                val older = normalizeMessageOrder(result.optJSONArray("messages") ?: JSONArray())
                AppDebugLog.record(
                    "INFO", "MESSAGES",
                    "Older history page: received=${older.length()}, pages=${result.optInt("pages", 1)}, " +
                        "hasMore=${result.optBoolean("hasMore", false)}, " +
                        "oldestTimestamp=${older.optJSONObject(0)?.let { messageTimestampMillis(it) } ?: 0L}"
                )
                handler.post {
                    if (threadId != selectedThreadId) return@post
                    loadingOlderMessages = false
                    container.removeView(indicatorHost)
                    if (older.length() == 0) {
                        hasMoreMessages = false
                        renderMessages(currentMessages, scrollToBottom = false)
                        onComplete?.invoke()
                        return@post
                    }
                    clearFacebookHistoryRateLimit()
                    val merged = mergeMessages(older, currentMessages)
                    val newlyAdded = (merged.length() - currentMessages.length()).coerceAtLeast(0)
                    messageRenderWindowSizes[threadId] = (messageRenderWindowSizes[threadId] ?: messageRenderWindowSize) + newlyAdded
                    hasMoreMessages = (result.optBoolean("hasMore", false) || older.length() >= 30) &&
                        merged.length() > currentMessages.length()
                    currentMessages = merged
                    try { MessageCache.save(this, sessionUserId, threadId, merged) }
                    catch (error: Exception) { android.util.Log.w("OmegAMessages", "Message cache save failed", error) }
                    renderMessages(merged, scrollToBottom = false)
                    messageScroll?.post {
                        val delta = (container.height - oldHeight).coerceAtLeast(0)
                        messageScroll?.scrollTo(0, oldScrollY + delta)
                        onComplete?.invoke()
                    }
                }
            } catch (error: Exception) {
                handler.post {
                    loadingOlderMessages = false
                    container.removeView(indicatorHost)
                    val rateLimited = isFacebookHistoryRateLimitError(error)
                    if (rateLimited) recordFacebookHistoryRateLimit(error)
                    if (threadId == selectedThreadId && !rateLimited) {
                        toast("Older messages failed: ${safeMessage(error)}")
                    }
                    onComplete?.invoke()
                }
            }
        }
    }

    private fun normalizeMessageOrder(input: JSONArray): JSONArray {
        val out = JSONArray()
        (0 until input.length()).mapNotNull { input.optJSONObject(it) }
            .sortedBy { messageTimestampMillis(it) ?: 0L }
            .forEach { out.put(it) }
        return out
    }

    private fun mergeMessages(older: JSONArray, newer: JSONArray): JSONArray {
        val byId = linkedMapOf<String, JSONObject>()
        for (source in listOf(older, newer)) {
            for (i in 0 until source.length()) {
                val item = source.optJSONObject(i) ?: continue
                val senderKey = item.optString("senderID").ifBlank { item.optString("senderId") }
                val timestampKey = messageTimestampMillis(item)?.toString()
                    ?: item.optString("timestamp").ifBlank { item.optString("timestampMs") }
                // Prefer canonical message ID aliases before a synthetic sender/time key.
                // Previously sender:timestamp won whenever messageID was absent, even when
                // messageId/id existed, splitting one message during cache/server merging.
                val canonicalId = ReplyMetadata.messageId(item)
                val id = canonicalId.ifBlank {
                    if (senderKey.isNotBlank() && timestampKey.isNotBlank()) "$senderKey:$timestampKey"
                    else "anonymous:" + item.toString().hashCode()
                }
                val existing = byId[id]
                var incoming = JSONObject(item.toString())
                if (existing != null) {
                    if (isViewOnceMessage(existing)) incoming.put("isViewOnce", true)
                    // Server refreshes can omit quote fields retained in the local cache.
                    // Preserve them so a reply preview does not vanish after initial render.
                    val replyFields = arrayOf(
                        "replyMetadata", "reply_metadata", "messageReply", "message_reply",
                        "replyTo", "replyToMessage", "repliedToMessage", "replyMessage",
                        "replyMessageId", "reply_message_id", "reply_to_message",
                        "replied_to_message", "quotedMessage", "quoted_message"
                    )
                    for (field in replyFields) {
                        val newValue = incoming.opt(field)
                        val oldValue = existing.opt(field)
                        val newMissing = newValue == null || newValue == JSONObject.NULL ||
                            (newValue is String && newValue.isBlank())
                        val oldPresent = oldValue != null && oldValue != JSONObject.NULL &&
                            !(oldValue is String && oldValue.isBlank())
                        if (newMissing && oldPresent) incoming.put(field, oldValue)
                    }
                }
                if (existing?.optBoolean("isDeleted", false) == true ||
                    existing?.optBoolean("isUnsent", false) == true ||
                    item.optBoolean("isDeleted", false) || item.optBoolean("isUnsent", false)) {
                    val unsent = existing?.optBoolean("isUnsent", false) == true || item.optBoolean("isUnsent", false)
                    if (unsent) {
                        // Keep the last locally available original message instead of replacing
                        // its content with the server's unsend tombstone during reconciliation.
                        fun hasOriginalContent(candidate: JSONObject): Boolean {
                            val body = candidate.optString("body").trim()
                            val isPlaceholder = body.equals("This message was unsent", true) ||
                                body.equals("This message was deleted", true)
                            val attachments = candidate.optJSONArray("attachments") ?: JSONArray()
                            val reactions = candidate.optJSONArray("reactions") ?: JSONArray()
                            return (!isPlaceholder && body.isNotBlank()) || attachments.length() > 0 ||
                                !candidate.isNull("replyToMessage") || reactions.length() > 0
                        }
                        val original = listOfNotNull(existing, item).firstOrNull(::hasOriginalContent)
                            ?: existing ?: item
                        incoming = JSONObject(original.toString())
                        incoming.put("isDeleted", true)
                        incoming.put("isUnsent", true)
                    } else {
                        incoming.put("isDeleted", true)
                        incoming.put("body", "This message was deleted")
                        incoming.put("snippet", "This message was deleted")
                        incoming.put("attachments", JSONArray())
                        incoming.remove("replyToMessage")
                    }
                }
                byId[id] = incoming
            }
        }
        val out = JSONArray()
        byId.values.sortedBy { messageTimestampMillis(it) ?: 0L }.forEach { out.put(it) }
        return out
    }

    private fun messageLoadingRow(text: String): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(12), dp(12), dp(12))
            addView(ProgressBar(this@MainActivity).apply {
                isIndeterminate = true
                indeterminateDrawable?.setTint(blue)
            }, LinearLayout.LayoutParams(dp(18), dp(18)))
            addView(label(text, 12, muted, false).apply {
                setPadding(dp(10), 0, 0, 0)
            })
        }
    }

    private fun isUnsendEvent(event: JSONObject): Boolean = UnsendMessageCache.isUnsendEvent(event)

    private fun applyReadReceiptEvent(event: JSONObject) {
        val threadId = event.optString("threadID").ifBlank { event.optString("threadId") }
        val readerId = event.optString("reader").ifBlank { event.optString("userID") }
        if (threadId.isBlank() || threadId == "null" || readerId.isBlank() || readerId == "null" || readerId == sessionUserId) return
        val rawTime = event.optLong("time", event.optLong("timestamp", 0L))
        val timeMs = if (rawTime in 1 until 1_000_000_000_000L) rawTime * 1000L else rawTime.takeIf { it > 0L } ?: System.currentTimeMillis()
        val receipts = readReceiptTimestampsByThread.getOrPut(threadId) { mutableMapOf() }
        receipts[readerId] = maxOf(receipts[readerId] ?: 0L, timeMs)
        if (currentScreen == "conversation" && selectedThreadId == threadId) {
            renderMessages(JSONArray(currentMessages.toString()))
        } else {
            messageMemoryCache[threadId]?.let { cached ->
                val updated = JSONArray(cached.toString())
                applyCachedReadReceipts(updated, threadId)
                messageMemoryCache[threadId] = updated
            }
        }
        AppDebugLog.record("INFO", "READ_RECEIPT", "Read receipt received: thread=$threadId, reader=$readerId")
    }

    private fun applyCachedReadReceipts(messages: JSONArray, threadId: String) {
        if (threadId.isBlank()) return
        val receipts = readReceiptTimestampsByThread[threadId] ?: return
        for (index in 0 until messages.length()) {
            val message = messages.optJSONObject(index) ?: continue
            message.remove("readBy")
            message.remove("readAt")
        }
        for ((readerId, watermark) in receipts) {
            var targetIndex = -1
            var targetTimestamp = Long.MIN_VALUE
            for (index in 0 until messages.length()) {
                val message = messages.optJSONObject(index) ?: continue
                if (message.optString("senderID") != sessionUserId) continue
                val rawTimestamp = message.optString("timestamp").toLongOrNull() ?: 0L
                val timestamp = if (rawTimestamp in 1 until 1_000_000_000_000L) rawTimestamp * 1000L else rawTimestamp
                if (timestamp > 0L && timestamp > watermark) continue
                if (targetIndex < 0 || timestamp >= targetTimestamp) {
                    targetIndex = index
                    targetTimestamp = timestamp
                }
            }
            if (targetIndex >= 0) {
                val target = messages.optJSONObject(targetIndex) ?: continue
                val readBy = target.optJSONArray("readBy") ?: JSONArray()
                var exists = false
                for (index in 0 until readBy.length()) if (readBy.optString(index) == readerId) exists = true
                if (!exists) readBy.put(readerId)
                target.put("readBy", readBy)
                target.put("readAt", watermark)
            }
        }
    }

    private fun ensureNewE2EEConversationRow(threadId: String, lastMessage: JSONObject) {
        if (threadId.isBlank() || !threadId.matches(Regex("^\\d+$"))) return
        val existing = findThread(threadId)
        val row = existing?.let { JSONObject(it.toString()) } ?: JSONObject()
        val displayName = selectedThreadName.ifBlank {
            existing?.optString("name").orEmpty().ifBlank { "Messenger conversation" }
        }
        val existingParticipants = row.optJSONArray("participants") ?: JSONArray()
        val participants = if (existingParticipants.length() > 0) {
            JSONArray(existingParticipants.toString())
        } else {
            val participant = JSONObject()
                .put("userID", threadId)
                .put("id", threadId)
                .put("name", displayName)
            val photo = existing?.optString("profilePicture").orEmpty()
                .ifBlank { existing?.optString("thumbSrc").orEmpty() }
                .ifBlank { existing?.optString("imageSrc").orEmpty() }
            if (photo.isNotBlank() && photo != "null") {
                participant.put("profilePicture", photo).put("thumbSrc", photo)
            }
            JSONArray().put(participant)
        }
        val timestamp = messageTimestampMillis(lastMessage) ?: System.currentTimeMillis()
        val preview = lastMessage.optString("body").ifBlank { "Attachment" }
            .replace(Regex("\\s+"), " ").take(120)
        val e2eePeerId = existing?.optString("e2eePeerId").orEmpty().ifBlank { threadId }
        val serverThreadKey = existing?.optString("serverThreadKey").orEmpty()
            .takeUnless { it.isBlank() || it == "null" || it == "0" } ?: e2eePeerId
        row.put("threadID", threadId)
            .put("id", threadId)
            .put("name", displayName)
            .put("participants", participants)
            .put("participantIDs", JSONArray().put(threadId))
            .put("isE2EE", true)
            .put("isEncrypted", true)
            .put("isGroup", false)
            .put("serverThreadKey", serverThreadKey)
            .put("e2eePeerId", e2eePeerId)
            .put("folder", "INBOX")
            .put("isArchived", false)
            .put("snippet", preview)
            .put("timestamp", timestamp)
            .put("lastMessageTimestamp", timestamp)
            .put("lastMessage", JSONObject(lastMessage.toString()))
        val currentSnapshot = JSONArray(threadItems.toString())
        threadItems = mergeThreadPages(JSONArray().put(row), currentSnapshot)
        val snapshot = JSONArray(threadItems.toString())
        val accountId = sessionUserId
        threadIo.execute {
            try {
                ThreadCache.save(this, accountId, "INBOX", snapshot)
                AppDebugLog.record("INFO", "INBOX", "Persisted first-message E2EE DM in inbox cache")
            } catch (error: Exception) {
                AppDebugLog.record("WARN", "INBOX",
                    "New E2EE conversation cache save failed: " + safeMessage(error).take(140))
            }
        }
    }

    private fun applyIncomingMessageEvent(event: JSONObject, resolvedThreadId: String = ""): Boolean {
        val nested = event.optJSONObject("message")
        val message = JSONObject(event.toString())
        if (nested != null) {
            val keys = nested.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                message.put(key, nested.opt(key))
            }
        }
        fun value(vararg keys: String): String {
            for (key in keys) {
                val candidate = message.optString(key).trim()
                if (candidate.isNotBlank() && candidate != "null") return candidate
                val outer = event.optString(key).trim()
                if (outer.isNotBlank() && outer != "null") return outer
            }
            return ""
        }
        val metadata = message.optJSONObject("messageMetadata") ?: message.optJSONObject("message_metadata")
        val threadKey = metadata?.optJSONObject("threadKey") ?: metadata?.optJSONObject("thread_key")
        val logData = event.optJSONObject("logMessageData")
        val messageId = value("messageID", "messageId", "message_id", "mid")
            .ifBlank { metadata?.optString("messageId").orEmpty().ifBlank { metadata?.optString("message_id").orEmpty() } }
            .ifBlank { logData?.optString("messageId").orEmpty().ifBlank { logData?.optString("message_id").orEmpty() } }
        val senderId = value("senderID", "senderId", "author")
            .ifBlank { metadata?.optString("actorFbId").orEmpty().ifBlank { metadata?.optString("actor_fbid").orEmpty() } }
            .ifBlank { logData?.optString("actorFbId").orEmpty().ifBlank { logData?.optString("actor_fbid").orEmpty() } }
        val threadId = value("threadID", "threadId")
            .ifBlank {
                threadKey?.optString("threadFbId").orEmpty().ifBlank {
                    threadKey?.optString("thread_fbid").orEmpty().ifBlank {
                        threadKey?.optString("otherUserFbId").orEmpty().ifBlank { threadKey?.optString("other_user_id").orEmpty() }
                    }
                }
            }
            .ifBlank { resolvedThreadId }
        if (messageId.isBlank() || senderId.isBlank() || threadId.isBlank()) return false
        if (!message.has("messageReply")) {
            val reply = event.optJSONObject("messageReply") ?: event.optJSONObject("message_reply")
                ?: nested?.optJSONObject("messageReply") ?: nested?.optJSONObject("message_reply")
            if (reply != null) message.put("messageReply", reply)
        }

        message.put("messageID", messageId)
        message.put("senderID", senderId)
        message.put("threadID", threadId)
        if (message.optString("senderName").isBlank()) {
            val senderName = value("senderName", "authorName")
            if (senderName.isNotBlank()) message.put("senderName", senderName)
        }
        if (message.optString("senderPhoto").isBlank()) {
            val senderPhoto = value("senderPhoto", "authorPhoto", "profilePicture")
            if (senderPhoto.isNotBlank()) message.put("senderPhoto", senderPhoto)
        }
        if (!message.has("timestamp") || message.optString("timestamp").isBlank() || message.optString("timestamp") == "0") {
            val timestamp = value("timestamp", "timestampMs")
                .ifBlank { metadata?.optString("timestamp").orEmpty().ifBlank { metadata?.optString("timestamp_ms").orEmpty() } }
            val timestampMillis = parseTimestampMillis(timestamp)
            if (timestampMillis != null && timestampMillis > 0L) message.put("timestamp", timestampMillis)
            else message.remove("timestamp")
        }
        if (!message.has("body") || message.isNull("body")) {
            val body = value("snippet", "text")
            if (body.isNotBlank()) message.put("body", body)
        }
        if (!message.has("type")) message.put("type", "message")
        val attachments = message.optJSONArray("attachments") ?: JSONArray()
        if (message.optString("body").isBlank() && attachments.length() == 0 && !isViewOnceMessage(message)) {
            return false
        }

        val isActiveConversation = currentScreen == "conversation" && threadId == selectedThreadId
        val existingMessages = if (isActiveConversation) currentMessages else (messageMemoryCache[threadId] ?: JSONArray())
        val merged = mergeMessages(existingMessages, JSONArray().put(message))
        val messagesChanged = merged.toString() != existingMessages.toString()
        if (messagesChanged) {
            messageMemoryCache[threadId] = JSONArray(merged.toString())

            if (isActiveConversation) {
                val wasAtBottom = messageScroll?.let { scroll ->
                    val child = scroll.getChildAt(0)
                    child != null && scroll.scrollY + scroll.height >= child.height - dp(48)
                } ?: true
                currentMessages = merged
                renderMessages(merged, scrollToBottom = wasAtBottom)
            }
        }

        // Update the inbox preview from the exact same normalized message object;
        // do not fetch a second history copy just to update the conversation row.
        val body = message.optString("body").ifBlank { message.optString("text") }.trim()
        val preview = body.replace(Regex("\\s+"), " ").take(120).ifBlank {
            if (attachments.length() > 0) "Attachment" else ""
        }
        val timestampMs = messageTimestampMillis(message) ?: 0L
        var previewChanged = false
        if (preview.isNotBlank()) {
            val updatedRows = mutableListOf<JSONObject>()
            for (index in 0 until threadItems.length()) {
                val row = threadItems.optJSONObject(index) ?: continue
                val copy = JSONObject(row.toString())
                val rowId = copy.optString("threadID").ifBlank { copy.optString("threadId") }.ifBlank { copy.optString("id") }
                val rowServerKey = copy.optString("serverThreadKey").trim()
                val eventServerKey = message.optString("serverThreadKey").trim()
                val matchesThread = rowId == threadId || rowServerKey == threadId ||
                    (eventServerKey.isNotBlank() && (rowId == eventServerKey || rowServerKey == eventServerKey))
                if (matchesThread) {
                    val existingTimestampRaw = maxOf(
                        copy.optLong("lastMessageTimestamp", 0L),
                        copy.optLong("timestamp", 0L),
                        copy.optJSONObject("lastMessage")?.optLong("timestamp", 0L) ?: 0L
                    )
                    val existingTimestamp = if (existingTimestampRaw in 1 until 1_000_000_000_000L) {
                        existingTimestampRaw * 1000L
                    } else existingTimestampRaw
                    if (timestampMs <= 0L || timestampMs >= existingTimestamp) {
                        val existingLastMessageId = copy.optJSONObject("lastMessage")?.optString("messageID").orEmpty()
                        val rowNeedsUpdate = copy.optString("snippet") != preview ||
                            (timestampMs > 0L && (copy.optLong("timestamp", 0L) != timestampMs ||
                                copy.optLong("lastMessageTimestamp", 0L) != timestampMs)) ||
                            existingLastMessageId != messageId
                        if (rowNeedsUpdate) {
                            copy.put("snippet", preview)
                            if (timestampMs > 0L) {
                                copy.put("timestamp", timestampMs)
                                copy.put("lastMessageTimestamp", timestampMs)
                            }
                            copy.put("lastMessage", JSONObject(message.toString()))
                            previewChanged = true
                        }
                    }
                }
                updatedRows.add(copy)
            }
            if (previewChanged) {
                updatedRows.sortByDescending { threadTimestampMillis(it) }
                threadItems = JSONArray().apply { updatedRows.forEach { put(it) } }
                if (currentScreen == "chats") renderThreadRows()
                val threadSnapshot = JSONArray(threadItems.toString())
                val threadUser = sessionUserId
                val folder = currentFolder
                threadIo.execute {
                    try { ThreadCache.save(this, threadUser, folder, threadSnapshot) }
                    catch (error: Exception) { android.util.Log.w("OmegAMessages", "Realtime inbox preview save failed", error) }
                }
            }
        }

        // Persist once, off the UI thread, for both inbox and open-conversation views.
        val cacheSnapshot = JSONArray(merged.toString())
        val cacheUserId = sessionUserId
        io.execute {
            try { MessageCache.save(this, cacheUserId, threadId, cacheSnapshot) }
            catch (error: Exception) { android.util.Log.w("OmegAMessages", "Realtime message cache save failed", error) }
        }
        return messagesChanged || previewChanged
    }

    private fun isReactionEvent(event: JSONObject): Boolean {
        val type = event.optString("type").lowercase()
        val logType = event.optString("logMessageType").lowercase()
        return type.contains("reaction") || logType.contains("reaction") ||
            event.has("reaction") || event.has("reactionEmoji")
    }

    private fun applyReactionEvent(event: JSONObject): Boolean {
        val nested = event.optJSONObject("message") ?: event.optJSONObject("logMessageData")
        val targetKeys = arrayOf("targetMessageID", "targetMessageId", "messageID", "messageId", "message_id", "mid")
        var targetId = ""
        for (key in targetKeys) {
            targetId = event.optString(key).takeIf { it.isNotBlank() && it != "null" }.orEmpty()
            if (targetId.isBlank()) targetId = nested?.optString(key).takeIf { !it.isNullOrBlank() && it != "null" }.orEmpty()
            if (targetId.isNotBlank()) break
        }
        val reactionObject = event.optJSONObject("reaction")
        val emoji = event.optString("reactionEmoji").ifBlank { event.optString("emoji") }
            .ifBlank { reactionObject?.optString("emoji").orEmpty().ifBlank { reactionObject?.optString("reaction").orEmpty() } }
            .ifBlank { event.optString("reaction").takeIf { !it.startsWith("{") }.orEmpty() }
        if (targetId.isBlank() || emoji.isBlank()) return false
        val actorId = event.optString("actorID").ifBlank { event.optString("userID") }
            .ifBlank { event.optString("senderID") }
        val remove = event.optString("action").contains("remove", true) ||
            event.optString("type").contains("remove", true)
        val updated = JSONArray()
        var changed = false
        for (i in 0 until currentMessages.length()) {
            val item = currentMessages.optJSONObject(i) ?: continue
            if (item.optString("messageID") == targetId) {
                val copy = JSONObject(item.toString())
                val reactions = copy.optJSONArray("reactions") ?: JSONArray()
                val kept = JSONArray()
                for (j in 0 until reactions.length()) {
                    val old = reactions.optJSONObject(j) ?: continue
                    val sameActor = actorId.isNotBlank() && old.optString("actorID") == actorId
                    if (!(sameActor && old.optString("emoji") == emoji)) kept.put(old)
                }
                if (!remove) kept.put(JSONObject().put("emoji", emoji).put("actorID", actorId))
                copy.put("reactions", kept)
                updated.put(copy)
                changed = true
            } else {
                updated.put(item)
            }
        }
        if (!changed) return false
        currentMessages = updated
        val reactionSnapshot = JSONArray(updated.toString())
        val reactionUserId = sessionUserId
        val reactionThreadId = selectedThreadId
        io.execute {
            try { MessageCache.save(this, reactionUserId, reactionThreadId, reactionSnapshot) }
            catch (error: Exception) { android.util.Log.w("OmegAMessages", "Reaction cache save failed", error) }
        }
        renderMessages(currentMessages, scrollToBottom = false)
        return true
    }

    private fun applyUnsendEvent(event: JSONObject) {
        val updated = UnsendMessageCache.applyTo(currentMessages, event, selectedThreadId) ?: return
        currentMessages = updated
        messageMemoryCache[selectedThreadId] = JSONArray(updated.toString())
        val unsendSnapshot = JSONArray(updated.toString())
        val unsendUserId = sessionUserId
        val unsendThreadId = selectedThreadId
        io.execute {
            try { MessageCache.save(this, unsendUserId, unsendThreadId, unsendSnapshot) }
            catch (error: Exception) { android.util.Log.w("OmegAMessages", "Deleted message cache save failed", error) }
        }
        renderMessages(updated, scrollToBottom = false)
    }

    private fun systemEventText(message: JSONObject): String {
        fun value(obj: JSONObject?, vararg keys: String): String {
            if (obj == null) return ""
            for (key in keys) {
                val candidate = obj.optString(key).trim()
                if (candidate.isNotBlank() && candidate != "null") return candidate
            }
            return ""
        }
        val data = message.optJSONObject("logMessageData")
        val rawType = value(message, "logMessageType", "eventType", "type").lowercase()
            .replace('-', '_').replace(' ', '_')
        val actor = value(message, "authorName", "senderName", "actorName").ifBlank { "Someone" }
        // FCA uses distinct log types for message actions. Never render a URL/snippet
        // from the underlying message as the text of an unsend/reaction system event.
        when {
            rawType.contains("unsend") || rawType.contains("message_removed") ||
                rawType.contains("message_deleted") ->
                return if (actor == "Someone") "A message was unsent" else "$actor unsent a message"
            rawType.contains("reaction") ->
                return if (actor == "Someone") "Reacted to a message" else "$actor reacted to a message"
            rawType.contains("message_reply") || rawType.contains("reply_message") ->
                return if (actor == "Someone") "Replied to a message" else "$actor replied to a message"
        }
        val serverText = value(message, "logMessageBody", "adminText", "snippet")
        if (serverText.isNotBlank()) return serverText
        val name = value(data, "name", "threadName", "title", "nickname", "newNickname")
        val target = value(data, "participantName", "userName", "targetName", "leftParticipantName")
        val added = data?.optJSONArray("addedParticipants")
        val addedNames = if (added != null) (0 until added.length()).mapNotNull { i ->
            val item = added.opt(i)
            when (item) {
                is JSONObject -> value(item, "name", "fullName", "userName", "id", "userID")
                is String, is Number -> item.toString()
                else -> null
            }
        }.filter { it.isNotBlank() }.joinToString(", ") else ""
        return when {
            rawType.contains("subscribe") || rawType.contains("participant_added") ->
                if (addedNames.isNotBlank()) "$addedNames joined the group" else "A member joined the group"
            rawType.contains("unsubscribe") || rawType.contains("participant_left") ->
                (target.ifBlank { value(data, "leftParticipantFbId", "userID", "participantID") })
                    .let { if (it.isNotBlank()) "$it left the group" else "A member left the group" }
            rawType.contains("thread-name") || rawType.contains("thread_name") ->
                if (name.isNotBlank()) "$actor changed the group name to $name" else "$actor changed the group name"
            rawType.contains("thread-image") || rawType.contains("thread_image") ->
                "$actor changed the group photo"
            rawType.contains("thread-color") || rawType.contains("thread_theme") ->
                "$actor changed the chat theme"
            rawType.contains("thread-icon") || rawType.contains("thread_icon") ->
                "$actor changed the group emoji"
            rawType.contains("user-nickname") || rawType.contains("nickname") ->
                if (name.isNotBlank()) "$actor changed a nickname to $name" else "$actor changed a nickname"
            rawType.contains("thread-admins") || rawType.contains("admins") ->
                "$actor updated group admins"
            rawType.contains("thread-poll") || rawType.contains("group_poll") ->
                "$actor created or updated a poll"
            rawType.contains("thread-call") || rawType.contains("call_log") ->
                "Group call activity"
            rawType.contains("thread-pinned") || rawType.contains("pin_messages") ->
                "$actor pinned a message"
            rawType.contains("unpin-message") || rawType.contains("unpin_messages") ->
                "$actor unpinned a message"
            rawType.contains("approval-queue") || rawType.contains("approval_mode") ->
                "$actor updated group member approval settings"
            rawType.contains("link-status") || rawType.contains("group_link") ->
                "$actor updated the group link settings"
            rawType.contains("magic-words") || rawType.contains("magic_words") ->
                "$actor updated group settings"
            rawType.contains("user-location") ->
                "Location shared"
            rawType.isNotBlank() -> "Group activity"
            else -> "Conversation activity"
        }
    }

    private fun renderMessages(messages: JSONArray, scrollToBottom: Boolean = false) {
        val previousScrollY = messageScroll?.scrollY ?: conversationScrollPositions[selectedThreadId] ?: 0
        applyCachedReadReceipts(messages, selectedThreadId)
        currentMessages = messages
        if (selectedThreadId.isNotBlank()) {
            messageMemoryCache[selectedThreadId] = messages
        }
        val container = messageListContainer ?: return
        val renderStartIndex = if (scrollToBottom) {
            (messages.length() - messageRenderWindowSize).coerceAtLeast(0)
        } else {
            (messageRenderStartIndices[selectedThreadId] ?: (messages.length() - messageRenderWindowSize).coerceAtLeast(0))
                .coerceIn(0, messages.length())
        }
        val renderWindowSize = messageRenderWindowSizes[selectedThreadId] ?: messageRenderWindowSize
        val renderEndIndex = minOf(messages.length(), renderStartIndex + renderWindowSize)
        messageRenderStartIndices[selectedThreadId] = renderStartIndex
        val senderAvatarUrls = linkedMapOf<String, String>()
        fun firstAvatarUrl(source: JSONObject): String =
            listOf("senderPhoto", "authorPhoto", "profilePicture", "thumbSrc", "profileUrl", "avatarUrl", "imageSrc", "photoUrl")
                .asSequence()
                .map { source.optString(it).trim() }
                .firstOrNull { it.startsWith("https://", true) || it.startsWith("http://", true) }
                .orEmpty()
        for (index in renderStartIndex until renderEndIndex) {
            val item = messages.optJSONObject(index) ?: continue
            val senderId = item.optString("senderID").ifBlank { item.optString("senderId") }
            val photo = firstAvatarUrl(item)
            if (senderId.isNotBlank() && photo.isNotBlank() && !senderAvatarUrls.containsKey(senderId)) {
                senderAvatarUrls[senderId] = photo
            }
        }
        val participants = findThread(selectedThreadId)?.optJSONArray("participants") ?: JSONArray()
        for (index in 0 until participants.length()) {
            val participant = participants.optJSONObject(index) ?: continue
            val senderId = participantId(participant)
            if (senderId.isNotBlank() && !senderAvatarUrls.containsKey(senderId)) {
                firstAvatarUrl(participant).takeIf { it.isNotBlank() }?.let { senderAvatarUrls[senderId] = it }
            }
        }
        var avatarMetadataChanged = false
        for (index in renderStartIndex until renderEndIndex) {
            val item = messages.optJSONObject(index) ?: continue
            val senderId = item.optString("senderID").ifBlank { item.optString("senderId") }
            val knownPhoto = senderAvatarUrls[senderId].orEmpty()
            if (senderId.isNotBlank() && knownPhoto.isNotBlank() && firstAvatarUrl(item).isBlank()) {
                item.put("senderPhoto", knownPhoto)
                avatarMetadataChanged = true
            }
        }
        if (avatarMetadataChanged && selectedThreadId.isNotBlank() && sessionUserId.isNotBlank()) {
            val snapshot = JSONArray(messages.toString())
            val accountId = sessionUserId
            val threadId = selectedThreadId
            io.execute {
                try { MessageCache.save(this, accountId, threadId, snapshot) }
                catch (error: Exception) { android.util.Log.w("OmegAMessages", "Avatar metadata cache save failed", error) }
            }
        }
        container.removeAllViews()
        val canRevealOlder = renderStartIndex > 0 || hasMoreMessages
        oldestMessagesButton?.visibility = if (canRevealOlder) View.VISIBLE else View.GONE
        if (canRevealOlder) {
            val olderMessagesLabel = if (renderStartIndex > 0) "↑  Load older messages (" + renderStartIndex + ")" else "↑  Load older messages"
            container.addView(label(olderMessagesLabel, 12, blue, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(12), dp(12), dp(12))
                setOnClickListener { loadOlderMessages(selectedThreadId) }
            })
        }
        var previousMessageDay: String? = null
        for (index in renderStartIndex until renderEndIndex) {
            val message = messages.optJSONObject(index) ?: continue
            val messageTimestamp = messageTimestampMillis(message)
            if (messageTimestamp != null) {
                val messageDay = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT)
                    .format(java.util.Date(messageTimestamp))
                if (messageDay != previousMessageDay) {
                    val dayLabel = formatMessageDayDivider(messageTimestamp)
                    if (dayLabel.isNotBlank()) {
                        container.addView(label(dayLabel, 11, muted, true).apply {
                            gravity = Gravity.CENTER
                            setPadding(dp(14), dp(8), dp(14), dp(8))
                            background = rounded(surface, 16)
                        }, LinearLayout.LayoutParams(-2, -2).apply {
                            gravity = Gravity.CENTER
                            setMargins(0, dp(10), 0, dp(10))
                        })
                    }
                    previousMessageDay = messageDay
                }
            }
            val sender = message.optString("senderID")
            val mine = sender.isNotBlank() && sender == sessionUserId
            val deleted = message.optBoolean("isDeleted", false) || message.optBoolean("isUnsent", false)
            val viewOnceMessage = !deleted && isViewOnceMessage(message)
            // Unsent messages retain their original visible content; only the metadata
            // line changes to "Deleted". Do not replace text/emoji or hide attachments.
            val body = message.optString("body").takeIf { it != "null" }.orEmpty()
            val unavailablePlaceholder = isUnavailableMessage(message)
            val text = if (viewOnceMessage && unavailablePlaceholder) "View once message"
                else if (body.isNotBlank()) body
                else if (viewOnceMessage) "View once message" else message.optString("snippet").takeIf { it != "null" }.orEmpty()
            val attachments = message.optJSONArray("attachments") ?: JSONArray()
            if (message.optString("type") == "event") {
                val eventText = systemEventText(message)
                val eventRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    setPadding(dp(20), dp(9), dp(20), dp(9))
                }
                eventRow.addView(TextView(this).apply {
                    this.text = eventText
                    textSize = 12f
                    setTextColor(muted)
                    gravity = Gravity.CENTER
                    setLineSpacing(dp(2).toFloat(), 1f)
                    maxWidth = (resources.displayMetrics.widthPixels * 0.82f).toInt()
                })
                container.addView(eventRow)
                continue
            }
            if (text.isBlank() && attachments.length() == 0 && message.optString("type") != "message") continue
            val singleEmoji = attachments.length() == 0 && isSingleEmojiMessage(text)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = if (mine) Gravity.END else Gravity.START
                setPadding(0, dp(4), 0, dp(4))
            }
            if (!mine) row.addView(avatarView(senderAvatarUrls[sender].orEmpty().ifBlank { firstAvatarUrl(message) }, message.optString("senderName"), 30).apply {
                isClickable = true
                setOnClickListener { showSenderInfo(message) }
            }, LinearLayout.LayoutParams(dp(30), dp(30)).apply { gravity = Gravity.BOTTOM; setMargins(0, 0, dp(6), 0) })
            val bubble = object : LinearLayout(this@MainActivity) {
                private var swipeDownX = 0f
                private var swipeDownY = 0f
                private var replySwipeClaimed = false
                private var swipeDistance = 0f
                private val replyThreshold get() = dp(72)

                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val maximumBubbleWidth = (resources.displayMetrics.widthPixels * 0.76f).toInt()
                    val parentWidth = when (MeasureSpec.getMode(widthMeasureSpec)) {
                        MeasureSpec.UNSPECIFIED -> maximumBubbleWidth
                        else -> MeasureSpec.getSize(widthMeasureSpec)
                    }
                    val boundedWidth = minOf(maximumBubbleWidth, parentWidth).coerceAtLeast(1)
                    super.onMeasure(
                        MeasureSpec.makeMeasureSpec(boundedWidth, MeasureSpec.AT_MOST),
                        heightMeasureSpec
                    )
                }

                override fun onInterceptTouchEvent(event: android.view.MotionEvent): Boolean {
                    when (event.actionMasked) {
                        android.view.MotionEvent.ACTION_DOWN -> {
                            swipeDownX = event.x
                            swipeDownY = event.y
                            replySwipeClaimed = false
                        }
                        android.view.MotionEvent.ACTION_MOVE -> {
                            val dx = event.x - swipeDownX
                            val dy = event.y - swipeDownY
                            val directionMatches = if (mine) dx < 0f else dx > 0f
                            if (!selectionMode && directionMatches &&
                                kotlin.math.abs(dx) >= dp(12) &&
                                kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.15f) {
                                replySwipeClaimed = true
                                parent?.requestDisallowInterceptTouchEvent(true)
                                return true
                            }
                        }
                        android.view.MotionEvent.ACTION_UP,
                        android.view.MotionEvent.ACTION_CANCEL -> {
                            replySwipeClaimed = false
                        }
                    }
                    return false
                }

                override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
                    when (event.actionMasked) {
                        android.view.MotionEvent.ACTION_MOVE -> if (replySwipeClaimed) {
                            val rawDx = event.x - swipeDownX
                            val direction = if (mine) -1f else 1f
                            swipeDistance = (rawDx * direction).coerceAtLeast(0f)
                            val resisted = (swipeDistance * 0.62f).coerceAtMost(dp(88).toFloat())
                            translationX = resisted * direction
                            invalidate()
                            return true
                        }
                        android.view.MotionEvent.ACTION_UP -> if (replySwipeClaimed) {
                            val shouldReply = swipeDistance >= replyThreshold
                            animate().translationX(0f).setInterpolator(android.view.animation.OvershootInterpolator(0.8f))
                                .setDuration(190).start()
                            if (shouldReply) {
                                setReplyTarget(message)
                                performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                            }
                            replySwipeClaimed = false
                            swipeDistance = 0f
                            return true
                        }
                        android.view.MotionEvent.ACTION_CANCEL -> if (replySwipeClaimed) {
                            animate().translationX(0f).setDuration(160).start()
                            replySwipeClaimed = false
                            swipeDistance = 0f
                            return true
                        }
                    }
                    return super.onTouchEvent(event)
                }
            }.apply {
                orientation = LinearLayout.VERTICAL
                setPadding(if (singleEmoji) 0 else dp(13), if (singleEmoji) 0 else dp(9), if (singleEmoji) 0 else dp(13), if (singleEmoji) 0 else dp(7))
                background = if (singleEmoji) android.graphics.drawable.ColorDrawable(Color.TRANSPARENT) else rounded(if (message.optString("messageID") in selectedMessageIds) Color.rgb(75, 115, 165) else if (mine) Color.rgb(0, 132, 255) else if (themeMode == "LIGHT") Color.rgb(238, 240, 244) else Color.rgb(36, 36, 38), 18)
                isLongClickable = true
                setOnClickListener { if (selectionMode) toggleMessageSelection(message.optString("messageID")) }
                setOnLongClickListener {
                    if (selectionMode) toggleMessageSelection(message.optString("messageID")) else showMessageActions(message, mine, text)
                    true
                }
            }
            if (!mine) bubble.addView(label(senderDisplayName(message), 12, if (themeMode == "LIGHT") Color.rgb(30, 90, 160) else Color.rgb(120, 180, 255), true).apply {
                isClickable = true
                setOnClickListener { showSenderInfo(message) }
            })
            val replied = replyObject(message)
            if (replied?.optBoolean("isReplyPlaceholder", false) == true) {
                fetchReplyTarget(selectedThreadId, replied.optString("messageID"))
            }
            if (replied != null) {
                val quote = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(7), dp(5), dp(8), dp(5))
                    background = rounded(if (mine) Color.rgb(0, 105, 205) else if (themeMode == "LIGHT") Color.rgb(220, 226, 235) else Color.rgb(52, 52, 56), 9)
                }
                quote.addView(View(this).apply {
                    setBackgroundColor(if (mine) Color.WHITE else blue)
                }, LinearLayout.LayoutParams(dp(3), dp(34)))
                val quoteText = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(8), 0, 0, 0)
                }
                val quotedSender = senderDisplayName(replied)
                val quotedBody = replied.optString("body").ifBlank { replied.optString("snippet") }.ifBlank { replied.optString("text") }.ifBlank { replied.optString("messageText") }.ifBlank { if ((replied.optJSONArray("attachments")?.length() ?: 0) > 0) "Attachment" else "Message" }
                quoteText.addView(label("Replying to $quotedSender", 10, if (mine) Color.WHITE else blue, true))
                quoteText.addView(label(quotedBody, 11, if (mine) Color.WHITE else ink, false).apply {
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                quote.addView(quoteText, LinearLayout.LayoutParams(-2, -2))
                bubble.addView(quote, LinearLayout.LayoutParams(-2, -2).apply { setMargins(0, 0, 0, dp(6)) })
            }
            if (text.isNotBlank()) bubble.addView(messageBodyView(text, message.opt("mentions"), mine, singleEmoji))
            if (viewOnceMessage && attachments.length() == 0) {
                bubble.addView(label("◉  View once · Open in browser", 14, blue, true).apply {
                    setPadding(dp(8), dp(12), dp(8), dp(12))
                    isClickable = true
                    isFocusable = true
                    background = selectableBackground()
                    setOnClickListener { openViewOnceMedia(message, 0, "") }
                })
            }
            for (a in 0 until attachments.length()) {
                val attachment = attachments.optJSONObject(a) ?: continue
                val type = attachmentDisplayType(attachment)
                val viewOnce = viewOnceMessage
                val urlKeys = if (type.contains("video") || type.contains("audio")) {
                    listOf("playableUrl", "url", "previewUrl", "thumbnailUrl")
                } else {
                    listOf("url", "previewUrl", "thumbnailUrl", "playableUrl")
                }
                val url = urlKeys.map { attachment.optString(it) }
                    .firstOrNull { it.startsWith("http") }.orEmpty()
                val filename = attachment.optString("fileName").ifBlank { attachment.optString("filename") }.ifBlank { attachment.optString("name") }
                if (viewOnce) {
                    bubble.addView(label("◉  View once · Open in browser", 13, if (mine) Color.WHITE else blue, true).apply {
                        setPadding(dp(8), dp(12), dp(8), dp(12))
                        isClickable = true
                        setOnClickListener { openViewOnceMedia(message, a, url) }
                    })
                    continue
                }
                if (type.contains("photo") || type.contains("image") || type.contains("sticker") || type.contains("animated") || type == "gif") {
                    if (url.isNotBlank()) {
                        val image = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setOnClickListener { openMedia(url) } }
                        bubble.addView(image, LinearLayout.LayoutParams(-1, dp(210)).apply { setMargins(0, dp(5), 0, dp(5)) })
                        loadImage(url, image)
                    } else {
                        val encryptedMedia = attachment.optString("directPath").isNotBlank() && attachment.optString("mediaKey").isNotBlank()
                        bubble.addView(label(if (encryptedMedia) "🔒 Encrypted photo · Tap to download" else "Photo attachment", 13, if (mine) Color.WHITE else if (themeMode == "LIGHT") ink else Color.rgb(230, 230, 235), false).apply {
                            if (encryptedMedia) setOnClickListener { downloadMessageAttachments(message) }
                        })
                    }
                } else {
                    val title = when {
                        type.contains("video") -> "▶ Video"
                        type.contains("audio") -> "♫ Audio"
                        type.contains("file") -> "📄 " + filename.ifBlank { "File" }
                        type.contains("share") -> attachment.optString("title").ifBlank { "Shared link" }
                        else -> "📎 " + filename.ifBlank { "Attachment" }
                    }
                    bubble.addView(label(title, 14, if (mine) Color.WHITE else blue, true).apply {
                        setPadding(dp(4), dp(9), dp(4), dp(9))
                        val encryptedMedia = attachment.optString("directPath").isNotBlank() && attachment.optString("mediaKey").isNotBlank()
                        if (url.isNotBlank()) setOnClickListener { openMedia(url) }
                        else if (encryptedMedia) setOnClickListener { downloadMessageAttachments(message) }
                    })
                    val thumb = attachment.optString("thumbnailUrl").ifBlank { attachment.optString("previewUrl") }
                    if (type.contains("video") && thumb.startsWith("http")) {
                        val image = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setOnClickListener { if (url.isNotBlank()) openMedia(url) } }
                        bubble.addView(image, LinearLayout.LayoutParams(-1, dp(150)))
                        loadImage(thumb, image)
                    }
                }
            }
            val reactionCounts = linkedMapOf<String, Int>()
            fun addReaction(emojiValue: String, countValue: Int = 1) {
                val emoji = emojiValue.trim()
                if (emoji.isNotBlank() && countValue > 0) reactionCounts[emoji] = (reactionCounts[emoji] ?: 0) + countValue
            }
            val reactionSource = message.opt("reactions") ?: message.opt("messageReactions")
                ?: message.opt("reactionSummary") ?: message.opt("reactionsSummary")
            when (reactionSource) {
                is JSONArray -> for (reactionIndex in 0 until reactionSource.length()) {
                    val item = reactionSource.optJSONObject(reactionIndex)
                    if (item != null) {
                        val emoji = item.optString("reaction").ifBlank { item.optString("emoji") }
                            .ifBlank { item.optString("reactionType") }.ifBlank { item.optString("type") }
                        addReaction(emoji, item.optInt("count", 1).coerceAtLeast(1))
                    } else if (reactionSource.opt(reactionIndex) is String) {
                        addReaction(reactionSource.optString(reactionIndex))
                    }
                }
                is JSONObject -> {
                    val nested = reactionSource.optJSONObject("reactions") ?: reactionSource
                    val keys = nested.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val value = nested.opt(key)
                        if (value is Number) addReaction(key, value.toInt())
                        else if (value is JSONObject) {
                            val emoji = value.optString("emoji").ifBlank { key }
                            addReaction(emoji, value.optInt("count", 1).coerceAtLeast(1))
                        }
                    }
                }
                is String -> addReaction(reactionSource)
            }
            if (reactionCounts.isNotEmpty()) {
                val reactionRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(4), 0, 0)
                }
                reactionCounts.forEach { (emoji, count) ->
                    reactionRow.addView(label("$emoji $count", 11, if (mine) Color.WHITE else ink, true).apply {
                        gravity = Gravity.CENTER
                        background = rounded(
                            if (mine) Color.rgb(0, 105, 205)
                            else if (themeMode == "LIGHT") Color.rgb(224, 230, 238)
                            else Color.rgb(37, 48, 68), 14
                        )
                        setPadding(dp(9), dp(4), dp(9), dp(4))
                    }, LinearLayout.LayoutParams(-2, -2).apply { setMargins(0, 0, dp(5), 0) })
                }
                reactionRow.isClickable = true
                reactionRow.setOnClickListener { showReactionDetails(message) }
                bubble.addView(reactionRow)
            }
            val readBy = message.optJSONArray("readBy") ?: JSONArray()
            val seenLabel = if (mine && readBy.length() > 0) {
                if (findThread(selectedThreadId)?.let { isGroupThread(it) } == true) "Seen by ${readBy.length()}" else "Seen"
            } else ""
            val metaText = (if (deleted) "Deleted" else formatTimestamp(message) + "  ·  #" + message.optString("messageID").takeLast(7)) +
                if (seenLabel.isNotBlank()) "  ·  $seenLabel" else ""
            val meta = label(metaText, 9, if (deleted) muted else if (mine) Color.rgb(225, 240, 255) else muted, false)
            bubble.addView(meta.apply { gravity = Gravity.END; setPadding(0, dp(5), 0, 0) })
            fun attachMessageLongPress(target: View) {
                if (target is TextView && target.isTextSelectable) return
                target.isLongClickable = true
                target.setOnLongClickListener {
                    if (selectionMode) toggleMessageSelection(message.optString("messageID"))
                    else showMessageActions(message, mine, text)
                    true
                }
                if (target is ViewGroup) {
                    for (childIndex in 0 until target.childCount) {
                        attachMessageLongPress(target.getChildAt(childIndex))
                    }
                }
            }
            attachMessageLongPress(bubble)
            row.addView(bubble, LinearLayout.LayoutParams(-2, -2))
            container.addView(row)
        }
        messageScroll?.post {
            if (scrollToBottom) {
                val view = messageScroll
                val maxScroll = ((view?.getChildAt(0)?.height ?: 0) - (view?.height ?: 0)).coerceAtLeast(0)
                view?.scrollTo(0, maxScroll)
            } else {
                messageScroll?.scrollTo(0, previousScrollY.coerceAtMost(
                    ((messageScroll?.getChildAt(0)?.height ?: 0) - (messageScroll?.height ?: 0)).coerceAtLeast(0)
                ))
            }
            messageScroll?.let { conversationScrollPositions[selectedThreadId] = it.scrollY }
        }
    }

    /**
     * Keep the same visible message anchored when a history/cache page is prepended.
     * If the reader was already at the newest message, keep the view at the bottom.
     */
    private fun restoreMessageViewportAfterHistoryMerge(
        threadId: String,
        previousContentHeight: Int,
        previousScrollY: Int,
        wasAtBottom: Boolean
    ) {
        messageScroll?.post {
            if (threadId != selectedThreadId || currentScreen != "conversation") return@post
            val view = messageScroll ?: return@post
            val contentHeight = view.getChildAt(0)?.height ?: 0
            val maxScroll = (contentHeight - view.height).coerceAtLeast(0)
            val addedHeight = (contentHeight - previousContentHeight).coerceAtLeast(0)
            val target = if (wasAtBottom) maxScroll else previousScrollY + addedHeight
            view.scrollTo(0, target.coerceIn(0, maxScroll))
            conversationScrollPositions[threadId] = view.scrollY
        }
    }

    private fun senderDisplayName(message: JSONObject): String {
        val direct = message.optString("senderName").ifBlank { message.optString("authorName") }
        if (direct.isNotBlank() && direct != "null" &&
            !direct.equals("Facebook user", true) && !isEncryptedPlaceholderName(direct)) return direct
        val senderId = message.optString("senderID").ifBlank { message.optString("senderId") }
        val thread = findThread(selectedThreadId)
        val participants = thread?.optJSONArray("participants") ?: JSONArray()
        for (i in 0 until participants.length()) {
            val member = participants.optJSONObject(i) ?: continue
            if (participantId(member) == senderId) {
                val resolved = member.optString("name").ifBlank { member.optString("fullName") }
                    .ifBlank { member.optString("firstName") }.ifBlank { member.optString("displayName") }
                if (resolved.isNotBlank() && resolved != "null" && !resolved.equals("Facebook user", true)) return resolved
            }
        }
        return if (senderId == sessionUserId) "You" else "Facebook user"
    }

    private fun replyObject(message: JSONObject): JSONObject? {
        val history = JSONArray()
        for (index in 0 until currentMessages.length()) {
            currentMessages.optJSONObject(index)?.let { history.put(it) }
        }
        val resolved = ReplyMetadata.resolve(message, history)
        val hasReplyMetadata = message.has("replyMetadata") || message.has("reply_metadata") ||
            message.has("messageReply") || message.has("message_reply") ||
            message.has("replyTo") || message.has("replyToMessage") || message.has("repliedToMessage") ||
            message.has("replyMessage") || message.has("replyMessageId") || message.has("reply_message_id") ||
            message.has("reply_to_message") || message.has("replied_to_message") ||
            message.has("quotedMessage") || message.has("quoted_message")
        if (resolved == null && hasReplyMetadata) {
            val messageId = ReplyMetadata.messageId(message)
            if (messageId.isNotBlank() && replyResolutionWarnings.add(messageId)) {
                AppDebugLog.record("WARN", "REPLY",
                    "Reply metadata present but no quoted target could be resolved (history=" + history.length() + ")")
            }
        }
        return resolved
    }

    private fun fetchReplyTarget(threadId: String, targetMessageId: String) {
        if (threadId.isBlank() || targetMessageId.isBlank()) return
        val requestKey = "$threadId:$targetMessageId"
        val now = System.currentTimeMillis()
        replyFetchRetryAfter.entries.removeAll { it.value <= now }
        if ((replyFetchRetryAfter[requestKey] ?: 0L) > now) return
        if (!replyFetchAttempts.add(requestKey)) return
        val activeThread = findThread(threadId)
        val activeThreadType = activeThread?.let {
            it.optInt("threadType", it.optInt("thread_type", it.optInt("type", 0)))
        } ?: 0
        if (isE2EEThread(threadId, activeThread, activeThreadType)) {
            fetchE2EEReplyTarget(threadId, targetMessageId, requestKey, 0)
            return
        }
        io.execute {
            try {
                val response = FcaBridgeClient.call(
                    "messageAction",
                    JSONObject()
                        .put("action", "get")
                        .put("threadId", threadId)
                        .put("messageId", targetMessageId),
                    30_000
                )
                val quoted = response.optJSONObject("message") ?: response
                if (ReplyMetadata.messageId(quoted).isBlank()) quoted.put("messageID", targetMessageId)
                if (quoted.optString("threadID").isBlank()) quoted.put("threadID", threadId)
                if (quoted.optString("body").isBlank()) {
                    val nestedText = quoted.optJSONObject("message")?.optString("text").orEmpty()
                        .ifBlank { quoted.optJSONObject("content")?.optString("body").orEmpty() }
                    if (nestedText.isNotBlank()) quoted.put("body", nestedText)
                }
                handler.post {
                    // Always release the request key, even if the user navigated away.
                    // A later visit can retry instead of being stuck on a permanent placeholder.
                    replyFetchAttempts.remove(requestKey)
                    replyFetchRetryAfter.remove(requestKey)
                    if (threadId != selectedThreadId || currentScreen != "conversation") return@post
                    currentMessages = mergeMessages(JSONArray().put(quoted), currentMessages)
                    messageMemoryCache[threadId] = JSONArray(currentMessages.toString())
                    renderMessages(currentMessages, scrollToBottom = false)
                    val snapshot = JSONArray(currentMessages.toString())
                    val accountId = sessionUserId
                    io.execute {
                        try { MessageCache.save(this, accountId, threadId, snapshot) }
                        catch (saveError: Exception) {
                            android.util.Log.w("OmegAMessages", "Reply target cache save failed", saveError)
                        }
                    }
                }
            } catch (error: Exception) {
                handler.post {
                    replyFetchAttempts.remove(requestKey)
                    replyFetchRetryAfter[requestKey] = System.currentTimeMillis() + 60_000L
                }
                AppDebugLog.record("WARN", "REPLY", "Quoted original message could not be fetched: ${safeMessage(error).take(140)}")
            }
        }
    }

    private fun fetchE2EEReplyTarget(
        threadId: String,
        targetMessageId: String,
        requestKey: String,
        pageAttempt: Int
    ) {
        if (threadId != selectedThreadId || currentScreen != "conversation") {
            replyFetchAttempts.remove(requestKey)
            return
        }
        val alreadyLoaded = (0 until currentMessages.length()).asSequence()
            .mapNotNull { currentMessages.optJSONObject(it) }
            .any { ReplyMetadata.messageId(it) == targetMessageId }
        if (alreadyLoaded) {
            replyFetchAttempts.remove(requestKey)
            replyFetchRetryAfter.remove(requestKey)
            return
        }
        if (pageAttempt >= 3 || !hasMoreMessages || currentMessages.length() == 0) {
            replyFetchAttempts.remove(requestKey)
            replyFetchRetryAfter[requestKey] = System.currentTimeMillis() + 120_000L
            AppDebugLog.record("INFO", "REPLY", "Encrypted reply target was not present in the available local history pages")
            return
        }
        // E2EE message IDs are local encrypted-history IDs. Do not send them to
        // FCA's ordinary messageAction/history endpoint; page the authenticated
        // decrypted history cache instead, and stop after a bounded number of pages.
        loadOlderMessages(threadId) {
            if (threadId != selectedThreadId || currentScreen != "conversation") {
                replyFetchAttempts.remove(requestKey)
                return@loadOlderMessages
            }
            val found = (0 until currentMessages.length()).asSequence()
                .mapNotNull { currentMessages.optJSONObject(it) }
                .any { ReplyMetadata.messageId(it) == targetMessageId }
            if (found) {
                replyFetchAttempts.remove(requestKey)
                replyFetchRetryAfter.remove(requestKey)
                renderMessages(currentMessages, scrollToBottom = false)
            } else if (hasMoreMessages && pageAttempt < 2) {
                fetchE2EEReplyTarget(threadId, targetMessageId, requestKey, pageAttempt + 1)
            } else {
                replyFetchAttempts.remove(requestKey)
                replyFetchRetryAfter[requestKey] = System.currentTimeMillis() + 120_000L
                AppDebugLog.record("INFO", "REPLY", "Encrypted reply target was not found after bounded local history paging")
            }
        }
    }

    private fun setReplyTarget(message: JSONObject?) {
        val targetId = message?.optString("messageID").orEmpty().takeIf { it.isNotBlank() && it != "null" }
        replyToMessageId = targetId
        val row = replyPreviewRow ?: return
        row.removeAllViews()
        if (message == null || targetId == null) {
            row.visibility = View.GONE
            composer?.hint = "Message"
            return
        }
        val sender = senderDisplayName(message)
        val body = message.optString("body").ifBlank { message.optString("snippet") }
            .ifBlank { if ((message.optJSONArray("attachments")?.length() ?: 0) > 0) "Attachment" else " " }
        val textColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        textColumn.addView(label("Replying to $sender", 11, if (themeMode == "LIGHT") Color.rgb(0, 92, 170) else Color.rgb(120, 180, 255), true))
        textColumn.addView(label(body, 12, ink, false).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        row.addView(textColumn, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(label("×", 24, muted, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), 0, dp(6), 0)
            setOnClickListener { setReplyTarget(null) }
            background = selectableBackground(null, 12)
        }, LinearLayout.LayoutParams(dp(38), dp(38)))
        row.visibility = View.VISIBLE
        composer?.hint = "Write a reply…"
        composer?.requestFocus()
    }

    private fun updateMentionSuggestions() {
        val input = composer ?: return
        val panel = mentionSuggestions ?: return
        val cursor = input.selectionStart.coerceIn(0, input.text.length)
        val value = input.text.toString().substring(0, cursor)
        val at = value.lastIndexOf('@')
        if (at < 0 || (at > 0 && !value[at - 1].isWhitespace())) {
            panel.removeAllViews(); panel.visibility = View.GONE; return
        }
        val query = value.substring(at + 1)
        if (query.any { it.isWhitespace() } || query.length > 40 || mentionMembers.isEmpty()) {
            panel.removeAllViews(); panel.visibility = View.GONE; return
        }
        val matches = mentionMembers.filter { member ->
            val name = member.optString("name").ifBlank { member.optString("fullName") }.ifBlank { member.optString("firstName") }
            name.isNotBlank() && (query.isBlank() || name.contains(query, ignoreCase = true))
        }.take(8)
        panel.removeAllViews()
        if (query.isNotBlank() && !("everyone".startsWith(query, ignoreCase = true))) {
            if (matches.isEmpty()) { panel.visibility = View.GONE; return }
        }
        panel.visibility = View.VISIBLE
        if ("everyone".startsWith(query, ignoreCase = true)) {
            val everyone = label("@everyone · Mention everyone", 14, blue, true).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val editable = input.text
                    val currentCursor = input.selectionStart.coerceIn(0, editable.length)
                    val currentAt = editable.toString().substring(0, currentCursor).lastIndexOf('@')
                    if (currentAt < 0) { panel.visibility = View.GONE; return@setOnClickListener }
                    val insertion = "@everyone "
                    editable.replace(currentAt, currentCursor, insertion)
                    val spanEnd = currentAt + "@everyone".length
                    // @everyone is one native thread mention. Never add
                    // overlapping per-member spans to this same text range.
                    input.setSelection(currentAt + insertion.length)
                    panel.removeAllViews(); panel.visibility = View.GONE
                }
            }
            panel.addView(everyone, LinearLayout.LayoutParams(-1, -2))
        }
        matches.forEach { member ->
            val id = member.optString("userID").ifBlank { member.optString("id") }.ifBlank { member.optString("userId") }
            val name = member.optString("name").ifBlank { member.optString("fullName") }.ifBlank { member.optString("firstName") }
            val item = label("@" + name, 14, ink, true).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val editable = input.text
                    val currentCursor = input.selectionStart.coerceIn(0, editable.length)
                    val currentText = editable.toString()
                    val currentAt = currentText.substring(0, currentCursor).lastIndexOf('@')
                    if (currentAt < 0) { panel.visibility = View.GONE; return@setOnClickListener }
                    val end = currentCursor
                    val insertion = "@" + name + " "
                    editable.replace(currentAt, end, insertion)
                    val spanEnd = currentAt + insertion.trimEnd().length
                    editable.setSpan(MentionSpan(blue, id, insertion.trimEnd()), currentAt, spanEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    input.setSelection(currentAt + insertion.length)
                    panel.removeAllViews(); panel.visibility = View.GONE
                }
            }
            panel.addView(item, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun isSingleEmojiMessage(value: String): Boolean {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return false
        val points = trimmed.codePoints().toArray()
        if (points.isEmpty() || points.size > 8) return false
        return points.all { point ->
            point in 0x1F000..0x1FAFF || point in 0x2600..0x27BF ||
                point in 0x1F1E6..0x1F1FF || point in 0x1F3FB..0x1F3FF ||
                point == 0x200D || point == 0xFE0F || point == 0x20E3 ||
                point in 0xE0020..0xE007F
        }
    }

    private fun installSelectableTextActions(target: TextView, preserveLinks: Boolean = false) {
        target.setTextIsSelectable(true)
        if (preserveLinks) target.movementMethod = android.text.method.LinkMovementMethod.getInstance()
        target.customSelectionActionModeCallback = object : ActionMode.Callback {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(0, 1, 0, "Copy")
                menu.add(0, 2, 1, "Copy to end")
                menu.add(0, 3, 2, "Copy all")
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = true

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                val length = target.text.length
                val start = minOf(target.selectionStart, target.selectionEnd).coerceAtLeast(0)
                val end = maxOf(target.selectionStart, target.selectionEnd).coerceIn(0, length)
                val selected = when (item.itemId) {
                    1 -> if (end > start) target.text.subSequence(start, end).toString() else ""
                    2 -> if (target.selectionStart >= 0 || target.selectionEnd >= 0)
                        target.text.subSequence(start.coerceAtMost(length), length).toString() else ""
                    3 -> target.text.toString()
                    else -> return false
                }
                if (selected.isEmpty()) return false
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Selected text", selected))
                mode.finish()
                toast("Copied")
                return true
            }

            override fun onDestroyActionMode(mode: ActionMode) = Unit
        }
    }

    private fun messageBodyView(body: String, mentionValue: Any?, mine: Boolean, singleEmoji: Boolean = false): TextView {
        val styled = SpannableStringBuilder(body)
        val entries = mutableListOf<Pair<String, String>>()
        fun addMention(idValue: String, tagValue: String, offsetValue: Int = -1, lengthValue: Int = -1) {
            val id = idValue.trim()
            var tag = tagValue.trim()
            if (tag.isBlank() && offsetValue >= 0 && lengthValue > 0) {
                val start = if (offsetValue > 0 && offsetValue <= body.length && body[offsetValue - 1] == '@') offsetValue - 1 else offsetValue
                val length = if (start < offsetValue) lengthValue + 1 else lengthValue
                if (start >= 0 && start + length <= body.length) tag = body.substring(start, start + length)
            }
            if (tag.isNotBlank()) entries.add(id to tag)
        }
        when (mentionValue) {
            is JSONObject -> {
                val keys = mentionValue.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    when (val value = mentionValue.opt(key)) {
                        is JSONObject -> addMention(
                            value.optString("userID").ifBlank { value.optString("user_id").ifBlank { value.optString("id").ifBlank { key } } },
                            value.optString("tag").ifBlank { value.optString("name").ifBlank { value.optString("text") } },
                            value.optInt("offset", value.optInt("fromIndex", value.optInt("mentionOffset", -1))),
                            value.optInt("length", value.optInt("mentionLength", -1))
                        )
                        else -> addMention(key, value?.toString().orEmpty())
                    }
                }
            }
            is JSONArray -> {
                for (index in 0 until mentionValue.length()) {
                    val item = mentionValue.optJSONObject(index)
                    if (item != null) {
                        addMention(
                            item.optString("userID").ifBlank { item.optString("user_id").ifBlank { item.optString("id").ifBlank { item.optString("recipientID") } } },
                            item.optString("tag").ifBlank { item.optString("name").ifBlank { item.optString("text").ifBlank { item.optString("mention") } } },
                            item.optInt("offset", item.optInt("fromIndex", item.optInt("mentionOffset", -1))),
                            item.optInt("length", item.optInt("mentionLength", -1))
                        )
                    }
                }
            }
        }
        val appliedRanges = mutableSetOf<Pair<Int, Int>>()
        entries.forEach { (userId, rawValue) ->
            val clean = rawValue.removePrefix("@")
            val variants = listOf("@$clean", rawValue, clean).filter { it.isNotBlank() }.distinct()
            var found = false
            for (variant in variants) {
                var from = 0
                while (from < body.length) {
                    val index = body.indexOf(variant, from, ignoreCase = false)
                    if (index < 0) break
                    val end = index + variant.length
                    if (appliedRanges.add(index to end)) {
                        styled.setSpan(
                            ForegroundColorSpan(if (mine) Color.rgb(220, 240, 255) else blue),
                            index, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        styled.setSpan(android.text.style.StyleSpan(Typeface.BOLD), index, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        if (userId.matches(Regex("^\\d+$"))) {
                            styled.setSpan(object : android.text.style.ClickableSpan() {
                                override fun onClick(widget: View) {
                                    if (userId == selectedThreadId) showConversationInfo(findThread(selectedThreadId))
                                    else openFacebookProfileInApp(userId)
                                }
                                override fun updateDrawState(ds: android.text.TextPaint) {
                                    ds.color = if (mine) Color.rgb(220, 240, 255) else blue
                                    ds.isUnderlineText = false
                                    ds.isFakeBoldText = true
                                }
                            }, index, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                    }
                    found = true
                    from = end
                }
                if (found) break
            }
        }
        return TextView(this).apply {
            text = styled
            textSize = if (singleEmoji) 43f else 15f
            gravity = Gravity.START
            setTextColor(if (mine || themeMode == "DARK") Color.WHITE else ink)
            highlightColor = Color.TRANSPARENT
            includeFontPadding = true
            this@MainActivity.installSelectableTextActions(this, preserveLinks = true)
        }
    }

        private fun startUploadForegroundService() {
        val intent = Intent(this, UploadForegroundService::class.java)
            .setAction(UploadForegroundService.ACTION_START)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
        else startService(intent)
    }

    private fun stopUploadForegroundService() {
        stopService(Intent(this, UploadForegroundService::class.java))
    }

    private fun optimizeImageAttachment(uri: Uri, mimeType: String): Pair<ByteArray, String>? {
        if (!mimeType.startsWith("image/") || mimeType == "image/gif" || mimeType == "image/svg+xml") return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bitmap = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
            try {
                val output = java.io.ByteArrayOutputStream()
                if (!bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 82, output)) return null
                val compressed = output.toByteArray()
                val originalLength = contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
                if (compressed.isEmpty() || (originalLength > 0 && compressed.size >= originalLength)) null
                else Pair(compressed, "image/webp")
            } finally {
                bitmap.recycle()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun installComposerFormattingToolbar(target: EditText) {
        target.customSelectionActionModeCallback = object : ActionMode.Callback {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(0, 1, 0, "Bold").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                menu.add(0, 2, 1, "Italic").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                menu.add(0, 3, 2, "Strike").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                menu.add(0, 4, 3, "Mono").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                menu.add(0, 5, 4, "Copy").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
                menu.add(0, 7, 5, "Cut").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
                menu.add(0, 8, 6, "Paste").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
                menu.add(0, 6, 7, "Select all").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = true

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                val start = target.selectionStart
                val end = target.selectionEnd
                when (item.itemId) {
                    1, 2, 3, 4 -> {
                        if (start >= 0 && end > start) {
                            val editable = target.text
                            when (item.itemId) {
                                1 -> editable.setSpan(StyleSpan(Typeface.BOLD), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                                2 -> editable.setSpan(StyleSpan(Typeface.ITALIC), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                                3 -> editable.setSpan(StrikethroughSpan(), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                                4 -> editable.setSpan(TypefaceSpan("monospace"), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                            }
                        }
                    }
                    5, 7 -> if (start >= 0 && end > start) {
                        val selected = target.text.subSequence(start, end).toString()
                        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("Message text", selected))
                        if (item.itemId == 7) target.text.delete(start, end) else toast("Copied")
                    }
                    8 -> {
                        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val clip = if (clipboard.hasPrimaryClip()) clipboard.primaryClip else null
                        val pasted = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString()
                        if (pasted != null) {
                            val replaceStart = if (start >= 0 && end > start) start else target.selectionStart.coerceAtLeast(0)
                            val replaceEnd = if (start >= 0 && end > start) end else replaceStart
                            target.text.replace(replaceStart, replaceEnd, pasted)
                        }
                    }
                    6 -> target.selectAll()
                    else -> return false
                }
                mode.finish()
                return true
            }

            override fun onDestroyActionMode(mode: ActionMode) = Unit
        }
    }

    // FCA currently sends plain text only. Serialize supported formatting as Unicode
    // styled characters so recipients see it in any Messenger client. Bengali and
    // other scripts without mathematical alphabet variants remain unchanged.
    private fun serializeComposerText(value: CharSequence?): Pair<String, IntArray> {
        val source = value?.toString().orEmpty()
        val spanned = value as? Spanned
        val output = StringBuilder()
        val offsets = IntArray(source.length + 1)
        val protectedMention = BooleanArray(source.length)
        Regex("(?<![\\w@])@everyone(?![\\w])", RegexOption.IGNORE_CASE).findAll(source).forEach { match ->
            for (position in match.range) protectedMention[position] = true
        }
        var index = 0
        while (index < source.length) {
            val codePoint = source.codePointAt(index)
            val width = Character.charCount(codePoint)
            offsets[index] = output.length
            if (width == 2) offsets[index + 1] = output.length
            val mentionSpan = spanned?.getSpans(index, index + width, MentionSpan::class.java)?.isNotEmpty() == true
            val skipFormatting = mentionSpan || protectedMention[index]
            var style = 0
            if (!skipFormatting) {
                spanned?.getSpans(index, index + width, StyleSpan::class.java)?.forEach { style = style or it.style }
            }
            val monospace = !skipFormatting && spanned?.getSpans(index, index + width, TypefaceSpan::class.java)
                ?.any { it.family.equals("monospace", ignoreCase = true) } == true
            val strike = !skipFormatting && spanned?.getSpans(index, index + width, StrikethroughSpan::class.java)
                ?.isNotEmpty() == true
            val rendered = if (skipFormatting) codePoint else styledUnicodeCodePoint(codePoint, style, monospace)
            output.appendCodePoint(rendered)
            if (strike && Character.isLetterOrDigit(codePoint)) output.append('\u0336')
            index += width
            offsets[index] = output.length
        }
        offsets[source.length] = output.length
        return Pair(output.toString(), offsets)
    }

    private fun styledUnicodeCodePoint(codePoint: Int, style: Int, monospace: Boolean): Int {
        if (codePoint > 0xFFFF) return codePoint
        val char = codePoint.toChar()
        if (monospace) {
            return when (char) {
                in 'A'..'Z' -> 0x1D670 + (char - 'A')
                in 'a'..'z' -> 0x1D68A + (char - 'a')
                in '0'..'9' -> 0x1D7F6 + (char - '0')
                else -> codePoint
            }
        }
        val bold = style and Typeface.BOLD != 0
        val italic = style and Typeface.ITALIC != 0
        return when {
            bold && italic -> when (char) {
                in 'A'..'Z' -> 0x1D468 + (char - 'A')
                in 'a'..'z' -> 0x1D482 + (char - 'a')
                else -> codePoint
            }
            bold -> when (char) {
                in 'A'..'Z' -> 0x1D400 + (char - 'A')
                in 'a'..'z' -> 0x1D41A + (char - 'a')
                in '0'..'9' -> 0x1D7CE + (char - '0')
                else -> codePoint
            }
            italic -> when (char) {
                in 'A'..'Z' -> 0x1D434 + (char - 'A')
                in 'a'..'z' -> if (char == 'h') 0x210E else 0x1D44E + (char - 'a')
                else -> codePoint
            }
            else -> codePoint
        }
    }

    private fun sendCurrentMessage() {
        val threadId = selectedThreadId
        val editableAtSend = composer?.text
        val sourceBody = editableAtSend?.toString().orEmpty()
        val serializedText = serializeComposerText(editableAtSend)
        val body = serializedText.first
        val sourceToSentOffset = serializedText.second
        val attachmentUri = pendingAttachment
        val attachmentName = pendingAttachmentName
        val activeThread = findThread(threadId)
        val activeThreadType = activeThread?.let { it.optInt("threadType", it.optInt("thread_type", it.optInt("type", 0))) } ?: 0
        // A brand-new Messenger DM may not have a local-sync thread row yet.
        // It is still a direct E2EE conversation: route it to the peer JID instead
        // of creating a legacy plaintext Mercury thread on the first message.
        val newEncryptedDirectConversation = selectedThreadIsNewConversation &&
            threadId.matches(Regex("^\\d+$"))
        val encryptedThread = isE2EEThread(threadId, activeThread, activeThreadType) ||
            newEncryptedDirectConversation
        val isE2EEGroup = isE2EEGroupThread(threadId, activeThread, activeThreadType)
        val encryptedSendThreadId = if (!isE2EEGroup) {
            activeThread?.optString("e2eePeerId").orEmpty()
                .takeIf { it.isNotBlank() && it != "null" } ?: threadId
        } else threadId
        val effectiveType = effectiveThreadType(threadId, activeThreadType)
        AppDebugLog.record("INFO", "E2EE",
            "Outgoing message routing: threadType=" + effectiveType + " encrypted=" + encryptedThread +
                " newDirect=" + newEncryptedDirectConversation + " group=" + isE2EEGroup)
        if (encryptedThread && !E2EEBridgeManager.isConnected(sessionUserId)) {
            toast("Secure messaging is still connecting. Please try sending again shortly.")
            return
        }
        val originalImage = sendOriginalImage
        val mentionPayload = JSONArray()
        val explicitMentionRanges = mutableSetOf<Pair<Int, Int>>()
        if (editableAtSend is Spannable) {
            val spans = editableAtSend.getSpans(0, editableAtSend.length, MentionSpan::class.java)
            for (span in spans) {
                val start = editableAtSend.getSpanStart(span)
                val end = editableAtSend.getSpanEnd(span)
                if (start >= 0 && end > start && end <= sourceBody.length) {
                    val tag = sourceBody.substring(start, end)
                    if (tag == span.expectedTag && tag.startsWith("@") && tag.length > 1) {
                        mentionPayload.put(JSONObject().put("id", span.userId).put("tag", tag)
                            .put("fromIndex", sourceToSentOffset[start]))
                        explicitMentionRanges.add(Pair(start, end))
                    }
                }
            }
        }
        // Typing @everyone manually must work too; it must not depend on tapping
        // the suggestion row to create the hidden mention spans.
        val everyoneRegex = Regex("(?<![\\w@])@everyone(?![\\w])", RegexOption.IGNORE_CASE)
        everyoneRegex.findAll(sourceBody).forEach { match ->
            if (explicitMentionRanges.contains(Pair(match.range.first, match.range.last + 1))) return@forEach
            // Messenger's native @everyone entity is a single THREAD mention whose
            // ID is the group thread ID, not one overlapping profile mention per member.
            val activeThread = findThread(threadId)
            val participantCount = activeThread?.optJSONArray("participants")?.length() ?: 0
            val isGroupThread = activeThread != null &&
                (activeThread.optBoolean("isGroup", false) || participantCount > 2)
            if (isGroupThread && threadId.matches(Regex("^\\d+$"))) {
                mentionPayload.put(JSONObject()
                    .put("id", threadId)
                    .put("tag", match.value)
                    .put("fromIndex", sourceToSentOffset[match.range.first])
                    .put("type", "t"))
            }
        }
        if ((body.isBlank() && attachmentUri == null) || sendInFlight) return
        sendInFlight = true
        uploadCancelRequested = false
        if (attachmentUri != null) startUploadForegroundService()
        // Keep text entry available while the attachment is uploading.
        composer?.isEnabled = true
        sendButton?.isEnabled = false
        sendButton?.text = "…"
        sendStatus?.text = "Sending message…"
        sendStatus?.visibility = View.VISIBLE
        composer?.setText("")
        val pending = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = rounded(blue, 18)
        }
        val pendingText = body.ifBlank { attachmentName.ifBlank { "Attachment" } }
        if (replyToMessageId != null) {
            val target = (0 until currentMessages.length()).mapNotNull { currentMessages.optJSONObject(it) }
                .firstOrNull { it.optString("messageID") == replyToMessageId }
            if (target != null) {
                val quote = target.optString("senderName").ifBlank { "Reply" } + ": " +
                    target.optString("body").ifBlank { target.optString("snippet") }
                pending.addView(label(quote, 11, Color.WHITE, false).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
            }
        }
        pending.addView(label(pendingText, 15, Color.WHITE, false))
        pendingProgressLabel = label(
            if (attachmentUri != null) "Preparing attachment…" else "Sending…",
            10,
            Color.rgb(220, 230, 255),
            false
        ).apply { setPadding(0, dp(3), 0, 0) }
        pending.addView(pendingProgressLabel)
        pendingUploadProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Color.argb(80, 255, 255, 255))
        }
        pending.addView(pendingUploadProgressBar, LinearLayout.LayoutParams(-1, dp(4)).apply {
            topMargin = dp(5)
        })
        val pendingRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(4), 0, dp(4))
            addView(pending, LinearLayout.LayoutParams((resources.displayMetrics.widthPixels * 0.76f).toInt(), -2))
        }
        val cancelUpload = actionButton("Cancel").apply {
            textSize = 10f
            minWidth = 0
            setPadding(dp(5), 0, dp(5), 0)
            setOnClickListener {
                if (!sendInFlight || uploadCancelRequested) return@setOnClickListener
                uploadCancelRequested = true
                text = "Canceling…"
                isEnabled = false
                sendStatus?.text = "Canceling upload…"
                Thread {
                    try { FcaBridgeClient.call("cancelUpload", JSONObject(), 5000) }
                    catch (_: Exception) { }
                }.start()
            }
        }
        if (attachmentUri != null) pendingRow.addView(cancelUpload, LinearLayout.LayoutParams(dp(62), dp(34)).apply {
            setMargins(dp(6), 0, 0, 0)
        })
        pendingSendView = pendingRow
        messageListContainer?.addView(pendingRow)
        messageScroll?.post { messageScroll?.fullScroll(View.FOCUS_DOWN) }
        var resolvedThreadId = threadId
        val newConversation = selectedThreadIsNewConversation && !encryptedThread
        io.execute {
            var encryptedMediaBytes: ByteArray? = null
            var encryptedMediaName = ""
            var encryptedMediaMime = ""
            var encryptedMediaType = ""
            try {
                val payload = JSONObject().put("threadId", threadId).put("body", body)
                    .put("newConversation", newConversation)
                if (mentionPayload.length() > 0) payload.put("mentions", mentionPayload)
                replyToMessageId?.let { payload.put("replyToMessage", it) }
                if (replyToMessageId != null) {
                    val target = (0 until currentMessages.length()).mapNotNull { currentMessages.optJSONObject(it) }
                        .firstOrNull { it.optString("messageID") == replyToMessageId }
                    if (target != null) payload.put("replyPreview", JSONObject()
                        .put("messageID", replyToMessageId)
                        .put("senderName", target.optString("senderName"))
                        .put("body", target.optString("body").ifBlank { target.optString("snippet") }))
                }
                var attachmentTotalBytes = 0L
                if (attachmentUri != null) {
                    val originalName = contentResolver.query(
                        attachmentUri,
                        arrayOf(OpenableColumns.DISPLAY_NAME),
                        null, null, null
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0) else null
                    } ?: "attachment.bin"
                    val originalType = contentResolver.getType(attachmentUri) ?: "application/octet-stream"
                    val optimizedImage = if (originalImage) null else optimizeImageAttachment(attachmentUri, originalType)
                    val bytes = optimizedImage?.first ?: (contentResolver.openInputStream(attachmentUri)?.use { input ->
                        val buffer = ByteArray(8192)
                        val output = java.io.ByteArrayOutputStream()
                        var total = 0
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > 20 * 1024 * 1024) throw IOException("Attachment exceeds 20 MB")
                            output.write(buffer, 0, count)
                        }
                        output.toByteArray()
                    } ?: throw IOException("Could not read selected attachment"))
                    if (bytes.isEmpty() || bytes.size > 20 * 1024 * 1024) throw IOException("Attachment must be between 1 byte and 20 MB")
                    val attachmentName = if (optimizedImage != null) {
                        originalName.substringBeforeLast('.', originalName) + ".webp"
                    } else originalName
                    val attachmentType = optimizedImage?.second ?: if (originalName.endsWith(".wav", true)) "audio/wav" else originalType
                    attachmentTotalBytes = bytes.size.toLong()
                    handler.post {
                        pendingProgressLabel?.text = "Sending: 0 KB / ${formatUploadSize(attachmentTotalBytes)}"
                        pendingUploadProgressBar?.progress = 0
                    }
                    if (encryptedThread) {
                        encryptedMediaBytes = bytes
                        encryptedMediaName = attachmentName
                        encryptedMediaMime = attachmentType
                        encryptedMediaType = inferMediaType(attachmentType, attachmentName)
                        AppDebugLog.record("INFO", "ATTACHMENT",
                            "Selected attachment: mime=${attachmentType.substringBefore(';').take(80)}, bytes=${bytes.size}, " +
                                "encrypted=true, classified=$encryptedMediaType, extension=${attachmentName.substringAfterLast('.', "").lowercase().take(12)}"
                        )
                    } else {
                        payload.put("attachmentBase64", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
                        payload.put("attachmentName", attachmentName)
                        payload.put("attachmentType", attachmentType)
                        bytes.fill(0)
                    }
                }
                if (uploadCancelRequested) throw IOException("Attachment upload canceled")
                AppDebugLog.record("INFO", "MESSAGING", "User-initiated send started: newConversation=$newConversation, thread=$threadId")
                AppDebugLog.record("INFO", "MENTION", "Outgoing send: mentionCount=${mentionPayload.length()}, attachment=${attachmentUri != null}, bodyLength=${body.length}")
                payload.put("userInitiated", true)
                if (encryptedThread) {
                    val replySenderId = if (replyToMessageId.isNullOrBlank()) "" else {
                        (0 until currentMessages.length()).mapNotNull { currentMessages.optJSONObject(it) }
                            .firstOrNull { it.optString("messageID") == replyToMessageId }
                            ?.optString("senderID").orEmpty()
                    }
                    val replySenderJid = if (replySenderId.isBlank()) "" else "$replySenderId@msgr"
                    val sent = if (encryptedMediaBytes != null) {
                        sendEncryptedMediaBlocking(encryptedSendThreadId, isE2EEGroup, encryptedMediaType, encryptedMediaBytes!!,
                            encryptedMediaMime, encryptedMediaName, body, replyToMessageId.orEmpty(), replySenderJid)
                    } else {
                        sendEncryptedTextBlocking(encryptedSendThreadId, isE2EEGroup, body, replyToMessageId.orEmpty(), replySenderJid)
                    }
                    encryptedMediaBytes?.fill(0)
                    encryptedMediaBytes = null
                    val hasSeparateEncryptedCaption = encryptedMediaType.isNotBlank() &&
                        encryptedMediaType !in setOf("image", "video") && body.isNotBlank()
                    val localMessage = JSONObject()
                        .put("messageID", sent.optString("messageId"))
                        .put("threadID", threadId)
                        .put("senderID", sessionUserId)
                        .put("senderName", "You")
                        // Audio/document captions are sent as their own encrypted text
                        // message, so never render the caption inside the media bubble.
                        .put("body", if (hasSeparateEncryptedCaption) "" else body)
                        .put("timestamp", sent.optLong("timestampMs", System.currentTimeMillis()))
                        .put("type", "message")
                        .put("isE2EE", true)
                    if (!replyToMessageId.isNullOrBlank()) {
                        val replyTarget = (0 until currentMessages.length()).mapNotNull { currentMessages.optJSONObject(it) }
                            .firstOrNull { it.optString("messageID") == replyToMessageId }
                        val reply = JSONObject()
                            .put("messageID", replyToMessageId)
                            .put("messageId", replyToMessageId)
                        if (replySenderId.isNotBlank()) {
                            reply.put("senderID", replySenderId)
                            reply.put("senderId", replySenderId)
                        }
                        val preview = replyTarget?.optString("body").orEmpty()
                            .ifBlank { replyTarget?.optString("snippet").orEmpty() }
                        if (preview.isNotBlank()) reply.put("body", preview)
                        localMessage.put("replyTo", reply)
                    }
                    if (encryptedMediaType.isNotBlank()) localMessage.put("attachments", JSONArray().put(
                        JSONObject().put("type", encryptedMediaType).put("fileName", encryptedMediaName)
                            .put("mimeType", encryptedMediaMime)
                    ))
                    handler.post {
                        if (newEncryptedDirectConversation) {
                            ensureNewE2EEConversationRow(threadId, localMessage)
                        }
                        applyIncomingMessageEvent(localMessage)
                        if (hasSeparateEncryptedCaption) {
                            val captionMessageId = sent.optString("captionMessageId")
                            if (captionMessageId.isNotBlank()) {
                                val captionMessage = JSONObject()
                                    .put("messageID", captionMessageId)
                                    .put("threadID", threadId)
                                    .put("senderID", sessionUserId)
                                    .put("senderName", "You")
                                    .put("body", body)
                                    .put("timestamp", sent.optLong("captionTimestampMs", System.currentTimeMillis()))
                                    .put("type", "message")
                                    .put("isE2EE", true)
                                localMessage.optJSONObject("replyTo")?.let {
                                    captionMessage.put("replyTo", JSONObject(it.toString()))
                                }
                                applyIncomingMessageEvent(captionMessage)
                            }
                        }
                    }
                } else {
                    val sendResponse = FcaBridgeClient.call("send", payload, 120_000) { loadedBytes, totalBytes ->
                        if (attachmentUri != null && attachmentTotalBytes > 0L && totalBytes > 0L) {
                            val fraction = (loadedBytes.toDouble() / totalBytes.toDouble()).coerceIn(0.0, 1.0)
                            val shownLoaded = (attachmentTotalBytes * fraction).toLong().coerceIn(0L, attachmentTotalBytes)
                            val percent = (fraction * 100.0).toInt().coerceIn(0, 99)
                            handler.post {
                                pendingProgressLabel?.text =
                                    "Sending: " + formatUploadSize(shownLoaded) + " / " + formatUploadSize(attachmentTotalBytes) + " · " + percent + "%"
                                pendingUploadProgressBar?.progress = percent
                            }
                        }
                    }
                    val returnedThreadId = sendResponse.optJSONObject("result")?.optString("threadID").orEmpty()
                    if (returnedThreadId.isNotBlank() && returnedThreadId != "null") resolvedThreadId = returnedThreadId
                    AppDebugLog.record("INFO", "MESSAGING", "User-initiated send accepted: thread=$resolvedThreadId, message=" +
                        sendResponse.optJSONObject("result")?.optString("messageID").orEmpty())
                }
                handler.post {
                    if (selectedThreadId == threadId) {
                        selectedThreadIsNewConversation = false
                        if (resolvedThreadId != threadId) {
                            selectedThreadId = resolvedThreadId
                            messageMemoryCache.remove(threadId)?.let { messageMemoryCache[resolvedThreadId] = it }
                            if (isChatHeadWindow) intent.putExtra(ChatHeadActivity.EXTRA_THREAD_ID, resolvedThreadId)
                        }
                    }
                    pendingProgressLabel?.text = "Sent"
                    stopUploadProgressPolling()
                    stopUploadForegroundService()
                    // Keep the optimistic bubble visible until the server history confirms it.
                    // Do not clear a newer attachment selected while this upload was running.
                    if (pendingAttachment == attachmentUri) {
                        pendingAttachment = null
                        pendingAttachmentName = ""
                        sendOriginalImage = false
                        renderAttachmentPreview()
                    }
                    setReplyTarget(null)
                    composer?.isEnabled = true
                    sendButton?.isEnabled = true
                    sendButton?.text = "➤"
                    sendStatus?.text = "Sent"
                    sendInFlight = false
                    refreshMessages(resolvedThreadId) {
                        pendingSendView?.let { messageListContainer?.removeView(it) }
                        pendingSendView = null
                    }
                    refreshThreads()
                }
            } catch (error: Exception) {
                AppDebugLog.record("ERROR", "MESSAGING",
                    "User-initiated send failed: newConversation=$newConversation, encrypted=$encryptedThread, " +
                        "attachmentType=$encryptedMediaType, error=${safeMessage(error).take(200)}")
                encryptedMediaBytes?.fill(0)
                handler.post {
                    stopUploadProgressPolling()
                    stopUploadForegroundService()
                    pendingSendView?.let { messageListContainer?.removeView(it) }
                    pendingSendView = null
                    if (composer?.text.isNullOrBlank()) composer?.setText(body)
                    composer?.isEnabled = true
                    sendButton?.isEnabled = true
                    sendButton?.text = "➤"
                    sendStatus?.text = if (uploadCancelRequested) "Canceled" else "Not sent"
                    sendStatus?.visibility = View.VISIBLE
                    sendInFlight = false
                    uploadCancelRequested = false
                    toast(if (error.message?.contains("cancel", true) == true) "Upload canceled" else "Message not sent: ${safeMessage(error)}")
                }
            }
        }
    }

    private fun startUploadProgressPolling(totalBytes: Long) {
        stopUploadProgressPolling()
        pendingProgressLabel?.text = "Sending: 0 KB / ${formatUploadSize(totalBytes)}"
        val task = object : Runnable {
            override fun run() {
                if (!sendInFlight || pendingAttachment == null) return
                progressIo.execute {
                    try {
                        val progress = FcaBridgeClient.call("uploadProgress", JSONObject(), 5_000)
                        val loaded = progress.optLong("loaded", 0).coerceAtLeast(0)
                        val total = progress.optLong("total", totalBytes).coerceAtLeast(1)
                        val shownTotal = if (total > 0) total else totalBytes
                        handler.post {
                            val safeLoaded = loaded.coerceAtMost(shownTotal)
                            val percent = ((safeLoaded.toDouble() / shownTotal.toDouble()) * 100.0).toInt().coerceIn(0, 100)
                            pendingProgressLabel?.text = "Sending: ${formatUploadSize(safeLoaded)} / ${formatUploadSize(shownTotal)} · $percent%"
                            pendingUploadProgressBar?.progress = percent
                        }
                    } catch (_: Exception) { }
                }
                handler.postDelayed(this, 250)
            }
        }
        uploadProgressTask = task
        handler.post(task)
    }

    private fun stopUploadProgressPolling() {
        uploadProgressTask?.let { handler.removeCallbacks(it) }
        uploadProgressTask = null
        pendingProgressLabel = null
        pendingUploadProgressBar = null
    }

    private fun formatUploadSize(bytes: Long): String {
        val safeBytes = bytes.coerceAtLeast(0)
        return if (safeBytes < 1024L * 1024L) {
            val kb = safeBytes / 1024.0
            String.format(java.util.Locale.US, "%.1f KB", kb).replace(".0 KB", " KB")
        } else {
            val mb = safeBytes / (1024.0 * 1024.0)
            String.format(java.util.Locale.US, "%.1f MB", mb).replace(".0 MB", " MB")
        }
    }

    private fun showMessengerSheet(title: String, options: List<Triple<String, String, () -> Unit>>) {
        val dialog = android.app.Dialog(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(18))
            background = GradientDrawable().apply {
                setColor(surface)
                cornerRadii = floatArrayOf(dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat(), 0f, 0f, 0f, 0f)
            }
        }
        val handle = View(this).apply {
            background = rounded(if (themeMode == "LIGHT") Color.rgb(205, 208, 214) else Color.rgb(95, 95, 100), 4)
        }
        content.addView(handle, LinearLayout.LayoutParams(dp(38), dp(4)).apply { gravity = Gravity.CENTER; bottomMargin = dp(12) })
        content.addView(label(title, 18, ink, true).apply { setPadding(dp(2), 0, 0, dp(10)) })
        val optionList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        options.forEachIndexed { index, (iconText, labelText, action) ->
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), 0, dp(12), 0)
                background = selectableBackground(rounded(if (index % 2 == 0) Color.argb(18, 128, 128, 128) else Color.TRANSPARENT, 13), 13)
                isClickable = true
                isFocusable = true
                minimumHeight = dp(54)
                setOnClickListener { dialog.dismiss(); action() }
            }
            item.addView(label(iconText, 21, blue, true).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(dp(44), dp(54)))
            item.addView(label(labelText, 15, ink, false), LinearLayout.LayoutParams(0, -2, 1f))
            item.addView(label("›", 22, muted, false).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(dp(24), dp(54)))
            optionList.addView(item, LinearLayout.LayoutParams(-1, dp(54)).apply {
                bottomMargin = dp(3)
            })
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(optionList)
        }
        content.addView(scroll, LinearLayout.LayoutParams(-1, (resources.displayMetrics.heightPixels * 0.68f).toInt())) 
        dialog.setContentView(content)
        dialog.setCanceledOnTouchOutside(true)
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.42f)
            addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun showSenderInfo(message: JSONObject) {
        val id = message.optString("senderID").ifBlank { message.optString("senderId") }
        val name = senderDisplayName(message)
        val options = mutableListOf<Triple<String, String, () -> Unit>>()
        if (id.isNotBlank()) options.add(Triple("⧉", "Copy Facebook ID", {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Facebook ID", id))
            toast("ID copied")
        }))
        if (id.isNotBlank() && id != sessionUserId) {
            options.add(Triple("👤", "View Facebook profile", { openFacebookProfileInApp(id) }))
            options.add(Triple("✉", "Message $name", { openConversation(id, name, newConversation = findThread(id) == null) }))
        }
        showMessengerSheet(name, options)
    }

    private fun navigationIcon(index: Int, tint: Int): View = object : View(this) {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = tint
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
        }
        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            canvas.save()
            canvas.translate(width / 2f - dp(12), height / 2f - dp(12))
            when (index) {
                0 -> {
                    val rect = android.graphics.RectF(dp(3).toFloat(), dp(4).toFloat(), dp(21).toFloat(), dp(18).toFloat())
                    canvas.drawRoundRect(rect, dp(5).toFloat(), dp(5).toFloat(), paint)
                    val tail = android.graphics.Path().apply { moveTo(dp(7).toFloat(), dp(18).toFloat()); lineTo(dp(6).toFloat(), dp(22).toFloat()); lineTo(dp(12).toFloat(), dp(18).toFloat()) }
                    canvas.drawPath(tail, paint)
                }
                1 -> {
                    canvas.drawCircle(dp(12).toFloat(), dp(8).toFloat(), dp(4).toFloat(), paint)
                    canvas.drawArc(dp(3).toFloat(), dp(13).toFloat(), dp(21).toFloat(), dp(25).toFloat(), 180f, 180f, false, paint)
                }
                2 -> {
                    val path = android.graphics.Path().apply {
                        moveTo(dp(5).toFloat(), dp(18).toFloat()); lineTo(dp(7).toFloat(), dp(16).toFloat())
                        lineTo(dp(8).toFloat(), dp(8).toFloat()); quadTo(dp(12).toFloat(), dp(1).toFloat(), dp(16).toFloat(), dp(8).toFloat())
                        lineTo(dp(17).toFloat(), dp(16).toFloat()); lineTo(dp(19).toFloat(), dp(18).toFloat()); close()
                    }
                    canvas.drawPath(path, paint)
                    canvas.drawArc(dp(9).toFloat(), dp(17).toFloat(), dp(15).toFloat(), dp(23).toFloat(), 0f, 180f, false, paint)
                }
                else -> {
                    canvas.drawLine(dp(4).toFloat(), dp(6).toFloat(), dp(20).toFloat(), dp(6).toFloat(), paint)
                    canvas.drawLine(dp(4).toFloat(), dp(12).toFloat(), dp(20).toFloat(), dp(12).toFloat(), paint)
                    canvas.drawLine(dp(4).toFloat(), dp(18).toFloat(), dp(20).toFloat(), dp(18).toFloat(), paint)
                }
            }
            canvas.restore()
        }
    }

    private fun showMessageActions(message: JSONObject, mine: Boolean, body: String) {
        val messageId = message.optString("messageID")
        if (messageId.isBlank() || messageId == "null") {
            toast("This message has no usable ID.")
            return
        }
        val options = mutableListOf<Triple<String, String, () -> Unit>>()
        options.add(Triple("☑", "Select messages", { selectionMode = true; selectedMessageIds.clear(); selectedMessageIds.add(messageId); updateSelectionBar(); renderMessages(currentMessages) }))
        options.add(Triple("⧉", "Copy", {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Message", body))
            toast("Copied")
        }))
        options.add(Triple("↩", "Reply", { setReplyTarget(message); toast("Reply selected") }))
        options.add(Triple("➦", "Forward", { showForwardDialog(messageId) }))
        options.add(Triple("♥", "React", { showReactionDialog(messageId) }))
        options.add(Triple("ⓘ", "Message details", { showMessageDetails(message) }))
        if (mine) {
            options.add(Triple("✎", "Edit", { showEditDialog(messageId, body) }))
            options.add(Triple("↶", "Unsend for everyone", { confirmMessageAction("Unsend this message for everyone?", messageId, "unsend") }))
        }
        options.add(Triple("⌫", "Delete for you", { confirmMessageAction("Delete this message from your view?", messageId, "delete") }))
        options.add(Triple("☆", "Save message", { saveMessageLocally(message) }))
        if ((message.optJSONArray("attachments")?.length() ?: 0) > 0) options.add(Triple("↓", "Download attachments", { downloadMessageAttachments(message) }))
        options.add(Triple("▣", "Save message + download media", { saveMessageLocally(message); downloadMessageAttachments(message) }))
        options.add(Triple("⬇", "Save Evidence", { saveMessageEvidence(message) }))
        showMessengerSheet("Message", options)
    }

    private fun isUnavailableMessage(message: JSONObject): Boolean {
        fun inspect(value: Any?, depth: Int = 0): Boolean {
            if (depth > 7) return false
            return when (value) {
                is JSONObject -> {
                    if (value.optString("body").trim().equals("Message unavailable", true) ||
                        value.optString("snippet").trim().equals("Message unavailable", true)) return true
                    val keys = value.keys()
                    while (keys.hasNext()) if (inspect(value.opt(keys.next()), depth + 1)) return true
                    false
                }
                is JSONArray -> (0 until value.length()).any { inspect(value.opt(it), depth + 1) }
                else -> false
            }
        }
        return inspect(message)
    }

    private fun findViewOnceMessageId(value: Any?, depth: Int = 0): String {
        if (depth > 7) return ""
        return when (value) {
            is JSONObject -> {
                val keys = listOf(
                    "messageID", "messageId", "message_id", "mid",
                    "message_id_to_unsend", "targetMessageID", "targetMessageId"
                )
                val direct = keys.asSequence().map { value.optString(it).trim() }
                    .firstOrNull { it.isNotBlank() && it != "null" && it != "0" }
                if (!direct.isNullOrBlank()) direct
                else {
                    val iterator = value.keys()
                    var found = ""
                    while (iterator.hasNext() && found.isBlank()) {
                        found = findViewOnceMessageId(value.opt(iterator.next()), depth + 1)
                    }
                    found
                }
            }
            is JSONArray -> {
                var found = ""
                for (index in 0 until value.length()) {
                    found = findViewOnceMessageId(value.opt(index), depth + 1)
                    if (found.isNotBlank()) break
                }
                found
            }
            else -> ""
        }
    }

    private fun findViewOnceMediaUrl(value: Any?): String {
        val preferredKeys = listOf(
            "playableUrl", "downloadUrl", "sourceUrl", "url", "largePreviewUrl",
            "previewUrl", "animatedGifUrl", "rawGifImage", "animatedWebpUrl", "thumbnailUrl"
        )
        fun search(node: Any?): String {
            return when (node) {
                is JSONObject -> {
                    for (key in preferredKeys) {
                        val candidate = node.optString(key)
                        if (candidate.startsWith("https://", true)) return candidate
                    }
                    val iterator = node.keys()
                    while (iterator.hasNext()) {
                        val candidate = search(node.opt(iterator.next()))
                        if (candidate.isNotBlank()) return candidate
                    }
                    ""
                }
                is JSONArray -> {
                    for (index in 0 until node.length()) {
                        val candidate = search(node.opt(index))
                        if (candidate.isNotBlank()) return candidate
                    }
                    ""
                }
                else -> ""
            }
        }
        return search(value)
    }

    private fun openViewOnceMedia(message: JSONObject, attachmentIndex: Int, cachedUrl: String) {
        if (cachedUrl.startsWith("https://", true)) {
            openExternalInChrome(cachedUrl)
            return
        }
        val messageId = findViewOnceMessageId(message)
        if (messageId.isBlank() || selectedThreadId.isBlank()) {
            toast("View-once media link is no longer available.")
            return
        }
        val threadId = selectedThreadId
        toast("Opening view-once media…")
        io.execute {
            try {
                val result = FcaBridgeClient.call(
                    "messageAction",
                    JSONObject().put("action", "get").put("messageId", messageId).put("threadId", threadId),
                    30000
                )
                val fresh = result.optJSONObject("message") ?: result
                val attachments = fresh.optJSONArray("attachments") ?: JSONArray()
                val attachment = attachments.optJSONObject(attachmentIndex)
                    ?: attachments.optJSONObject(0)
                val url = findViewOnceMediaUrl(attachment ?: fresh)
                handler.post {
                    if (selectedThreadId != threadId) return@post
                    if (url.isNotBlank()) openExternalInChrome(url)
                    else toast("Facebook no longer provides an available view-once link.")
                }
            } catch (error: Exception) {
                handler.post {
                    if (selectedThreadId == threadId) toast("Could not open view-once media: ${safeMessage(error)}")
                }
            }
        }
    }

    private fun isViewOnceMessage(message: JSONObject): Boolean {
        val flagNames = setOf(
            "isviewonce", "viewonce", "isoneview", "oneview", "isonetime",
            "isephemeral", "ephemeral", "view_once", "is_view_once",
            "viewoncemedia", "ephemeralmedia", "isviewonceattachment"
        )
        fun truthy(value: Any?): Boolean = when (value) {
            is Boolean -> value
            is Number -> value.toInt() != 0
            is String -> value.equals("true", true) || value == "1"
            else -> false
        }
        fun inspect(value: Any?, depth: Int = 0): Boolean {
            if (depth > 7) return false
            return when (value) {
                is JSONObject -> {
                    val keys = value.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val item = value.opt(key)
                        val normalized = key.replace(Regex("[^A-Za-z0-9_]"), "").lowercase()
                        if (normalized in flagNames && truthy(item)) return true
                        if (normalized == "type" && item is String &&
                            (item.contains("view_once", true) || item.contains("view-once", true) ||
                             item.contains("one_view", true) || item.contains("ephemeral", true))) return true
                        if (inspect(item, depth + 1)) return true
                    }
                    false
                }
                is JSONArray -> (0 until value.length()).any { inspect(value.opt(it), depth + 1) }
                else -> false
            }
        }
        if (inspect(message)) return true
        // Some history responses replace expired one-view payloads with this placeholder.
        // Keep it tappable so an explicit open can request fresh metadata from the session.
        // History/event wrappers sometimes nest the message ID and unavailable marker.
        // Recognize those shapes too, without classifying unrelated unavailable rows as view-once.
        return isUnavailableMessage(message) && findViewOnceMessageId(message).isNotBlank()
    }

    private fun showComposerEmojiPicker(anchor: View) {
        val emojis = arrayOf(
            "😀", "😁", "😂", "🤣", "😊", "🥰", "😍", "😘",
            "😉", "🙃", "🥹", "😭", "😎", "🤔", "🤗", "🤭",
            "😅", "😴", "😡", "❤️", "🫶", "👍", "👎", "🙏",
            "🔥", "✨", "🎉", "💯", "🌹", "🥺", "😋", "🤍"
        )
        val popup = android.widget.PopupMenu(this, anchor)
        emojis.forEachIndexed { index, emojiValue ->
            popup.menu.add(0, index, index, emojiValue)
        }
        popup.setOnMenuItemClickListener { item ->
            val edit = composer ?: return@setOnMenuItemClickListener false
            val start = edit.selectionStart.coerceAtLeast(0)
            val end = edit.selectionEnd.coerceAtLeast(start)
            edit.text.replace(start, end, emojis[item.itemId])
            edit.requestFocus()
            true
        }
        popup.show()
    }

    private fun saveMessageLocally(message: JSONObject) {
        if (isViewOnceMessage(message)) {
            toast("One-time media/messages are not added to Saved.")
            return
        }
        try {
            SavedItemsStore.save(this, sessionUserId, selectedThreadId, message)
            toast("Message saved on this device")
        } catch (error: Exception) {
            toast("Could not save message: ${safeMessage(error)}")
        }
    }

    private fun downloadMessageAttachments(message: JSONObject) {
        if (isViewOnceMessage(message)) { toast("One-time media cannot be downloaded."); return }
        data class DownloadItem(val url: String, val filename: String, val mime: String, val encrypted: String? = null)
        val attachments = message.optJSONArray("attachments") ?: JSONArray()
        val downloadable = mutableListOf<DownloadItem>()
        for (i in 0 until attachments.length()) {
            val item = attachments.optJSONObject(i) ?: continue
            val type = attachmentDisplayType(item)
            val rawName = item.optString("fileName").ifBlank { item.optString("filename") }
                .ifBlank { item.optString("name") }.ifBlank { "attachment_${i + 1}" }
            val mime = item.optString("mimeType").ifBlank {
                java.net.URLConnection.guessContentTypeFromName(rawName) ?: "application/octet-stream"
            }
            val safeName = rawName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(100).ifBlank { "attachment_${i + 1}" }
            val directPath = item.optString("directPath")
            if (directPath.isNotBlank() && item.optString("mediaKey").isNotBlank()) {
                val options = JSONObject().put("directPath", directPath)
                    .put("mediaKey", item.optString("mediaKey"))
                    .put("mediaSha256", item.optString("mediaSha256"))
                    .put("mediaEncSha256", item.optString("mediaEncSha256"))
                    .put("mediaType", type).put("mimeType", mime).put("fileSize", item.optLong("fileSize", 0L))
                downloadable.add(DownloadItem("", safeName, mime, options.toString()))
                continue
            }
            val keys = if (type.contains("video") || type.contains("audio") || type.contains("voice"))
                listOf("downloadUrl", "playableUrl", "url", "sourceUrl", "previewUrl")
            else listOf("downloadUrl", "url", "sourceUrl", "playableUrl", "largePreviewUrl", "previewUrl")
            val url = keys.map { item.optString(it) }.firstOrNull { it.startsWith("https://", true) }.orEmpty()
            if (url.isNotBlank()) downloadable.add(DownloadItem(url, safeName, mime))
        }
        if (downloadable.isEmpty()) { toast("No downloadable media URL or encrypted media key was provided."); return }
        io.execute {
            var completed = 0
            try {
                val session = if (downloadable.any { it.encrypted == null }) SessionVault.load(this)
                    ?: throw IOException("Your Facebook session is unavailable. Sign in again.") else null
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) throw IOException("Saving to Downloads requires Android 10 or newer.")
                val resolver = contentResolver
                for (item in downloadable) {
                    var savedUri: Uri? = null
                    var plaintext: ByteArray? = null
                    try {
                        val extension = when (item.mime.lowercase()) {
                            "image/jpeg" -> ".jpg"; "image/png" -> ".png"; "image/webp" -> ".webp"
                            "video/mp4" -> ".mp4"; "audio/ogg" -> ".ogg"; "audio/mpeg" -> ".mp3"
                            "application/pdf" -> ".pdf"; else -> ""
                        }
                        val filename = if (item.filename.contains('.')) item.filename else item.filename + extension
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, filename)
                            put(MediaStore.Downloads.MIME_TYPE, item.mime)
                            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/OmegA Messenger")
                            put(MediaStore.Downloads.IS_PENDING, 1)
                        }
                        savedUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                            ?: throw IOException("Android could not create the download file")
                        if (item.encrypted != null) {
                            plaintext = downloadEncryptedMediaBlocking(item.encrypted)
                            if (plaintext!!.size.toLong() > 1024L * 1024L * 1024L) throw IOException("File exceeds the 1 GB download limit")
                            resolver.openOutputStream(savedUri, "w")?.use { it.write(plaintext!!); it.flush() }
                                ?: throw IOException("Could not open the destination file")
                        } else {
                            val connection = (java.net.URL(item.url).openConnection() as java.net.HttpURLConnection).apply {
                                connectTimeout = 15_000; readTimeout = 30_000; instanceFollowRedirects = true
                                setRequestProperty("Cookie", session?.cookie.orEmpty())
                                setRequestProperty("User-Agent", "Mozilla/5.0")
                            }
                            try {
                                connection.connect()
                                if (!connection.url.protocol.equals("https", true)) throw IOException("Media redirect was not HTTPS")
                                val status = connection.responseCode
                                if (status !in 200..299) throw IOException("Media server returned HTTP $status")
                                if (connection.contentLengthLong > 1024L * 1024L * 1024L) throw IOException("File exceeds the 1 GB download limit")
                                val output = resolver.openOutputStream(savedUri, "w") ?: throw IOException("Could not open the destination file")
                                connection.inputStream.use { input -> output.use { out ->
                                    val buffer = ByteArray(64 * 1024); var total = 0L
                                    while (true) { val count = input.read(buffer); if (count < 0) break
                                        total += count; if (total > 1024L * 1024L * 1024L) throw IOException("File exceeds the 1 GB download limit")
                                        out.write(buffer, 0, count)
                                    }
                                    out.flush(); buffer.fill(0)
                                } }
                            } finally { connection.disconnect() }
                        }
                        resolver.update(savedUri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                        completed++
                    } catch (error: Exception) {
                        savedUri?.let { try { resolver.delete(it, null, null) } catch (_: Exception) { } }
                        throw error
                    } finally { plaintext?.fill(0) }
                }
                handler.post { toast("$completed file(s) saved to Downloads/OmegA Messenger") }
            } catch (error: Exception) {
                handler.post { toast(if (completed > 0) "$completed file(s) saved; download stopped: ${safeMessage(error)}" else "Download failed: ${safeMessage(error)}") }
            }
        }
    }

    private fun showSavedItems() {
        if (sessionUserId.isBlank()) return
        val saved = try { SavedItemsStore.list(this, sessionUserId) }
        catch (error: Exception) {
            toast("Could not open Saved: ${safeMessage(error)}")
            return
        }
        currentScreen = "saved"
        root.animate().cancel()
        root.removeAllViews()
        root.alpha = 0.94f
        root.animate().alpha(1f).setDuration(170).start()
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        val back = actionButton("‹")
        top.addView(back, LinearLayout.LayoutParams(dp(42), dp(42)))
        back.setOnClickListener { showChats(currentFolder) }
        top.addView(label("Saved", 22, ink, true), LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(top)
        val scroll = ScrollView(this)
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(16))
        }
        if (saved.length() == 0) {
            list.addView(label("No saved messages yet. Long-press a message and choose Save message.", 14, muted, false).apply {
                gravity = Gravity.CENTER
                setPadding(dp(18), dp(36), dp(18), dp(36))
            })
        }
        for (i in saved.length() - 1 downTo 0) {
            val item = saved.optJSONObject(i) ?: continue
            val threadId = item.optString("_savedThreadId")
            val messageId = item.optString("messageID")
            val body = item.optString("body").takeIf { it != "null" }.orEmpty()
            val sender = item.optString("senderName").ifBlank { item.optString("authorName") }.ifBlank { "Facebook user" }
            val attachments = item.optJSONArray("attachments") ?: JSONArray()
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = selectableBackground(rounded(surface, 14), 14)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val content = body.ifBlank { if (attachments.length() > 0) "Saved message with ${attachments.length()} attachment(s)." else "No message text." }
                    dialogBuilder().setTitle(sender).setMessage(content)
                        .setPositiveButton("Copy") { _, _ ->
                            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("Saved message", body))
                            toast("Copied")
                        }
                        .setNeutralButton("Remove from Saved") { _, _ ->
                            SavedItemsStore.remove(this@MainActivity, sessionUserId, threadId, messageId)
                            showSavedItems()
                        }
                        .setNegativeButton("Close", null).show()
                }
            }
            row.addView(label(sender, 13, if (themeMode == "LIGHT") Color.rgb(0, 92, 170) else Color.rgb(120, 180, 255), true))
            row.addView(label(body.ifBlank { "Attachment message" }, 14, ink, false).apply {
                maxLines = 4
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(5), 0, dp(5))
            })
            row.addView(label("${attachments.length()} attachment(s) · ${formatTimestamp(item)}", 10, muted, false))
            list.addView(row, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, dp(8)) })
        }
        scroll.addView(list)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun saveMessageEvidence(message: JSONObject) {
        try {
            val record = EvidenceCache.save(this, sessionUserId, selectedThreadId, message)
            toast("Evidence saved securely on this device")
            dialogBuilder()
                .setTitle("Evidence saved")
                .setMessage("Sender: ${record.optString("senderName")}\nDate: ${formatTimestamp(record)}\nMessage ID: ${record.optString("messageID")}\nAttachment details: ${record.optJSONArray("attachments")?.length() ?: 0}")
                .setPositiveButton("OK", null)
                .show()
        } catch (error: Exception) {
            toast("Could not save evidence: ${safeMessage(error)}")
        }
    }

    private fun toggleMessageSelection(messageId: String) {
        if (messageId.isBlank()) return
        if (!selectedMessageIds.add(messageId)) selectedMessageIds.remove(messageId)
        if (selectedMessageIds.isEmpty()) selectionMode = false
        updateSelectionBar()
        renderMessages(currentMessages)
    }

    private fun updateSelectionBar() {
        val bar = selectionBar ?: return
        bar.removeAllViews()
        bar.visibility = if (selectionMode) View.VISIBLE else View.GONE
        if (!selectionMode) return
        bar.addView(label(selectedMessageIds.size.toString() + " selected", 13, ink, true), LinearLayout.LayoutParams(0, -2, 1f))
        val copy = actionButton("Copy").apply { textSize = 11f }
        val delete = actionButton("Delete").apply { textSize = 11f; background = rounded(Color.rgb(190, 55, 55), 20) }
        val cancel = actionButton("Cancel").apply { textSize = 11f; background = rounded(muted, 20) }
        bar.addView(copy); bar.addView(delete); bar.addView(cancel)
        copy.setOnClickListener {
            val selected = mutableListOf<String>()
            for (i in 0 until currentMessages.length()) {
                val item = currentMessages.optJSONObject(i) ?: continue
                if (item.optString("messageID") in selectedMessageIds) {
                    val body = item.optString("body").takeIf { it != "null" }.orEmpty()
                    if (body.isNotBlank()) selected.add(body)
                }
            }
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Messages", selected.joinToString("\\n")))
            exitSelectionMode()
            toast("Selected messages copied")
        }
        delete.setOnClickListener {
            dialogBuilder().setMessage("Delete " + selectedMessageIds.size + " selected messages?")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete") { _, _ -> deleteSelectedMessages() }.show()
        }
        cancel.setOnClickListener { exitSelectionMode() }
    }

    private fun exitSelectionMode() {
        selectionMode = false
        selectedMessageIds.clear()
        updateSelectionBar()
        renderMessages(currentMessages)
    }

    private fun deleteSelectedMessages() {
        val ids = selectedMessageIds.toList()
        io.execute {
            try {
                FcaBridgeClient.call("messageAction", JSONObject().put("action", "delete").put("messageIds", JSONArray(ids)).put("threadId", selectedThreadId), 60000)
                handler.post { exitSelectionMode(); toast("Selected messages deleted"); refreshMessages(selectedThreadId) }
            } catch (error: Exception) {
                handler.post { toast("Bulk delete failed: " + safeMessage(error)) }
            }
        }
    }

    private fun showReactionDialog(messageId: String) {
        val reactions = arrayOf("👍", "❤️", "😂", "😮", "😢", "😡", "👎")
        val dialog = android.app.Dialog(this)
        val picker = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = rounded(surface, 26)
        }
        reactions.forEach { emoji ->
            picker.addView(TextView(this).apply {
                text = emoji
                textSize = 27f
                gravity = Gravity.CENTER
                background = selectableBackground()
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dialog.dismiss()
                    runMessageAction(messageId, "react", JSONObject().put("reaction", emoji))
                }
            }, LinearLayout.LayoutParams(dp(44), dp(52)))
        }
        dialog.setContentView(picker)
        dialog.setCanceledOnTouchOutside(true)
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.CENTER)
            setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun showEditDialog(messageId: String, oldText: String) {
        val input = EditText(this).apply { setText(oldText); setSelection(text.length) }
        dialogBuilder().setTitle("Edit message").setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val value = input.text.toString()
                if (value.isNotBlank()) runMessageAction(messageId, "edit", JSONObject().put("text", value))
            }.show()
    }

    private fun showForwardDialog(messageId: String) {
        val ids = mutableListOf<String>()
        val names = mutableListOf<String>()
        for (i in 0 until threadItems.length()) {
            val thread = threadItems.optJSONObject(i) ?: continue
            val id = thread.optString("threadID")
            if (id.isBlank() || id == selectedThreadId) continue
            ids.add(id)
            names.add(thread.optString("name").ifBlank { participantTitle(thread.optJSONArray("participants") ?: JSONArray()) })
        }
        if (ids.isEmpty()) {
            toast("No other conversations available to forward to.")
            return
        }
        dialogBuilder().setTitle("Forward to…")
            .setItems(names.toTypedArray()) { _, index ->
                runMessageAction(messageId, "forward", JSONObject().put("targetThreadId", ids[index]))
            }.show()
    }

    private fun confirmMessageAction(question: String, messageId: String, action: String) {
        dialogBuilder().setMessage(question)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Confirm") { _, _ -> runMessageAction(messageId, action) }
            .show()
    }

    private fun runMessageAction(messageId: String, action: String, extra: JSONObject = JSONObject()) {
        val payload = JSONObject().put("action", action).put("messageId", messageId).put("threadId", selectedThreadId)
        val keys = extra.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            payload.put(key, extra.opt(key))
        }
        io.execute {
            try {
                FcaBridgeClient.call("messageAction", payload, 60000)
                handler.post {
                    if (action == "unsend" && selectedThreadId == payload.optString("threadId")) {
                        applyUnsendEvent(JSONObject()
                            .put("type", "message_unsend")
                            .put("threadID", selectedThreadId)
                            .put("messageID", messageId))
                    }
                    toast(when (action) {
                        "unsend" -> "Message unsent"
                        "delete" -> "Message deleted"
                        "edit" -> "Message updated"
                        "react" -> "Reaction sent"
                        "forward" -> "Message forwarded"
                        else -> "Done"
                    })
                    refreshMessages(selectedThreadId)
                }
            } catch (error: Exception) {
                handler.post { toast("Action failed: ${safeMessage(error)}") }
            }
        }
    }

    private fun showReactionDetails(message: JSONObject) {
        val messageId = message.optString("messageID")
        if (messageId.isBlank()) {
            showReactionDetailsContent(message)
            return
        }
        io.execute {
            val detailed = try {
                FcaBridgeClient.call("messageAction", JSONObject()
                    .put("action", "get")
                    .put("messageId", messageId)
                    .put("threadId", selectedThreadId), 15000).optJSONObject("message") ?: message
            } catch (_: Exception) { message }
            handler.post { showReactionDetailsContent(detailed) }
        }
    }

    private fun showReactionDetailsContent(message: JSONObject) {
        val source = message.opt("reactions") ?: message.opt("messageReactions")
            ?: message.opt("reactionSummary") ?: message.opt("reactionsSummary")
        val participants = findThread(selectedThreadId)?.optJSONArray("participants") ?: JSONArray()
        val lines = mutableListOf<String>()
        fun addItem(item: JSONObject, fallbackEmoji: String = "") {
            val user = item.optJSONObject("user") ?: item.optJSONObject("actor") ?: item.optJSONObject("participant")
            val emoji = item.optString("emoji").ifBlank { item.optString("reaction") }
                .ifBlank { item.optString("reactionType") }.ifBlank { fallbackEmoji }
            val actorId = item.optString("actorID").ifBlank { item.optString("userID") }
                .ifBlank { item.optString("userId") }.ifBlank { user?.optString("id").orEmpty() }
                .ifBlank { user?.optString("userID").orEmpty() }
            var actorName = item.optString("name").ifBlank { item.optString("userName") }
                .ifBlank { user?.optString("name").orEmpty() }
                .ifBlank { if (actorId == sessionUserId) "You" else "Facebook user" }
            for (j in 0 until participants.length()) {
                val member = participants.optJSONObject(j) ?: continue
                val id = member.optString("userID").ifBlank { member.optString("id") }.ifBlank { member.optString("userId") }
                if (id == actorId) {
                    actorName = member.optString("name").ifBlank { member.optString("fullName") }.ifBlank { actorName }
                    break
                }
            }
            if (emoji.isNotBlank() && (actorId.isNotBlank() || actorName != "Facebook user")) lines.add("$emoji  $actorName")
        }
        when (source) {
            is JSONArray -> for (i in 0 until source.length()) {
                val item = source.optJSONObject(i) ?: continue
                addItem(item)
            }
            is JSONObject -> {
                val keys = source.keys()
                while (keys.hasNext()) {
                    val emoji = keys.next()
                    when (val value = source.opt(emoji)) {
                        is JSONObject -> {
                            val users = value.optJSONArray("users") ?: value.optJSONArray("actors")
                            if (users != null) {
                                for (i in 0 until users.length()) users.optJSONObject(i)?.let { addItem(it, emoji) }
                            } else addItem(value, emoji)
                        }
                        is JSONArray -> for (i in 0 until value.length()) value.optJSONObject(i)?.let { addItem(it, emoji) }
                    }
                }
            }
        }
        dialogBuilder().setTitle("Reactions")
            .setMessage(if (lines.isEmpty()) "Reaction counts are available, but Facebook did not return the people who reacted." else lines.distinct().joinToString("\n"))
            .setPositiveButton("Close", null).show()
    }

    private fun showMessageDetails(message: JSONObject) {
        val details = "Message ID: ${message.optString("messageID")}\\n" +
            "Sender: ${message.optString("senderName")} (${message.optString("senderID")})\\n" +
            "Sent: ${formatTimestamp(message)}\\n" +
            "Thread: ${message.optString("threadID")}"
        dialogBuilder().setTitle("Message details")
            .setMessage(details).setPositiveButton("Close", null).show()
    }

    private fun latestReadWatermarkMillis(): Long {
        var watermark = 0L
        for (index in 0 until currentMessages.length()) {
            val message = currentMessages.optJSONObject(index) ?: continue
            val millis = messageTimestampMillis(message) ?: continue
            if (millis > watermark) watermark = millis
        }
        return watermark
    }

    private fun markRead(threadId: String, attempt: Int = 0) {
        if (threadId.isBlank()) return
        io.execute {
            if (currentScreen != "conversation" || selectedThreadId != threadId) return@execute
            val thread = findThread(threadId)
            val threadType = thread?.optInt("threadType", thread.optInt("thread_type", thread.optInt("type", 0))) ?: 0
            val encrypted = isE2EEThread(threadId, thread, threadType)
            val serverThreadId = thread?.optString("serverThreadKey")
                ?.takeIf { it.isNotBlank() && it != "null" }
                ?: thread?.optString("server_thread_key")?.takeIf { it.isNotBlank() && it != "null" }
                ?: threadId
            val watermark = latestReadWatermarkMillis()
            if (encrypted && watermark > 0L && sessionUserId.isNotBlank()) {
                val threadKey = serverThreadId.toLongOrNull()
                if (threadKey == null || threadKey <= 0L) {
                    AppDebugLog.record("WARN", "READ_RECEIPT", "Encrypted read receipt skipped: Facebook server thread key is unavailable")
                    return@execute
                }
                E2EEBridgeManager.markRead(sessionUserId, threadKey, watermark) { error ->
                    handler.post {
                        if (currentScreen != "conversation" || selectedThreadId != threadId) return@post
                        if (error == null) {
                            AppDebugLog.record("INFO", "READ_RECEIPT", "Encrypted Messenger read watermark confirmed")
                        } else {
                            AppDebugLog.record("WARN", "READ_RECEIPT", "Encrypted watermark path unavailable; trying FCA fallback: $error")
                            markReadLegacy(serverThreadId, attempt, threadId)
                        }
                    }
                }
            } else if (!encrypted) {
                markReadLegacy(threadId, attempt, threadId)
            }
        }
    }

    private fun markReadLegacy(threadId: String, attempt: Int, selectedConversationId: String = threadId) {
        io.execute {
            if (currentScreen != "conversation" || selectedThreadId != selectedConversationId) return@execute
            try {
                val result = FcaBridgeClient.call("markRead", JSONObject().put("threadId", threadId))
                if (!result.optBoolean("marked", false)) {
                    throw IOException("FCA bridge did not confirm the read receipt")
                }
                AppDebugLog.record("INFO", "READ_RECEIPT", "FCA fallback read receipt confirmed")
            } catch (error: Exception) {
                AppDebugLog.record(
                    "ERROR",
                    "READ_RECEIPT",
                    "Read receipt attempt ${attempt + 1} failed: ${error.javaClass.simpleName}: ${error.message ?: "no details"}"
                )
                if (attempt < 2) {
                    handler.postDelayed({
                        if (currentScreen == "conversation" && selectedThreadId == selectedConversationId) {
                            markRead(selectedConversationId, attempt + 1)
                        }
                    }, 1_200L * (attempt + 1))
                }
            }
        }
    }

    private fun chooseAttachment() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            type = "*/*"
            addCategory(Intent.CATEGORY_OPENABLE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(Intent.createChooser(intent, "Choose a photo, video or file"), REQUEST_ATTACHMENT)
    }

    private fun renderAttachmentPreview() {
        val row = attachmentPreviewRow ?: return
        row.removeAllViews()
        val uri = pendingAttachment
        if (uri == null) {
            row.visibility = View.GONE
            return
        }
        row.visibility = View.VISIBLE
        val details = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("Attachment ready", 12, blue, true))
            addView(label(pendingAttachmentName.ifBlank { "Selected file" }, 13, ink, false).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            })
            if ((contentResolver.getType(uri) ?: "").startsWith("image/")) {
                addView(CheckBox(this@MainActivity).apply {
                    text = "Send original (no compression)"
                    textSize = 12f
                    setTextColor(ink)
                    isChecked = sendOriginalImage
                    setOnCheckedChangeListener { _, checked -> sendOriginalImage = checked }
                    setPadding(0, 0, 0, 0)
                })
            }
        }
        row.addView(details, LinearLayout.LayoutParams(0, -2, 1f))
        val remove = actionButton("✕").apply {
            textSize = 16f
            setOnClickListener {
                pendingAttachment = null
                pendingAttachmentName = ""
                sendOriginalImage = false
                renderAttachmentPreview()
            }
        }
        row.addView(remove, LinearLayout.LayoutParams(dp(40), dp(40)))
    }

    @Deprecated("Legacy activity result retained for the minimum dependency footprint")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_ATTACHMENT && resultCode == RESULT_OK) {
            val uri = data?.data
            if (uri != null) {
                try {
                    val granted = data.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION
                    if (granted != 0) contentResolver.takePersistableUriPermission(uri, granted)
                } catch (_: Exception) { }
                pendingAttachment = uri
                sendOriginalImage = false
                pendingAttachmentName = contentResolver.query(
                    uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
                )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                    ?: "Selected file"
                renderAttachmentPreview()
            }
        }
    }

    private fun startPolling() {
        if (!foreground || polling) return
        polling = true
        handler.removeCallbacks(eventPoll)
        handler.post(eventPoll)
    }

    private fun showIncomingNotifications(items: JSONArray) {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            val event = item.optJSONObject("event") ?: continue
            val eventType = event.optString("type").lowercase()
            if (eventType != "message" && eventType != "message_reply") continue

            val nestedMessage = event.optJSONObject("message")
            val threadId = event.optString("threadID").ifBlank {
                event.optString("threadId").ifBlank {
                    nestedMessage?.optString("threadID").orEmpty().ifBlank { nestedMessage?.optString("threadId").orEmpty() }
                }
            }
            if (threadId.isBlank()) continue
            val senderId = event.optString("senderID").ifBlank { event.optString("senderId") }
            if (senderId.isNotBlank() && senderId == sessionUserId) continue

            val notificationKey = NotificationPolicy.eventKey(event, item)
            if (!foregroundNotifiedEvents.add(notificationKey)) continue
            while (foregroundNotifiedEvents.size > 300) foregroundNotifiedEvents.remove(foregroundNotifiedEvents.first())

            val thread = findThread(threadId)
            val mentioned = NotificationPolicy.isMentioned(event, sessionUserId) ||
                NotificationPolicy.isMentioned(item, sessionUserId)
            if (!NotificationPolicy.shouldNotify(isConversationMuted(threadId), mentioned)) {
                AppDebugLog.record("INFO", "NOTIFICATIONS", "Suppressed muted foreground message without a matching mention")
                continue
            }
            val participants = thread?.optJSONArray("participants") ?: JSONArray()
            val conversationName = thread?.optString("name")
                ?.takeIf { it.isNotBlank() && it != "null" }
                ?: participantTitle(participants).takeIf { it.isNotBlank() }
                ?: "Messenger"
            var senderName = event.optString("senderName").takeIf { it.isNotBlank() && it != "null" }
                ?: nestedMessage?.optString("senderName")?.takeIf { it.isNotBlank() && it != "null" }
            if (senderName == null && senderId.isNotBlank()) {
                for (memberIndex in 0 until participants.length()) {
                    val member = participants.optJSONObject(memberIndex) ?: continue
                    val memberId = member.optString("userID").ifBlank { member.optString("id") }
                    if (memberId == senderId) {
                        senderName = member.optString("name").takeIf { it.isNotBlank() && it != "null" }
                        break
                    }
                }
            }

            val body = event.optString("body").takeIf { it.isNotBlank() && it != "null" }
                ?: event.optString("text").takeIf { it.isNotBlank() && it != "null" }
                ?: nestedMessage?.optString("body")?.takeIf { it.isNotBlank() && it != "null" }
                ?: nestedMessage?.optString("text")?.takeIf { it.isNotBlank() && it != "null" }
            val attachments = event.optJSONArray("attachments") ?: nestedMessage?.optJSONArray("attachments")
            val attachmentPreview = if (attachments != null && attachments.length() > 0) {
                val attachment = attachments.optJSONObject(0)
                when {
                    attachment?.optString("type")?.contains("video", true) == true -> "🎥 Video"
                    attachment?.optString("type")?.contains("audio", true) == true -> "🎵 Audio"
                    attachment?.optString("type")?.contains("photo", true) == true ||
                        attachment?.optString("type")?.contains("image", true) == true -> "📷 Photo"
                    else -> "📎 Attachment"
                }
            } else null
            val preview = body ?: attachmentPreview ?: "New message"
            val content = if (!senderName.isNullOrBlank() && senderName != conversationName) {
                "$senderName: $preview"
            } else preview

            val notificationId = notificationKey.hashCode()
            val pending = PendingIntent.getActivity(
                this, notificationId, Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = if (Build.VERSION.SDK_INT >= 26) {
                android.app.Notification.Builder(this, NOTIFICATION_CHANNEL)
            } else {
                @Suppress("DEPRECATION")
                android.app.Notification.Builder(this)
            }
            notification
                .setSmallIcon(android.R.drawable.sym_action_chat)
                .setCategory(android.app.Notification.CATEGORY_MESSAGE)
                .setPriority(android.app.Notification.PRIORITY_DEFAULT)
                .setContentTitle(conversationName)
                .setVisibility(android.app.Notification.VISIBILITY_PRIVATE)
                .setContentText(content)
                .setStyle(android.app.Notification.BigTextStyle().bigText(content))
                .setContentIntent(pending)
                .setAutoCancel(true)
            try { manager.notify(notificationId, notification.build()) }
            catch (_: SecurityException) { return }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL,
                "Messenger messages",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_NOTIFICATIONS) return
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (granted) createNotificationChannel()
        requestAllFilesAccessFromSystemSettings()
    }

    private fun showPermissionSetupDialogIfNeeded() {
        val notificationNeeded = Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        val storageNeeded = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            !Environment.isExternalStorageManager()
        if (!notificationNeeded && !storageNeeded) return

        val dialog = android.app.Dialog(this)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(22), dp(22), dp(18))
            background = rounded(surface, 26)
        }
        card.addView(label("OmegA messenger", 13, blue, true).apply {
            letterSpacing = 0.04f
        })
        card.addView(label("A few permissions are needed", 22, ink, true).apply {
            setPadding(0, dp(10), 0, dp(7))
        })
        card.addView(label(
            "Allow these permissions to use Messenger features smoothly.",
            13, muted, false
        ).apply { setPadding(0, 0, 0, dp(16)) })

        if (notificationNeeded) {
            val notificationRow = permissionInfoRow(
                "Notifications",
                "Show alerts when new messages arrive.",
                "notifications"
            )
            card.addView(notificationRow)
        }
        if (storageNeeded) {
            val mediaRow = permissionInfoRow(
                "Photos, videos & files",
                "Allow OmegA Messenger to access and manage device files so photos and videos can be selected, saved and shared.",
                "media"
            )
            val params = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = if (notificationNeeded) dp(10) else 0
            }
            card.addView(mediaRow, params)
        }

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(20), 0, 0)
        }
        val later = TextView(this).apply {
            text = "Not now"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(muted)
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), 0)
            minHeight = dp(46)
            setOnClickListener { dialog.dismiss() }
        }
        val continueButton = actionButton("Continue").apply {
            setOnClickListener {
                dialog.dismiss()
                if (notificationNeeded) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
                } else {
                    requestAllFilesAccessFromSystemSettings()
                }
            }
        }
        actions.addView(later, LinearLayout.LayoutParams(0, dp(46), 1f))
        actions.addView(continueButton, LinearLayout.LayoutParams(0, dp(46), 1.25f))
        card.addView(actions)

        dialog.setContentView(card)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setDimAmount(0.62f)
            addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setLayout((resources.displayMetrics.widthPixels - dp(40)).coerceAtMost(dp(420)), -2)
        }
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setLayout((resources.displayMetrics.widthPixels - dp(40)).coerceAtMost(dp(420)), -2)
    }

    private fun permissionInfoRow(title: String, description: String, iconType: String): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(13), dp(12), dp(13), dp(12))
            background = rounded(if (themeMode == "LIGHT") Color.rgb(241, 244, 249) else Color.rgb(39, 43, 53), 16)
        }
        val iconBackground = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (themeMode == "LIGHT") Color.rgb(229, 232, 237) else Color.rgb(55, 61, 71))
        }
        val iconView = object : View(this) {
            private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = if (themeMode == "LIGHT") Color.rgb(67, 73, 83) else Color.rgb(222, 226, 233)
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = dp(2).toFloat()
                strokeCap = android.graphics.Paint.Cap.ROUND
                strokeJoin = android.graphics.Paint.Join.ROUND
            }
            override fun onDraw(canvas: android.graphics.Canvas) {
                super.onDraw(canvas)
                val cx = width / 2f
                val cy = height / 2f
                val scale = dp(1).toFloat()
                canvas.save()
                canvas.translate(cx - dp(12), cy - dp(12))
                if (iconType == "notifications") {
                    val bell = android.graphics.Path().apply {
                        moveTo(12f * scale, 3f * scale)
                        cubicTo(8.7f * scale, 3f * scale, 6.5f * scale, 5.5f * scale, 6.5f * scale, 9f * scale)
                        lineTo(6.5f * scale, 14f * scale)
                        lineTo(4f * scale, 17f * scale)
                        lineTo(20f * scale, 17f * scale)
                        lineTo(17.5f * scale, 14f * scale)
                        lineTo(17.5f * scale, 9f * scale)
                        cubicTo(17.5f * scale, 5.5f * scale, 15.3f * scale, 3f * scale, 12f * scale, 3f * scale)
                    }
                    canvas.drawPath(bell, paint)
                    canvas.drawArc(9f * scale, 17f * scale, 15f * scale, 22f * scale, 0f, 180f, false, paint)
                    canvas.drawCircle(12f * scale, 2.2f * scale, 1.2f * scale, paint)
                } else {
                    val frame = android.graphics.Path().apply {
                        moveTo(4f * scale, 7f * scale)
                        lineTo(9f * scale, 7f * scale)
                        lineTo(11f * scale, 4f * scale)
                        lineTo(20f * scale, 4f * scale)
                        lineTo(20f * scale, 20f * scale)
                        lineTo(4f * scale, 20f * scale)
                        close()
                    }
                    canvas.drawPath(frame, paint)
                    canvas.drawCircle(9f * scale, 11f * scale, 2f * scale, paint)
                    val mountain = android.graphics.Path().apply {
                        moveTo(5.5f * scale, 18f * scale)
                        lineTo(11f * scale, 13f * scale)
                        lineTo(14f * scale, 15.5f * scale)
                        lineTo(16f * scale, 13.5f * scale)
                        lineTo(19f * scale, 17f * scale)
                    }
                    canvas.drawPath(mountain, paint)
                }
                canvas.restore()
            }
        }.apply {
            background = iconBackground
            contentDescription = if (iconType == "notifications") "Notifications icon" else "Photos and files icon"
        }
        row.addView(iconView, LinearLayout.LayoutParams(dp(42), dp(42)).apply {
            rightMargin = dp(12)
        })
        val copy = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        copy.addView(label(title, 14, ink, true))
        copy.addView(label(description, 12, muted, false).apply {
            setPadding(0, dp(3), 0, 0)
        })
        row.addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
        return row
    }

    private fun requestAllFilesAccessFromSystemSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
            Environment.isExternalStorageManager() || allFilesAccessRequestStarted) return
        allFilesAccessRequestStarted = true
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            } catch (error: Exception) {
                toast("Cannot open storage permission settings: ${safeMessage(error)}")
            }
        }
    }

    private fun handleRemoteSessionInvalidation(reason: String) {
        if (sessionUserId.isBlank() && currentScreen == "login") return
        polling = false
        handler.removeCallbacks(eventPoll)
        E2EEBridgeManager.stop(this)
        try { stopService(Intent(this, BackgroundMessagingService::class.java)) } catch (_: Exception) { }
        sessionUserId = ""
        selectedThreadId = ""
        latestEventId = 0L
        notificationEvents.clear()
                foregroundNotifiedEvents.clear()
        currentMessages = JSONArray()
        messageMemoryCache.clear()
        io.execute {
            try { FcaBridgeClient.call("logout") } catch (_: Exception) { }
            try { SessionVault.clear(this) } catch (_: Exception) { }
            handler.post {
                clearFacebookAuthenticationCookies()
                loginWebView?.let { view ->
                    view.stopLoading()
                    (view.parent as? ViewGroup)?.removeView(view)
                    view.destroy()
                }
                loginWebView = null
                inAppWebView?.let { view ->
                    view.stopLoading()
                    (view.parent as? ViewGroup)?.removeView(view)
                    view.destroy()
                }
                inAppWebView = null
                (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancelAll()
                showLogin(reason)
            }
        }
    }

    private fun logout() {
        polling = false
        handler.removeCallbacks(eventPoll)
        stopService(Intent(this, BackgroundMessagingService::class.java))
        E2EEBridgeManager.stop(this)
        val oldUserId = sessionUserId
        sessionUserId = ""
        selectedThreadId = ""
        latestEventId = 0L
        notificationEvents.clear()
                foregroundNotifiedEvents.clear()
        io.execute {
            try { FcaBridgeClient.call("logout") } catch (_: Exception) { }
            try { ThreadCache.clear(this, oldUserId) } catch (_: Exception) { }
            try { MessageCache.clear(this, oldUserId) } catch (_: Exception) { }
            try { SessionVault.clear(this) } catch (_: Exception) { }
            handler.post {
                clearFacebookAuthenticationCookies()
                loginWebView?.let { view ->
                    view.stopLoading()
                    (view.parent as? ViewGroup)?.removeView(view)
                    view.clearHistory()
                    view.destroy()
                }
                loginWebView = null
                inAppWebView?.let { view ->
                    view.stopLoading()
                    (view.parent as? ViewGroup)?.removeView(view)
                    view.clearHistory()
                    view.destroy()
                }
                inAppWebView = null
                (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancelAll()
                showLogin(null)
            }
        }
    }

    private fun header(title: String, action: String?, onAction: (() -> Unit)? = null): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(14), dp(8))
            setBackgroundColor(page)
        }
        row.addView(label(title, 22, ink, true), LinearLayout.LayoutParams(0, -2, 1f))
        if (action != null) {
            val button = label(action, 25, ink, true).apply { gravity = Gravity.CENTER; background = rounded(surface, 22) }
            row.addView(button, LinearLayout.LayoutParams(dp(44), dp(42)))
            button.setOnClickListener { onAction?.invoke() }
        } else if (sessionUserId.isNotBlank()) {
            val button = label("⋮", 25, ink, true).apply { gravity = Gravity.CENTER }
            row.addView(button, LinearLayout.LayoutParams(dp(44), dp(42)))
            button.setOnClickListener { logout() }
        }
        return row
    }

    private fun sectionTitle(value: String): View =
        label(value, 18, ink, true).apply {
            setPadding(dp(18), dp(8), dp(18), dp(8))
        }

    private inner class MutedBellDrawable(private val tint: Int) : android.graphics.drawable.Drawable() {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = tint
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = 2.0f
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
        }

        override fun draw(canvas: android.graphics.Canvas) {
            val b = bounds
            val side = minOf(b.width(), b.height()).toFloat()
            if (side <= 0f) return
            val save = canvas.save()
            canvas.translate(b.left.toFloat(), b.top.toFloat())
            canvas.scale(side / 24f, side / 24f)
            val bell = android.graphics.Path().apply {
                moveTo(6f, 17f)
                lineTo(7.2f, 15.5f)
                lineTo(7.2f, 10.5f)
                cubicTo(7.2f, 7.1f, 9.1f, 5f, 12f, 5f)
                cubicTo(14.9f, 5f, 16.8f, 7.1f, 16.8f, 10.5f)
                lineTo(16.8f, 15.5f)
                lineTo(18f, 17f)
                close()
                moveTo(10f, 19f)
                cubicTo(10.8f, 20.2f, 13.2f, 20.2f, 14f, 19f)
            }
            canvas.drawPath(bell, paint)
            canvas.drawLine(4f, 4f, 20f, 20f, paint)
            canvas.restoreToCount(save)
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { paint.colorFilter = colorFilter }
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    private fun chatRow(
        name: String,
        preview: String,
        unreadCount: Int,
        timestamp: String,
        avatarUrl: String,
        isGroup: Boolean,
        onClick: () -> Unit,
        onLongClick: (() -> Unit)? = null,
        isActive: Boolean = false,
        isMuted: Boolean = false
    ): View {
        val unread = unreadCount > 0
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), dp(10), dp(7), dp(10))
            minimumHeight = dp(76)
            isClickable = true
            isFocusable = true
            background = selectableBackground()
            setOnClickListener {
                animate().alpha(0.88f).setDuration(70).withEndAction { alpha = 1f; onClick() }.start()
            }
            isLongClickable = onLongClick != null
            setOnLongClickListener {
                val action = onLongClick
                if (action == null) false else { action(); true }
            }
        }
        val avatarSlot = FrameLayout(this).apply { clipChildren = false; clipToPadding = false }
        avatarSlot.addView(avatarView(avatarUrl, name, 56), FrameLayout.LayoutParams(-1, -1))
        if (isActive) {
            avatarSlot.addView(View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.rgb(46, 204, 113))
                    setStroke(dp(2), surface)
                }
            }, FrameLayout.LayoutParams(dp(14), dp(14), Gravity.BOTTOM or Gravity.END))
        }
        row.addView(avatarSlot, LinearLayout.LayoutParams(dp(56), dp(56)))
        val textColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(13), 0, dp(7), 0)
        }
        val titleLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleLine.addView(label(name, 15, ink, unread).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (isMuted) {
            titleLine.addView(ImageView(this).apply {
                setImageDrawable(MutedBellDrawable(muted))
                contentDescription = "Muted conversation"
                scaleType = ImageView.ScaleType.FIT_CENTER
            }, LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                leftMargin = dp(4)
                rightMargin = dp(3)
            })
        }
        if (timestamp.isNotBlank()) titleLine.addView(label(timestamp, 10, if (unread) blue else muted, unread).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), 0, 0, 0)
        })
        textColumn.addView(titleLine)
        val previewLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        previewLine.addView(label(preview, 13, if (unread) ink else muted, unread).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (unread) {
            val countText = if (unreadCount > 99) "99+" else unreadCount.toString()
            previewLine.addView(TextView(this).apply {
                text = countText
                textSize = 10f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                includeFontPadding = false
                setTextColor(Color.WHITE)
                setPadding(dp(6), dp(3), dp(6), dp(3))
                background = rounded(blue, 14)
                minWidth = dp(20)
            }, LinearLayout.LayoutParams(-2, dp(20)).apply { leftMargin = dp(6) })
        }
        textColumn.addView(previewLine.apply { setPadding(0, dp(4), 0, 0) })
        if (isGroup) textColumn.addView(label("GROUP", 9, muted, true).apply {
            letterSpacing = 0.06f
            setPadding(0, dp(3), 0, 0)
        })
        row.addView(textColumn, LinearLayout.LayoutParams(0, -2, 1f))
        return row
    }

    private fun inferMediaType(mimeType: String, filename: String): String {
        val mime = mimeType.substringBefore(';').trim().lowercase()
        if (mime.startsWith("image/")) return "image"
        if (mime.startsWith("video/")) return "video"
        if (mime.startsWith("audio/")) return "audio"
        return when (filename.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "bmp" -> "image"
            "mp4", "m4v", "mov", "webm", "mkv", "3gp" -> "video"
            "mp3", "m4a", "aac", "wav", "ogg", "opus", "flac", "amr", "wma" -> "audio"
            else -> "file"
        }
    }

    private fun attachmentDisplayType(attachment: JSONObject): String {
        val rawType = attachment.optString("type").trim().lowercase()
        val mimeType = attachment.optString("mimeType")
            .ifBlank { attachment.optString("contentType") }
            .ifBlank { attachment.optString("content_type") }
        val filename = attachment.optString("fileName").ifBlank { attachment.optString("filename") }.ifBlank { attachment.optString("name") }
        val inferred = inferMediaType(mimeType, filename)
        return if (rawType.isBlank() || rawType == "file" || rawType == "document" || rawType == "unknown") inferred else rawType
    }

    private fun isEncryptedPlaceholderName(value: String): Boolean {
        val name = value.trim()
        return name.equals("Encrypted", true) || name.startsWith("Encrypted chat ·", true) ||
            name.startsWith("Encrypted group ·", true) || name.equals("Messenger conversation", true) ||
            name.equals("Conversation Messenger", true)
    }

    private fun participantTitle(participants: JSONArray): String {
        val names = mutableListOf<String>()
        for (index in 0 until participants.length()) {
            val participant = participants.optJSONObject(index) ?: continue
            val id = participantId(participant)
            val name = participant.optString("name")
                .ifBlank { participant.optString("fullName") }
                .ifBlank { participant.optString("firstName") }
                .ifBlank { participant.optString("displayName") }
            if (name.isNotBlank() && name != "null" && !name.equals("Facebook user", true) &&
                id != sessionUserId) names.add(name)
        }
        return names.take(3).joinToString(", ").ifBlank { "Messenger conversation" }
    }

    private fun bottomBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(5), dp(4), dp(5))
            elevation = dp(12).toFloat()
            setBackgroundColor(if (themeMode == "LIGHT") Color.WHITE else Color.BLACK)
            // Explicit full-width layout prevents weighted tabs from collapsing
            // into content-sized columns on different Android display densities.
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(64)
            )
        }
        val items = listOf("Chats", "People", "Notifications", "Menu")
        val active = when (currentScreen) {
            "people" -> 1
            "notifications" -> 2
            "settings" -> 3
            else -> 0
        }
        items.forEachIndexed { index, item ->
            val selected = index == active
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                contentDescription = item
                minimumWidth = 0
                setPadding(dp(2), dp(3), dp(2), dp(3))
                background = selectableBackground()
                setOnClickListener {
                    when (item) {
                        "Chats" -> showChats("INBOX")
                        "People" -> showPeople()
                        "Notifications" -> showNotifications()
                        "Menu" -> showSettings()
                    }
                }
            }
            col.addView(navigationIcon(index, if (selected) blue else muted),
                LinearLayout.LayoutParams(dp(26), dp(26)))
            col.addView(label(item, 10, if (selected) blue else muted, selected).apply {
                gravity = Gravity.CENTER
                includeFontPadding = false
                maxLines = 1
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(-1, dp(18)))
            bar.addView(col, LinearLayout.LayoutParams(0, dp(52), 1f))
        }
        return bar
    }

    private fun showPeople() {
        cacheChatsScreenIfVisible()
        currentScreen = "people"
        root.animate().cancel()
        root.removeAllViews()
        root.alpha = 0.94f
        root.animate().alpha(1f).setDuration(170).start()
        root.addView(header("People", "↻") { showPeople() })
        root.addView(runtimeStatus)
        val scroll = ScrollView(this)
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(16))
        }
        list.addView(label("Friends", 18, ink, true).apply { setPadding(0, dp(8), 0, dp(12)) })
        list.addView(label("Loading your Facebook friends…", 13, muted, false))
        scroll.addView(list)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(bottomBar())
        io.execute {
            try {
                val response = FcaBridgeClient.call("friends", JSONObject(), 60000)
                val friends = response.optJSONArray("friends") ?: JSONArray()
                handler.post {
                    list.removeAllViews()
                    list.addView(label("Friends · " + friends.length(), 18, ink, true).apply { setPadding(0, dp(8), 0, dp(12)) })
                    for (i in 0 until friends.length()) {
                        val person = friends.optJSONObject(i) ?: continue
                        val id = person.optString("userID").ifBlank { person.optString("id") }
                        val name = person.optString("name").ifBlank { person.optString("fullName").ifBlank { "Facebook user" } }
                        val photo = person.optString("profilePicture").ifBlank { person.optString("thumbSrc") }
                        val row = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(0, dp(8), 0, dp(8))
                            setOnClickListener {
                                if (id.isNotBlank()) {
                                    val known = findThread(id)
                                    openConversation(known?.optString("threadID")?.takeIf { !it.isNullOrBlank() } ?: id, name, newConversation = known == null)
                                }
                            }
                        }
                        row.addView(avatarView(photo, name, 44), LinearLayout.LayoutParams(dp(44), dp(44)))
                        row.addView(label(name + if (id.isNotBlank()) "\\n" + id else "", 14, ink, true).apply { setPadding(dp(12), 0, 0, 0) },
                            LinearLayout.LayoutParams(0, -2, 1f))
                        list.addView(row)
                    }
                    if (friends.length() == 0) list.addView(label("No friends were found.", 13, muted, false))
                }
            } catch (error: Exception) {
                handler.post { list.removeAllViews(); list.addView(label("Could not load friends: " + safeMessage(error), 13, Color.rgb(190, 55, 55), false)) }
            }
        }
    }

    private fun resolveCachedE2EEThreadForPeer(peerId: String): JSONObject? {
        if (peerId.isBlank() || peerId == "null" || sessionUserId.isBlank()) return null
        val encrypted = try { JSONArray(E2EEBridgeManager.getE2EEThreads(sessionUserId)) }
            catch (_: Exception) { JSONArray() }
        for (index in 0 until encrypted.length()) {
            val source = encrypted.optJSONObject(index) ?: continue
            val id = source.optString("id").ifBlank { source.optString("threadID") }.trim()
            val serverKey = source.optString("serverThreadKey").trim()
            val type = source.optInt("type", source.optInt("threadType", source.optInt("thread_type", 0)))
            if (id.isBlank() || !E2EEBridgeManager.isE2EEThreadType(type) ||
                E2EEBridgeManager.isGroupThreadType(type)) continue
            val participants = source.optJSONArray("participants") ?: JSONArray()
            val peerMatches = id == peerId || serverKey == peerId ||
                (0 until participants.length()).any { participantIndex ->
                    participantId(participants.optJSONObject(participantIndex) ?: JSONObject()) == peerId
                }
            if (!peerMatches) continue
            return JSONObject(source.toString()).apply {
                put("threadID", id)
                if (serverKey.isNotBlank()) put("serverThreadKey", serverKey)
                put("threadType", type)
                put("isE2EE", true)
                put("isGroup", false)
            }
        }
        return null
    }

    private fun findThread(id: String): JSONObject? {
        for (source in listOf(threadItems, remoteSearchResults ?: JSONArray())) {
            for (i in 0 until source.length()) {
                val item = source.optJSONObject(i) ?: continue
                if (item.optString("threadID") == id || item.optString("threadId") == id ||
                    item.optString("id") == id || item.optString("serverThreadKey") == id ||
                    item.optString("server_thread_key") == id) return item
            }
        }
        return null
    }

    private fun adoptCachedE2EEThreadForActiveConversation() {
        if (currentScreen != "conversation" || selectedThreadId.isBlank()) return
        val requestedId = selectedThreadId
        val native = resolveCachedE2EEThreadForPeer(requestedId) ?: return
        val canonicalId = native.optString("threadID").ifBlank { native.optString("id") }
        if (canonicalId.isBlank() || canonicalId == "null") return
        threadItems = mergeE2EEThreads(threadItems, JSONArray().put(native).toString())
        if (canonicalId != requestedId) {
            messageMemoryCache.remove(requestedId)?.let { messageMemoryCache[canonicalId] = it }
            conversationScrollPositions.remove(requestedId)?.let { conversationScrollPositions[canonicalId] = it }
            selectedThreadId = canonicalId
            if (isChatHeadWindow) intent.putExtra(ChatHeadActivity.EXTRA_THREAD_ID, canonicalId)
        }
        selectedThreadIsNewConversation = false
        val row = findThread(canonicalId) ?: native
        val resolvedName = threadDisplayTitle(row, row.optJSONArray("participants") ?: JSONArray())
        if (resolvedName.isNotBlank() && resolvedName != "Messenger conversation") selectedThreadName = resolvedName
        AppDebugLog.record("INFO", "E2EE", "Active friend conversation matched Messenger's native encrypted thread cache")
        val snapshot = JSONArray(threadItems.toString())
        val accountId = sessionUserId
        threadIo.execute {
            try { ThreadCache.save(this, accountId, "INBOX", snapshot) }
            catch (error: Exception) {
                AppDebugLog.record("WARN", "E2EE", "Active encrypted thread cache save failed: " + safeMessage(error).take(120))
            }
        }
        maybeLoadE2EEHistory(canonicalId)
    }

    private fun parsePresenceStatus(value: Any?): Int? {
        when (value) {
            is Number -> return value.toInt()
            is Boolean -> return if (value) 2 else 0
            is String -> {
                val normalized = value.trim().lowercase()
                return when (normalized) {
                    "active", "online", "available", "true" -> 2
                    "idle", "inactive", "offline", "false" -> 0
                    else -> normalized.toIntOrNull()
                }
            }
            is JSONObject -> {
                for (key in listOf("p", "status", "statuses", "state", "active", "online", "availability")) {
                    if (value.has(key)) {
                        val nested = parsePresenceStatus(value.opt(key))
                        if (nested != null) return nested
                    }
                }
                val keys = value.keys()
                var idleStatus: Int? = null
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (key.contains("time", true) || key.contains("timestamp", true) || key.contains("lastactive", true)) continue
                    val nested = parsePresenceStatus(value.opt(key))
                    if (nested == 2) return 2
                    if (nested == 0) idleStatus = 0
                }
                return idleStatus
            }
            is JSONArray -> {
                var idleStatus: Int? = null
                for (index in 0 until value.length()) {
                    val nested = parsePresenceStatus(value.opt(index))
                    if (nested == 2) return 2
                    if (nested == 0) idleStatus = 0
                }
                return idleStatus
            }
        }
        return null
    }

    private fun presenceParticipantIds(thread: JSONObject?): List<String> {
        val participants = thread?.optJSONArray("participants") ?: JSONArray()
        return (0 until participants.length()).mapNotNull { index ->
            val participant = participants.opt(index)
            val id = if (participant is JSONObject) {
                participant.optString("userID").ifBlank { participant.optString("id") }
                    .ifBlank { participant.optString("userId") }
            } else participant?.toString().orEmpty()
            id.takeIf { it.isNotBlank() && it != "null" }
        }.distinct()
    }

    private fun presenceLastActiveLabel(timestampValue: Long): String {
        if (timestampValue <= 0L) return "Last seen time unavailable"
        val timestamp = if (timestampValue < 1_000_000_000_000L) timestampValue * 1000L else timestampValue
        val date = java.util.Date(timestamp)
        val timeText = android.text.format.DateFormat.getTimeFormat(this).format(date)
        val now = java.util.Calendar.getInstance()
        val lastSeen = java.util.Calendar.getInstance().apply { timeInMillis = timestamp }
        val sameDay = now.get(java.util.Calendar.ERA) == lastSeen.get(java.util.Calendar.ERA) &&
            now.get(java.util.Calendar.YEAR) == lastSeen.get(java.util.Calendar.YEAR) &&
            now.get(java.util.Calendar.DAY_OF_YEAR) == lastSeen.get(java.util.Calendar.DAY_OF_YEAR)
        if (sameDay) return "Last seen today at $timeText"
        val yesterday = (now.clone() as java.util.Calendar).apply {
            add(java.util.Calendar.DAY_OF_YEAR, -1)
        }
        val isYesterday = yesterday.get(java.util.Calendar.ERA) == lastSeen.get(java.util.Calendar.ERA) &&
            yesterday.get(java.util.Calendar.YEAR) == lastSeen.get(java.util.Calendar.YEAR) &&
            yesterday.get(java.util.Calendar.DAY_OF_YEAR) == lastSeen.get(java.util.Calendar.DAY_OF_YEAR)
        if (isYesterday) return "Last seen yesterday at $timeText"
        val dateText = android.text.format.DateFormat.getMediumDateFormat(this).format(date)
        return "Last seen $dateText at $timeText"
    }

    private fun conversationPresenceText(threadId: String, thread: JSONObject?): String {
        val participants = thread?.optJSONArray("participants") ?: JSONArray()
        val participantIds = presenceParticipantIds(thread).filter { it != sessionUserId }
        val threadType = thread?.optInt("threadType", thread.optInt("thread_type", thread.optInt("type", 0))) ?: 0
        val isGroup = thread?.optBoolean("isGroup", false) == true ||
            E2EEBridgeManager.isGroupThreadType(threadType) || participants.length() > 2
        if (isGroup) {
            val activeCount = participantIds.count { presenceByUserId[it]?.statusCode == 2 }
            return if (activeCount > 0) "$activeCount active now · ${participants.length()} members"
                else "${participants.length()} members"
        }
        val peerId = participantIds.firstOrNull() ?: threadId
        val presence = presenceByUserId[peerId] ?: return "Active status unavailable"
        return when (presence.statusCode) {
            2 -> "Active now"
            0 -> presenceLastActiveLabel(presence.lastActiveAt)
            else -> "Active status unavailable"
        }
    }

    private fun updateConversationPresence() {
        if (currentScreen != "conversation" || selectedThreadId.isBlank()) return
        val thread = findThread(selectedThreadId)
        val participants = presenceParticipantIds(thread).filter { it != sessionUserId }
        val threadType = thread?.optInt("threadType", thread.optInt("thread_type", thread.optInt("type", 0))) ?: 0
        val isGroup = thread?.optBoolean("isGroup", false) == true ||
            E2EEBridgeManager.isGroupThreadType(threadType) ||
            (thread?.optJSONArray("participants")?.length() ?: 0) > 2
        val peerId = participants.firstOrNull() ?: selectedThreadId
        conversationStatusLabel?.text = conversationPresenceText(selectedThreadId, thread)
        conversationPresenceDot?.visibility =
            if (!isGroup && presenceByUserId[peerId]?.statusCode == 2) View.VISIBLE else View.GONE
    }

    private fun showNewMessageDialog() {
        val query = EditText(this).apply { hint = "Facebook name or numeric user ID" }
        dialogBuilder().setTitle("New message").setView(query)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Search") { _, _ ->
                val value = query.text.toString().trim()
                if (value.isBlank()) return@setPositiveButton
                io.execute {
                    try {
                        val result = FcaBridgeClient.call("resolveUser", JSONObject().put("query", value), 60000)
                        val users = result.optJSONArray("users") ?: JSONArray()
                        handler.post {
                            if (users.length() == 0) { toast("No matching Facebook user found"); return@post }
                            val ids = mutableListOf<String>()
                            val names = mutableListOf<String>()
                            for (i in 0 until users.length()) {
                                val user = users.optJSONObject(i) ?: continue
                                val id = user.optString("userID")
                                if (id.isBlank()) continue
                                ids.add(id)
                                names.add(user.optString("name").ifBlank { id })
                            }
                            if (ids.isEmpty()) { toast("No usable Facebook user ID returned"); return@post }
                            dialogBuilder().setTitle("Choose person")
                                .setItems(names.toTypedArray()) { _, index ->
                                    val id = ids[index]
                                    val name = names[index]
                                    openConversation(id, name, newConversation = findThread(id) == null)
                                }.show()
                        }
                    } catch (error: Exception) {
                        handler.post { toast("User search failed: " + safeMessage(error)) }
                    }
                }
            }.show()
    }

    private fun showNewGroupDialog() {
        val title = EditText(this).apply { hint = "Group name" }
        val members = EditText(this).apply { hint = "At least 2 Facebook user IDs, comma separated" }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(title); addView(members)
        }
        dialogBuilder().setTitle("Create group chat").setView(layout)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Create") { _, _ ->
                val ids = members.text.toString().split(",").map { it.trim() }.filter { it.isNotBlank() }.distinct()
                if (ids.size < 2) {
                    toast("Enter at least two member IDs.")
                    return@setPositiveButton
                }
                val payload = JSONObject().put("action", "createGroup")
                    .put("title", title.text.toString().trim())
                    .put("userIds", JSONArray(ids))
                io.execute {
                    try {
                        val result = FcaBridgeClient.call("threadAction", payload, 60000)
                        handler.post {
                            toast("Group created")
                            val id = result.optString("threadId")
                            if (id.isNotBlank()) openConversation(id, title.text.toString().ifBlank { "New group" })
                        }
                    } catch (error: Exception) {
                        handler.post { toast("Could not create group: ${safeMessage(error)}") }
                    }
                }
            }.show()
    }

    private fun showChatHeadRestrictedSettingsGuide() {
        val prefs = ExternalPreferences.get(this, "omega_chat_heads")
        val stage = prefs.getInt("permission_guide_stage", 0)
        if (stage == 1) {
            dialogBuilder()
                .setTitle("Chat Heads চালু করার পরের ধাপ")
                .setMessage("এখন Android-এর অনুমতি দিতে হবে। নিচের বোতাম চাপলে Display over other apps সেটিংস খুলবে। সেখানে OmegA Messenger নির্বাচন করে অনুমতিটি চালু করুন।")
                .setNegativeButton("পরে করব") { _, _ -> prefs.edit().putInt("permission_guide_stage", 0).apply() }
                .setOnCancelListener { prefs.edit().putInt("permission_guide_stage", 0).apply() }
                .setPositiveButton("অনুমতি সেটিংস খুলুন") { _, _ ->
                    prefs.edit().putInt("permission_guide_stage", 0).putBoolean("permission_pending", true).apply()
                    openChatHeadOverlaySettings()
                }
                .show()
            return
        }
        dialogBuilder()
            .setTitle("Chat Heads-এর অনুমতি চালু করুন")
            .setMessage("Android নিরাপত্তার কারণে এই অ্যাপের বিশেষ অনুমতি বন্ধ রাখতে পারে। অনুমতি দিতে:\n\n১. App Info খুলুন।\n২. উপরের ডান পাশের ⋮ মেনু চাপুন।\n৩. Allow restricted settings নির্বাচন করুন।\n৪. অনুমতি চালু করে OmegA Messenger-এ ফিরে আসুন।\n\nএরপর আবার Chat Heads চালু করুন।")
            .setNegativeButton("বাতিল", null)
            .setPositiveButton("App Info খুলুন") { _, _ ->
                prefs.edit().putInt("permission_guide_stage", 1).apply()
                try {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                } catch (_: Exception) {
                    prefs.edit().putInt("permission_guide_stage", 0).apply()
                    toast("Could not open App Info. Open OmegA Messenger App Info from your phone Settings.")
                }
            }
            .show()
    }

    private fun openChatHeadOverlaySettings() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            ExternalPreferences.get(this, "omega_chat_heads").edit().putBoolean("permission_pending", false).apply()
            toast("Could not open permission settings. Enable Display over other apps from your phone Settings.")
        }
    }

    private fun startChatHead(threadId: String, title: String, avatarUrl: String = "") {
        if (threadId.isBlank()) return
        val prefs = ExternalPreferences.get(this, "omega_chat_heads")
        if (!prefs.getBoolean("enabled", false)) { toast("Enable Chat Heads in Menu first."); return }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            prefs.edit().putBoolean("enabled", false)
                .putString("pending_thread_id", threadId).putString("pending_thread_name", title)
                .putString("pending_thread_avatar", avatarUrl).apply()
            showChatHeadRestrictedSettingsGuide()
            return
        }
        try {
            startService(Intent(this, ChatHeadService::class.java).setAction(ChatHeadService.ACTION_SHOW)
                .putExtra(ChatHeadService.EXTRA_THREAD_ID, threadId).putExtra(ChatHeadService.EXTRA_THREAD_NAME, title)
                .putExtra(ChatHeadService.EXTRA_AVATAR_URL, avatarUrl))
        } catch (error: Exception) { toast("Could not open Chat Head: " + safeMessage(error)) }
    }

    private fun showConversationListMenu(thread: JSONObject) {
        val threadId = thread.optString("threadID")
        if (threadId.isBlank() || threadId == "null") return
        val title = thread.optString("name").takeIf { it.isNotBlank() && it != "null" }
            ?: participantTitle(thread.optJSONArray("participants") ?: JSONArray())
        val archived = currentFolder == "ARCHIVED"
        val options: List<Triple<String, String, () -> Unit>> = listOf(
            Triple("✉", "Open conversation", { openConversation(threadId, title) }),
            Triple("◉", "Open Chat Head", {
                val participants = thread.optJSONArray("participants") ?: JSONArray()
                val avatar = thread.optString("imageSrc").takeIf { it.startsWith("http") } ?: participantAvatar(participants)
                startChatHead(threadId, title, avatar)
            }),
            Triple("ⓘ", "Conversation details", { showConversationInfo(thread) }),
            Triple("◷", if (NotificationMuteSync.isMuted(this, sessionUserId, threadId, thread)) "Unmute notifications" else "Mute notifications", {
                if (NotificationMuteSync.isMuted(this, sessionUserId, threadId, thread)) {
                    runThreadActionFor(threadId, "mute", JSONObject().put("seconds", 0))
                } else showThreadMuteDialog(threadId)
            }),
            Triple("▣", if (archived) "Unarchive conversation" else "Archive conversation", {
                runThreadActionFor(threadId, "archive", JSONObject().put("enabled", !archived))
            }),
            Triple("▤", "Delete conversation", {
                dialogBuilder().setMessage("Delete this conversation from your inbox?")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Delete") { _, _ ->
                        runThreadActionFor(threadId, "delete", JSONObject(), returnToChats = true)
                    }.show()
            })
        )
        showMessengerSheet(title, options)
    }

    private fun showThreadMuteDialog(threadId: String) {
        val labels = arrayOf("1 hour", "8 hours", "24 hours", "Until I turn it back on")
        val seconds = intArrayOf(3600, 28800, 86400, -1)
        dialogBuilder().setTitle("Mute notifications")
            .setItems(labels) { _, index ->
                runThreadActionFor(threadId, "mute", JSONObject().put("seconds", seconds[index]))
            }.show()
    }

    private fun showConversationMenu(thread: JSONObject?) {
        if (thread == null) return
        val options: List<Triple<String, String, () -> Unit>> = listOf(
            Triple("♙", "View members & details", { showConversationInfo(thread) }),
            Triple("✎", "Rename group", { inputDialog("Rename group", thread.optString("name"), "Save") { value -> runThreadAction("rename", JSONObject().put("title", value)) } }),
            Triple("☺", "Change chat emoji", { inputDialog("Chat emoji", "❤️", "Apply") { value -> runThreadAction("emoji", JSONObject().put("emoji", value)) } }),
            Triple("◉", "Change chat color", { showThreadColorDialog() }),
            Triple("◷", if (NotificationMuteSync.isMuted(this, sessionUserId, selectedThreadId, thread)) "Unmute notifications" else "Mute notifications", {
                if (NotificationMuteSync.isMuted(this, sessionUserId, selectedThreadId, thread)) {
                    runThreadAction("mute", JSONObject().put("seconds", 0))
                } else showMuteDialog()
            }),
            Triple("▣", if (currentFolder == "ARCHIVED") "Unarchive conversation" else "Archive conversation", { runThreadAction("archive", JSONObject().put("enabled", currentFolder != "ARCHIVED")) }),
            Triple("☷", "Create poll", { showPollDialog() }),
            Triple("＋", "Add members", { inputDialog("Member Facebook IDs (comma separated)", "", "Add") { value ->
                val ids = value.split(",").map { it.trim() }.filter { it.isNotBlank() }
                runThreadAction("addMembers", JSONObject().put("userIds", JSONArray(ids)))
            } }),
            Triple("✦", "Change member nickname", { showNicknameDialog(thread) }),
            Triple("♙", "Make/remove admin", { showAdminDialog(thread) }),
            Triple("−", "Remove member", { showRemoveMemberDialog(thread) }),
            Triple("▤", "Delete conversation", {
                dialogBuilder().setMessage("Delete this conversation from your inbox?")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Delete") { _, _ -> runThreadAction("delete", JSONObject(), returnToChats = true) }.show()
            })
        )
        showMessengerSheet("Conversation", options)
    }

    private fun showConversationInfo(thread: JSONObject?) {
        if (thread == null) return
        val participants = thread.optJSONArray("participants") ?: JSONArray()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        content.addView(label("Conversation ID: ${thread.optString("threadID")}", 11, muted, false))
        content.addView(label("${participants.length()} members · Tap a person to open their inbox", 13, muted, false).apply {
            setPadding(0, dp(6), 0, dp(10))
        })
        val memberScroll = ScrollView(this)
        val memberList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (i in 0 until participants.length()) {
            val person = participants.optJSONObject(i) ?: continue
            val userId = person.optString("userID").takeIf { it.isNotBlank() && it != "null" } ?: continue
            val name = person.optString("name").takeIf { it.isNotBlank() && it != "null" } ?: "Facebook user"
            val photoUrl = person.optString("profilePicture").takeIf { it.startsWith("http") }
                ?: person.optString("thumbSrc").takeIf { it.startsWith("http") }.orEmpty()
            val memberRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(8), dp(4), dp(8))
                isClickable = true
                isFocusable = true
                background = selectableBackground()
            }
            memberRow.addView(avatarView(photoUrl, name, 42), LinearLayout.LayoutParams(dp(42), dp(42)))
            memberRow.addView(label(name, 15, ink, true).apply {
                setPadding(dp(12), 0, 0, 0)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            memberRow.addView(label("Message", 12, blue, true))
            memberRow.setOnClickListener { openConversation(userId, name, newConversation = findThread(userId) == null) }
            memberList.addView(memberRow)
        }
        memberScroll.addView(memberList)
        content.addView(memberScroll, LinearLayout.LayoutParams(-1, dp(420)))
        dialogBuilder().setTitle(thread.optString("name", "Group members"))
            .setView(content).setPositiveButton("Close", null).show()
    }

    private fun inputDialog(title: String, hint: String, positive: String, onValue: (String) -> Unit) {
        val input = EditText(this).apply { setText(hint); setSelection(text.length) }
        dialogBuilder().setTitle(title).setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton(positive) { _, _ -> onValue(input.text.toString().trim()) }.show()
    }

    private fun showThreadColorDialog() {
        // IDs are taken from this FCA build's THREAD_COLORS map.
        val colors = arrayOf("Messenger Blue", "Viking", "Golden Poppy", "Radical Red", "Shocking", "Free Speech Green", "Pumpkin", "Light Coral", "Medium Slate Blue", "Deep Sky Blue", "Brilliant Rose")
        val ids = arrayOf("196241301102133", "1928399724138152", "174636906462322", "2129984390566328", "2058653964378557", "2136751179887052", "175615189761153", "980963458735625", "234137870477637", "2442142322678320", "169463077092846")
        dialogBuilder().setTitle("Chat color")
            .setItems(colors) { _, index ->
                runThreadAction("color", JSONObject().put("color", ids[index]))
            }.show()
    }

    private fun showMuteDialog() {
        val labels = arrayOf("1 hour", "8 hours", "24 hours", "Until I turn it back on")
        val seconds = intArrayOf(3600, 28800, 86400, -1)
        dialogBuilder().setTitle("Mute notifications")
            .setItems(labels) { _, index ->
                runThreadAction("mute", JSONObject().put("seconds", seconds[index]))
            }.show()
    }

    private fun showPollDialog() {
        val question = EditText(this).apply { hint = "Ask a question" }
        val first = EditText(this).apply { hint = "Option 1" }
        val second = EditText(this).apply { hint = "Option 2" }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(question); addView(first); addView(second)
        }
        dialogBuilder().setTitle("Create poll").setView(layout)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Create") { _, _ ->
                val q = question.text.toString().trim()
                val a = first.text.toString().trim()
                val b = second.text.toString().trim()
                if (q.isNotBlank() && a.isNotBlank() && b.isNotBlank()) {
                    runThreadAction("poll", JSONObject().put("question", q).put("options", JSONArray(listOf(a, b))))
                }
            }.show()
    }

    private fun showNicknameDialog(thread: JSONObject) {
        val members = thread.optJSONArray("participants") ?: JSONArray()
        val ids = mutableListOf<String>()
        val names = mutableListOf<String>()
        for (i in 0 until members.length()) {
            val member = members.optJSONObject(i) ?: continue
            val id = member.optString("userID")
            if (id.isNotBlank() && id != sessionUserId) {
                ids.add(id); names.add(member.optString("name").ifBlank { id })
            }
        }
        if (ids.isEmpty()) return
        dialogBuilder().setTitle("Choose member").setItems(names.toTypedArray()) { _, index ->
            inputDialog("Set nickname", names[index], "Save") { nickname ->
                runThreadAction("nickname", JSONObject().put("userId", ids[index]).put("nickname", nickname))
            }
        }.show()
    }

    private fun showAdminDialog(thread: JSONObject) {
        val members = thread.optJSONArray("participants") ?: JSONArray()
        val ids = mutableListOf<String>()
        val names = mutableListOf<String>()
        for (i in 0 until members.length()) {
            val member = members.optJSONObject(i) ?: continue
            val id = member.optString("userID")
            if (id.isNotBlank() && id != sessionUserId) {
                ids.add(id); names.add(member.optString("name").ifBlank { id })
            }
        }
        if (ids.isEmpty()) return
        dialogBuilder().setTitle("Choose member")
            .setItems(names.toTypedArray()) { _, index ->
                val choices = arrayOf("Make admin", "Remove admin")
                dialogBuilder().setItems(choices) { _, action ->
                    runThreadAction("admin", JSONObject().put("userId", ids[index]).put("enabled", action == 0))
                }.show()
            }.show()
    }

    private fun showRemoveMemberDialog(thread: JSONObject) {
        val members = thread.optJSONArray("participants") ?: JSONArray()
        val ids = mutableListOf<String>()
        val names = mutableListOf<String>()
        for (i in 0 until members.length()) {
            val member = members.optJSONObject(i) ?: continue
            val id = member.optString("userID")
            if (id.isNotBlank() && id != sessionUserId) {
                ids.add(id); names.add(member.optString("name").ifBlank { id })
            }
        }
        if (ids.isEmpty()) return
        dialogBuilder().setTitle("Remove member")
            .setItems(names.toTypedArray()) { _, index ->
                dialogBuilder().setMessage("Remove ${names[index]} from this group?")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Remove") { _, _ ->
                        runThreadAction("removeMember", JSONObject().put("userId", ids[index]))
                    }.show()
            }.show()
    }

    private fun runThreadAction(action: String, extra: JSONObject = JSONObject(), returnToChats: Boolean = false) {
        runThreadActionFor(selectedThreadId, action, extra, returnToChats)
    }

    private fun runThreadActionFor(
        threadId: String,
        action: String,
        extra: JSONObject = JSONObject(),
        returnToChats: Boolean = false
    ) {
        if (threadId.isBlank()) return
        val threadForAction = if (action == "mute") findThread(threadId) else null
        val serverThreadId = if (action == "mute") {
            threadForAction?.optString("serverThreadKey")?.trim()
                ?.takeIf { it.isNotBlank() && it != "null" } ?: threadId
        } else threadId
        if (action == "mute" && !serverThreadId.matches(Regex("\\d{1,30}"))) {
            handler.post { toast("This E2EE conversation has no valid Messenger thread key for mute control") }
            return
        }
        val payload = JSONObject().put("action", action).put("threadId", serverThreadId)
        val keys = extra.keys()
        while (keys.hasNext()) { val key = keys.next(); payload.put(key, extra.opt(key)) }
        io.execute {
            try {
                FcaBridgeClient.call("threadAction", payload, 60000)
                if (action == "mute") {
                    val seconds = extra.optLong("seconds", 0L)
                    NotificationMuteSync.applyActionState(
                        this, sessionUserId, serverThreadId, threadId, seconds
                    )
                    AppDebugLog.record("INFO", "NOTIFICATIONS",
                        if (seconds == 0L) "Applied successful Messenger unmute action locally" else "Applied successful Messenger mute action locally")
                }
                handler.post {
                    toast("Conversation updated")
                    if (returnToChats) showChats()
                    else if (currentScreen == "chats") refreshThreads()
                    else if (action != "mute" && currentScreen == "conversation" && selectedThreadId == threadId) {
                        openConversation(threadId, selectedThreadName)
                    }
                }
            } catch (error: Exception) {
                handler.post { toast("Conversation action failed: ${safeMessage(error)}") }
            }
        }
    }

    private fun showNotifications() {
        cacheChatsScreenIfVisible()
        currentScreen = "notifications"
        root.animate().cancel()
        root.removeAllViews()
        root.alpha = 0.94f
        root.animate().alpha(1f).setDuration(170).start()
        root.addView(header("Notifications", "↻") { showNotifications() })
        root.addView(runtimeStatus)
        val scroll = ScrollView(this)
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(16))
        }
        if (notificationEvents.isEmpty()) {
            list.addView(label("No recent activity. New messages will appear here while connected.", 14, muted, false).apply { setPadding(0, dp(18), 0, dp(18)) })
        } else {
            list.addView(label("Recent activity", 18, ink, true).apply { setPadding(0, dp(8), 0, dp(12)) })
            notificationEvents.forEach { item ->
                val event = item.optJSONObject("event") ?: item
                val threadId = event.optString("threadID")
                val sender = event.optString("senderName").ifBlank { event.optString("senderID").ifBlank { "Messenger" } }
                val eventType = event.optString("type").lowercase()
                val body = event.optString("body").takeIf { it.isNotBlank() && it != "null" }
                    ?: if (eventType == "event" || event.has("logMessageType")) systemEventText(event)
                    else when {
                        eventType.contains("unsend") || eventType.contains("message_deleted") -> "Message unsent"
                        eventType.contains("reaction") -> "Reacted to a message"
                        eventType.contains("reply") -> "Replied to a message"
                        eventType == "error" -> event.optString("message", "Realtime error")
                        else -> "New message activity"
                    }
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(8), dp(12), dp(8), dp(12))
                    isClickable = threadId.isNotBlank()
                    isFocusable = true
                    background = selectableBackground()
                    setOnClickListener {
                        if (threadId.isNotBlank()) {
                            val thread = findThread(threadId)
                            openConversation(threadId, thread?.optString("name")?.takeIf { !it.isNullOrBlank() } ?: sender)
                        }
                    }
                }
                row.addView(label(sender, 14, ink, true))
                row.addView(label(body, 13, muted, false).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, dp(3), 0, 0) })
                list.addView(row)
                list.addView(View(this).apply { setBackgroundColor(separator) }, LinearLayout.LayoutParams(-1, dp(1)))
            }
        }
        scroll.addView(list)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(bottomBar())
    }
    private fun updateSystemBarAppearance() {
        var flags = 0
        if (themeMode == "LIGHT" && Build.VERSION.SDK_INT >= 23) {
            flags = flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        }
        if (themeMode == "LIGHT" && Build.VERSION.SDK_INT >= 26) {
            flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
        window.decorView.systemUiVisibility = flags
    }

    private fun applyTheme(mode: String, persist: Boolean = true) {
        themeMode = if (mode.equals("LIGHT", true)) "LIGHT" else "DARK"
        if (themeMode == "LIGHT") {
            ink = Color.rgb(20, 25, 34)
            muted = Color.rgb(105, 112, 124)
            blue = Color.rgb(0, 132, 255)
            page = Color.rgb(247, 248, 250)
            surface = Color.rgb(235, 238, 243)
            separator = Color.rgb(220, 224, 230)
        } else {
            ink = Color.rgb(245, 245, 245)
            muted = Color.rgb(170, 170, 175)
            blue = Color.rgb(0, 132, 255)
            page = Color.BLACK
            surface = Color.rgb(28, 28, 30)
            separator = Color.rgb(42, 42, 45)
        }
        if (persist) ExternalPreferences.get(this@MainActivity, "omega_ui").edit().putString("theme", themeMode).apply()
        window.statusBarColor = page
        window.navigationBarColor = page
        updateSystemBarAppearance()
        if (::root.isInitialized) root.setBackgroundColor(page)
    }

    private fun showInAppBrowser(url: String, title: String) {
        if (url.isNotBlank() && !url.startsWith("https://")) {
            toast("Only secure HTTPS pages can be opened in the in-app browser.")
            return
        }
        currentScreen = "in-app-browser"
        root.animate().cancel()
        root.removeAllViews()
        root.alpha = 0.94f
        root.animate().alpha(1f).setDuration(170).start()
        val exitBrowser = {
            val originId = browserOriginConversationId
            val originName = browserOriginConversationName
            browserOriginConversationId = ""
            browserOriginConversationName = ""
            if (originId.isNotBlank()) openConversation(originId, originName.ifBlank { "Conversation" })
            else showSettings()
        }
        val browserHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(12), dp(8))
        }
        browserHeader.addView(label(title, 18, ink, true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val browserOverflow = label("⋮", 25, ink, true).apply {
            gravity = Gravity.CENTER
            background = rounded(surface, 20)
            contentDescription = "Browser options"
            isClickable = true
            isFocusable = true
        }
        val browserExit = label("×", 29, ink, true).apply {
            gravity = Gravity.CENTER
            background = rounded(surface, 20)
            contentDescription = "Exit browser"
            isClickable = true
            isFocusable = true
        }
        browserHeader.addView(browserOverflow, LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(6) })
        browserHeader.addView(browserExit, LinearLayout.LayoutParams(dp(40), dp(40)))
        browserExit.setOnClickListener { exitBrowser() }
        root.addView(browserHeader, LinearLayout.LayoutParams(-1, dp(56)))
        val browser = inAppWebView ?: WebView(this).also { inAppWebView = it }
        (browser.parent as? ViewGroup)?.removeView(browser)

        browserOverflow.setOnClickListener {
            val popup = android.widget.PopupMenu(this, browserOverflow)
            popup.menu.add(Menu.NONE, 1, Menu.NONE, "Back").isEnabled = browser.canGoBack()
            popup.menu.add(Menu.NONE, 2, Menu.NONE, "Forward").isEnabled = browser.canGoForward()
            popup.menu.add(Menu.NONE, 3, Menu.NONE, "Reload")
            popup.menu.add(Menu.NONE, 4, Menu.NONE, "Copy link")
            popup.menu.add(Menu.NONE, 5, Menu.NONE, "Open in Chrome")
            popup.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> { if (browser.canGoBack()) browser.goBack() }
                    2 -> { if (browser.canGoForward()) browser.goForward() }
                    3 -> browser.reload()
                    4 -> {
                        val currentUrl = browser.url.orEmpty()
                        if (currentUrl.startsWith("https://")) {
                            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("Facebook page link", currentUrl))
                            toast("Page link copied")
                        } else toast("No secure page link to copy")
                    }
                    5 -> {
                        val currentUrl = browser.url.orEmpty()
                        if (currentUrl.startsWith("https://")) openExternalInChrome(currentUrl)
                        else toast("No secure page link to open")
                    }
                }
                true
            }
            popup.show()
        }
        CookieManager.getInstance().setAcceptCookie(true)
        browser.settings.javaScriptEnabled = true
        browser.settings.domStorageEnabled = true
        browser.settings.loadsImagesAutomatically = true
        browser.settings.cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
        if (Build.VERSION.SDK_INT >= 26) browser.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, true)
        browser.settings.allowFileAccess = false
        browser.settings.allowContentAccess = false
        browser.settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        progress.max = 100
        val browserFrame = FrameLayout(this)
        browserFrame.addView(browser, FrameLayout.LayoutParams(-1, -1))
        val browserLoadingOverlay = FrameLayout(this).apply {
            setBackgroundColor(page)
            isClickable = true
            isFocusable = true
            visibility = View.GONE
        }
        val browserLoadingContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        browserLoadingContent.addView(ProgressBar(this).apply { isIndeterminate = true },
            LinearLayout.LayoutParams(dp(42), dp(42)).apply { bottomMargin = dp(14) })
        browserLoadingContent.addView(label("Loading page…", 14, ink, true))
        browserLoadingOverlay.addView(browserLoadingContent, FrameLayout.LayoutParams(-1, -1))
        browserFrame.addView(browserLoadingOverlay, FrameLayout.LayoutParams(-1, -1))
        browser.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
            }
        }
        browser.webViewClient = object : WebViewClient() {
            private var pageLoadStartedAt = 0L
            private var logoutNavigationObserved = false
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                browserLoadingOverlay.visibility = View.VISIBLE
                val uri = Uri.parse(url)
                if (uri.host?.lowercase()?.let { it == "facebook.com" || it.endsWith(".facebook.com") } == true &&
                    uri.path.orEmpty().contains("logout", ignoreCase = true)) {
                    logoutNavigationObserved = true
                }
                pageLoadStartedAt = android.os.SystemClock.elapsedRealtime()
                AppDebugLog.record("INFO", "BROWSER", "Page load started: " + (uri.host ?: "unknown host"))
                super.onPageStarted(view, url, favicon)
            }
            override fun onPageFinished(view: WebView, url: String) {
                val elapsed = (android.os.SystemClock.elapsedRealtime() - pageLoadStartedAt).coerceAtLeast(0L)
                val uri = Uri.parse(url)
                val host = uri.host?.lowercase().orEmpty()
                val isFacebook = host == "facebook.com" || host.endsWith(".facebook.com")
                val loginDestination = uri.path.orEmpty().let {
                    it.equals("/login", true) || it.equals("/login/", true) ||
                        it.endsWith("/login.php", true)
                }
                val cookies = if (isFacebook) CookieManager.getInstance()
                    .getCookie("https://www.facebook.com").orEmpty() else ""
                val hasSessionCookies =
                    Regex("""(?:^|;\\s*)c_user=([^;]+)""").containsMatchIn(cookies) &&
                    Regex("""(?:^|;\\s*)xs=([^;]+)""").containsMatchIn(cookies)
                val explicitLogout = uri.getQueryParameter("logged_out") == "1" ||
                    uri.getQueryParameter("logout") == "1"
                if (currentScreen == "in-app-browser" && isFacebook &&
                    (explicitLogout || (logoutNavigationObserved && (loginDestination || !hasSessionCookies)) ||
                        (loginDestination && !hasSessionCookies))) {
                    logoutNavigationObserved = false
                    AppDebugLog.record("WARN", "BROWSER", "Facebook logout detected; invalidating the OmegA session")
                    handler.post {
                        if (!isFinishing && !isDestroyed && currentScreen == "in-app-browser" && sessionUserId.isNotBlank()) {
                            handleRemoteSessionInvalidation("Facebook was logged out in the in-app browser. Sign in again to continue.")
                        }
                    }
                    super.onPageFinished(view, url)
                    return
                }
                AppDebugLog.record("INFO", "BROWSER", "Page load finished: " + (uri.host ?: "unknown host") + " (" + elapsed + " ms)")
                browserLoadingOverlay.visibility = View.GONE
                super.onPageFinished(view, url)
            }
            override fun onReceivedError(view: WebView, request: android.webkit.WebResourceRequest, error: android.webkit.WebResourceError) {
                if (request.isForMainFrame) {
                    browserLoadingOverlay.visibility = View.GONE
                    AppDebugLog.record("ERROR", "BROWSER", "Main page load failed: " + (request.url.host ?: "unknown host") + "; code=" + error.errorCode + "; " + error.description)
                }
                super.onReceivedError(view, request, error)
            }
            override fun onReceivedHttpError(view: WebView, request: android.webkit.WebResourceRequest, response: android.webkit.WebResourceResponse) {
                if (request.isForMainFrame) AppDebugLog.record("WARN", "BROWSER", "Main page returned HTTP " + response.statusCode + ": " + (request.url.host ?: "unknown host"))
                super.onReceivedHttpError(view, request, response)
            }
            private fun openInbox(uri: Uri): Boolean {
                val pathMatch = Regex("^/(?:messages/t|messenger/t|t)/([0-9]+)").find(uri.path.orEmpty())
                val id = pathMatch?.groupValues?.get(1)
                    ?: uri.getQueryParameter("ids")?.split(",")?.firstOrNull()
                    ?: uri.getQueryParameter("to")
                    ?: if (uri.scheme.equals("fb-messenger", true)) uri.path.orEmpty().trim('/').takeIf { it.matches(Regex("^\\d+$")) } else null
                if (id.isNullOrBlank() || !id.matches(Regex("^\\d+$"))) return false
                returnBrowserToConversation(id)
                return true
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean {
                val uri = request.url
                if (openInbox(uri)) return true
                return uri.scheme != "https"
            }
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                val uri = Uri.parse(url)
                if (openInbox(uri)) return true
                return uri.scheme != "https"
            }
            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                val uri = Uri.parse(url)
                if (uri.path.orEmpty().matches(Regex("^/(?:messages/t|messenger/t)/[0-9]+/?$")) && currentScreen == "in-app-browser") {
                    val id = uri.lastPathSegment.orEmpty()
                    if (id.isNotBlank()) returnBrowserToConversation(id)
                }
            }
        }
        root.addView(progress, LinearLayout.LayoutParams(-1, dp(3)))
        root.addView(browserFrame, LinearLayout.LayoutParams(-1, 0, 1f))
        if (url.isNotBlank() && browser.url != url) browser.loadUrl(url)
        else if (browser.url.isNullOrBlank()) browserLoadingOverlay.visibility = View.VISIBLE
    }

    private fun returnBrowserToConversation(threadId: String) {
        if (threadId.isBlank()) return
        returnToBrowserAfterConversation = true
        val thread = findThread(threadId)
        openConversation(threadId, thread?.optString("name")?.takeIf { it.isNotBlank() && it != "null" } ?: "Facebook user")
    }

    private fun copyContactLink(title: String, url: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("$title link", url))
    }

    private fun openFacebookProfileInApp(userId: String) {
        if (!userId.matches(Regex("^\\d+$"))) { toast("Invalid Facebook profile ID"); return }
        if (currentScreen == "conversation") {
            browserOriginConversationId = selectedThreadId
            browserOriginConversationName = selectedThreadName
        } else {
            browserOriginConversationId = ""
            browserOriginConversationName = ""
        }
        showInAppBrowser("https://www.facebook.com/profile.php?id=$userId", "Facebook Profile")
    }

    private fun openFacebookProfile(userId: String) {
        if (!userId.matches(Regex("^\\d+$"))) { toast("Invalid Facebook profile ID"); return }
        val appIntent = Intent(Intent.ACTION_VIEW, Uri.parse("fb://profile/$userId")).setPackage("com.facebook.katana")
        try { startActivity(appIntent) }
        catch (_: Exception) { openExternalInChrome("https://www.facebook.com/profile.php?id=$userId") }
    }

    private fun openExternalInChrome(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage("com.android.chrome")
        try { startActivity(intent) }
        catch (_: Exception) {
            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            catch (_: Exception) { toast("Cannot open this link.") }
        }
    }

    private fun effectiveThreadType(threadId: String, fallbackType: Int): Int {
        if (threadId.isBlank()) return fallbackType
        val syncedType = E2EEBridgeManager.getThreadType(sessionUserId, threadId)
        return if (syncedType > 0) syncedType else fallbackType
    }

    private fun isE2EEThread(threadId: String, thread: JSONObject?, threadType: Int): Boolean =
        E2EEBridgeManager.isE2EEThreadType(effectiveThreadType(threadId, threadType)) ||
            thread?.optBoolean("isE2EE", false) == true ||
            thread?.optBoolean("isEncrypted", false) == true

    private fun isE2EEGroupThread(threadId: String, thread: JSONObject?, threadType: Int): Boolean =
        E2EEBridgeManager.isGroupThreadType(effectiveThreadType(threadId, threadType)) ||
            thread?.optBoolean("isGroup", false) == true ||
            (thread?.optJSONArray("participants")?.length() ?: 0) > 2

    private fun registerE2EEReceiver() {
        if (e2eeReceiverRegistered) return
        val filter = IntentFilter(E2EEBridgeManager.ACTION_EVENT)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(e2eeEventReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(e2eeEventReceiver, filter)
        }
        e2eeReceiverRegistered = true
    }

    private fun isE2EEHistoryRestored(userId: String): Boolean {
        if (userId.isBlank()) return false
        return ExternalPreferences.get(this, "omega_e2ee")
            .getBoolean("history_restored_$userId", false)
    }

    private fun setE2EEHistoryRestored(userId: String, restored: Boolean) {
        if (userId.isBlank()) return
        ExternalPreferences.get(this, "omega_e2ee").edit()
            .putBoolean("history_restored_$userId", restored).apply()
    }

    private fun resumeE2EE(cookie: String, userId: String) {
        // Always connect the encrypted transport after a verified account login.
        // Legacy "enabled=false" preferences are intentionally ignored; E2EE has no
        // user-facing on/off switch.
        val e2eeCookieHeader = buildE2EECookieHeader(cookie, userId)
        E2EEBridgeManager.start(this, e2eeCookieHeader, userId) { ok, message ->

            val detail = if (ok) "Encrypted transport reconnected" else "Encrypted transport reconnect failed: " + message.take(160)
            AppDebugLog.record(if (ok) "INFO" else "WARN", "E2EE", detail)
            if (!ok) return@start
            handler.post {
                if (sessionUserId == userId) {
                    if (currentScreen == "chats") refreshE2EEInboxSnapshot()
                    if (currentScreen == "conversation" && selectedThreadId.isNotBlank()) {
                        maybeLoadE2EEHistory(selectedThreadId)
                    }
                }
            }
            E2EEBridgeManager.getSecureStorageStatus(userId) { raw, error ->
                if (error != null) {
                    AppDebugLog.record("WARN", "E2EE", "Secure Storage status unavailable: " + error.take(160))
                    return@getSecureStorageStatus
                }
                val secureStatus = try { JSONObject(raw.orEmpty()) } catch (_: Exception) {
                    AppDebugLog.record("WARN", "E2EE", "Secure Storage returned an unreadable status")
                    return@getSecureStorageStatus
                }
                setE2EEHistoryRestored(userId, secureStatus.optBoolean("historyRestored", false))
                if (secureStatus.optBoolean("enrollmentPending", false)) {
                    E2EEBridgeManager.retryHistoryEnrollment(userId) { result, retryError ->
                        val restored = try {
                            val state = JSONObject(result.orEmpty()).optString("status")
                            state == "restored" || state == "already_restored"
                        } catch (_: Exception) { false }
                        if (retryError == null && restored) {
                            setE2EEHistoryRestored(userId, true)
                            AppDebugLog.record("INFO", "E2EE", "Pending Secure Storage history enrollment completed")
                            handler.post {
                                if (sessionUserId == userId && currentScreen == "conversation" && selectedThreadId.isNotBlank()) {
                                    maybeLoadE2EEHistory(selectedThreadId, force = true)
                                }
                            }
                        } else if (retryError != null) {
                            AppDebugLog.record("WARN", "E2EE", "Secure Storage enrollment retry failed: " + retryError.take(160))
                        }
                    }
                } else if (secureStatus.optBoolean("hasBackup", false) &&
                    secureStatus.optBoolean("hasPIN", false) &&
                    !secureStatus.optBoolean("historyRestored", false)) {
                    handler.post {
                        if (!isFinishing && !isDestroyed && sessionUserId == userId &&
                            currentScreen != "login" && e2eeRestorePromptedForUser != userId) {
                            e2eeRestorePromptedForUser = userId
                            promptE2EEPin(null)
                        }
                    }
                }
            }
        }
    }

    private fun showE2EEMessageNotification(data: JSONObject, threadId: String, messageId: String, senderId: String) {
        if (senderId == sessionUserId || threadId.isBlank() || messageId.isBlank()) return
        if (!foregroundNotifiedEvents.add("e2ee:$messageId")) return
        while (foregroundNotifiedEvents.size > 300) foregroundNotifiedEvents.remove(foregroundNotifiedEvents.first())
        val mentioned = NotificationPolicy.isMentioned(data, sessionUserId)
        if (!NotificationPolicy.shouldNotify(isConversationMuted(threadId), mentioned)) {
            AppDebugLog.record("INFO", "NOTIFICATIONS", "Suppressed muted foreground encrypted message without a matching mention")
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val thread = findThread(threadId)
        val title = thread?.optString("name")?.takeIf { it.isNotBlank() && it != "null" }
            ?: "Encrypted conversation"
        val attachments = data.optJSONArray("attachments")
        val body = data.optString("text").takeIf { it.isNotBlank() }
            ?: if (attachments != null && attachments.length() > 0) "Encrypted attachment" else "New encrypted message"
        val notificationId = messageId.hashCode()
        val pending = PendingIntent.getActivity(
            this, notificationId, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            android.app.Notification.Builder(this, NOTIFICATION_CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            android.app.Notification.Builder(this)
        }
        val notification = builder
            .setSmallIcon(android.R.drawable.sym_action_chat)
            .setCategory(android.app.Notification.CATEGORY_MESSAGE)
            .setPriority(android.app.Notification.PRIORITY_DEFAULT)
            .setContentTitle(title)
            .setVisibility(android.app.Notification.VISIBILITY_PRIVATE)
            .setContentText(body)
            .setStyle(android.app.Notification.BigTextStyle().bigText(body))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        try { (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(notificationId, notification) }
        catch (_: SecurityException) { }
    }

    private fun handleE2EEEvent(raw: String?) {
        if (raw.isNullOrBlank()) return
        try {
            val envelope = JSONObject(raw)
            val type = envelope.optString("type")
            when (type) {
                "e2eeMessage" -> {
                    val data = envelope.optJSONObject("data") ?: run {
                        AppDebugLog.record("WARN", "E2EE", "Decrypted message event had no data object")
                        return
                    }
                    val threadId = data.optString("threadId").trim()
                    val messageId = data.optString("id").trim()
                    val senderId = data.optString("senderId").ifBlank {
                        data.optString("senderJid").substringBefore("@").takeIf { value ->
                            value.isNotBlank() && value.all { it.isDigit() }
                        }.orEmpty()
                    }
                    if (threadId.isBlank() || messageId.isBlank() || senderId.isBlank()) {
                        AppDebugLog.record("WARN", "E2EE",
                            "Decrypted message event was incomplete (thread=" + threadId.isNotBlank() +
                                ", id=" + messageId.isNotBlank() + ", sender=" + senderId.isNotBlank() + ")")
                        return
                    }
                    val attachments = data.optJSONArray("attachments") ?: JSONArray()
                    val replyTo = data.optJSONObject("replyTo")
                    val message = JSONObject()
                        .put("messageID", messageId)
                        .put("threadID", threadId)
                        .put("senderID", senderId)
                        .put("senderName", if (senderId == sessionUserId) "You" else "Facebook user")
                        .put("senderJid", data.optString("senderJid"))
                        .put("chatJid", data.optString("chatJid"))
                        .put("body", data.optString("text"))
                        .put("timestamp", data.optLong("timestampMs", 0L))
                        .put("type", "message")
                        .put("isE2EE", true)
                    if (attachments.length() > 0) message.put("attachments", attachments)
                    data.optJSONArray("mentions")?.let { message.put("mentions", it) }
                    if (replyTo != null) message.put("replyTo", replyTo)
                    data.optString("serverThreadKey").takeIf { it.isNotBlank() && it != "null" }?.let {
                        message.put("serverThreadKey", it)
                    }
                    AppDebugLog.record("INFO", "E2EE",
                        "Decrypted message received (attachments=" + attachments.length() +
                            ", reply=" + (replyTo != null) + ", textLength=" + data.optString("text").length + ")")
                    handler.post {
                        showE2EEMessageNotification(data, threadId, messageId, senderId)
                        // Route decrypted events through the same realtime merge path as FCA/MQTT.
                        // That path updates the conversation cache AND the visible inbox preview;
                        // the previous inactive-chat branch only saved history, then re-merged a
                        // local-sync snapshot whose non-empty snippet could remain stale forever.
                        val applied = applyIncomingMessageEvent(message, threadId)
                        AppDebugLog.record(
                            "INFO", "E2EE",
                            "Decrypted message routed through realtime conversation/inbox pipeline (applied=$applied)"
                        )
                        if (currentScreen == "chats" && currentFolder == "INBOX") {
                            // Also allow newly discovered encrypted-only threads into the visible inbox.
                            refreshE2EEInboxSnapshot()
                        } else if (currentScreen == "conversation") {
                            adoptCachedE2EEThreadForActiveConversation()
                        }
                    }
                }
                "disconnected" -> {
                    val data = envelope.optJSONObject("data")
                    if (data?.optBoolean("isE2EE", false) == true) {
                        AppDebugLog.record("WARN", "E2EE", "Encrypted transport disconnected")
                    }
                }
                "error" -> {
                    val detail = envelope.optJSONObject("data")?.optString("message").orEmpty()
                        .ifBlank { envelope.optString("message") }
                    AppDebugLog.record("WARN", "E2EE",
                        "Encrypted messaging reported an error" + if (detail.isBlank()) "" else ": " + detail.take(160))
                }
                "e2eeConnected", "reconnected" -> {
                    AppDebugLog.record("INFO", "E2EE", "Encrypted transport ready")
                    handler.post {
                        if (sessionUserId.isNotBlank()) {
                            if (currentScreen == "chats" && currentFolder == "INBOX") refreshE2EEInboxSnapshot()
                            if (currentScreen == "conversation" && selectedThreadId.isNotBlank()) {
                                adoptCachedE2EEThreadForActiveConversation()
                                maybeLoadE2EEHistory(selectedThreadId)
                            }
                        }
                    }
                }
                "inboxCacheUpdated", "inboxSyncCompleted" -> {
                    val data = envelope.optJSONObject("data")
                    if (type == "inboxCacheUpdated") {
                        AppDebugLog.record(
                            "INFO", "INBOX",
                            "Initial encrypted inbox cache available: threads=${data?.optInt("threadCacheCount") ?: 0}, encrypted=${data?.optInt("encryptedThreadCount") ?: 0}"
                        )
                    } else {
                        AppDebugLog.record(
                            "INFO", "INBOX",
                            "Background encrypted inbox sync completed (pages=${data?.optInt("pages") ?: 0})"
                        )
                    }
                    handler.post {
                        if (sessionUserId.isNotBlank()) {
                            if (currentScreen == "chats" && currentFolder == "INBOX") refreshE2EEInboxSnapshot()
                            if (currentScreen == "conversation") adoptCachedE2EEThreadForActiveConversation()
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Never log raw encrypted events; event bodies may contain plaintext.
        }
    }

    private fun sendEncryptedTextBlocking(
        threadId: String,
        isGroup: Boolean,
        text: String,
        replyToId: String,
        replyToSenderJid: String
    ): JSONObject {
        val numericThreadId = threadId.toLongOrNull()
            ?: throw IOException("Encrypted Messenger thread ID is invalid")
        val latch = CountDownLatch(1)
        var result: String? = null
        var failure: String? = null
        E2EEBridgeManager.sendText(
            sessionUserId, numericThreadId, isGroup, text, replyToId, replyToSenderJid
        ) { value, error ->
            result = value
            failure = error
            latch.countDown()
        }
        if (!latch.await(60, TimeUnit.SECONDS)) {
            throw IOException("Encrypted message send timed out")
        }
        failure?.let { throw IOException(it) }
        return JSONObject(result ?: throw IOException("Encrypted message send returned no result"))
    }

    private fun sendEncryptedMediaBlocking(
        threadId: String, isGroup: Boolean, mediaType: String, data: ByteArray,
        mimeType: String, filename: String, caption: String, replyToId: String, replyToSenderJid: String
    ): JSONObject {
        val numericThreadId = threadId.toLongOrNull() ?: throw IOException("Encrypted Messenger thread ID is invalid")
        AppDebugLog.record("INFO", "E2EE_MEDIA",
            "Encrypted media send started: type=$mediaType, mime=${mimeType.substringBefore(';').take(80)}, bytes=${data.size}, group=$isGroup")
        val latch = CountDownLatch(1)
        var result: String? = null
        var failure: String? = null
        E2EEBridgeManager.sendMedia(sessionUserId, numericThreadId, isGroup, mediaType, data, mimeType, filename,
            caption, 0, 0, 0, replyToId, replyToSenderJid) { value, error ->
            result = value; failure = error; latch.countDown()
        }
        if (!latch.await(120, TimeUnit.SECONDS)) throw IOException("Encrypted media send timed out")
        failure?.let {
            AppDebugLog.record("ERROR", "E2EE_MEDIA", "Encrypted media send failed: type=$mediaType, error=${it.take(160)}")
            throw IOException(it)
        }
        val mediaResult = JSONObject(result ?: throw IOException("Encrypted media send returned no result"))
        if (caption.isNotBlank() && mediaType !in setOf("image", "video")) {
            // Messenger's encrypted audio/document format has no inline caption field.
            // Send the caption as a second E2EE text message to the exact same chat.
            AppDebugLog.record("INFO", "E2EE_MEDIA",
                "Sending separate encrypted caption: type=$mediaType, group=$isGroup")
            try {
                val captionResult = sendEncryptedTextBlocking(threadId, isGroup, caption, replyToId, replyToSenderJid)
                val captionMessageId = captionResult.optString("messageId")
                if (captionMessageId.isBlank()) {
                    throw IOException("Encrypted caption send returned no message ID")
                }
                mediaResult.put("captionMessageId", captionMessageId)
                    .put("captionTimestampMs", captionResult.optLong("timestampMs", System.currentTimeMillis()))
                AppDebugLog.record("INFO", "E2EE_MEDIA",
                    "Separate encrypted caption sent: type=$mediaType, group=$isGroup, messageId=$captionMessageId, delivery=${captionResult.optString("deliveryStatus", "unknown")}")
            } catch (error: Exception) {
                AppDebugLog.record("ERROR", "E2EE_MEDIA",
                    "Separate encrypted caption failed: type=$mediaType, group=$isGroup, error=${safeMessage(error).take(160)}")
                throw IOException("Media was sent, but its encrypted caption could not be sent: ${safeMessage(error).take(140)}", error)
            }
        }
        AppDebugLog.record("INFO", "E2EE_MEDIA", "Encrypted media send completed: type=$mediaType")
        return mediaResult
    }

    private fun downloadEncryptedMediaBlocking(optionsJson: String): ByteArray {
        val latch = CountDownLatch(1)
        var result: ByteArray? = null
        var failure: String? = null
        E2EEBridgeManager.downloadMedia(sessionUserId, optionsJson) { value, error ->
            result = value; failure = error; latch.countDown()
        }
        if (!latch.await(120, TimeUnit.SECONDS)) throw IOException("Encrypted media download timed out")
        failure?.let { throw IOException(it) }
        return result ?: throw IOException("Encrypted media download returned no data")
    }

    private fun promptE2EEPin(statusView: TextView?) {
        val pinInput = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(android.text.InputFilter.LengthFilter(6))
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_DONE
            // The real EditText owns input, paste, selection and backspace. The six
            // Messenger-style cells below are a visual representation of its value.
            alpha = 0.01f
            background = null
            setPadding(0, 0, 0, 0)
        }
        val pinCells = (0 until 6).map {
            TextView(this).apply {
                gravity = Gravity.CENTER
                textSize = 22f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ink)
                includeFontPadding = false
                background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(surface)
                    setStroke(dp(1), separator)
                }
                layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                    if (it > 0) marginStart = dp(7)
                }
            }
        }
        val cellsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setOnClickListener {
                pinInput.requestFocus()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                imm.showSoftInput(pinInput, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
        }
        pinCells.forEach { cellsRow.addView(it) }
        val helper = label("Enter your 6-digit Messenger Secure Storage PIN", 13, muted, false).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(18))
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(10), dp(24), dp(4))
            addView(helper, LinearLayout.LayoutParams(-1, -2))
            addView(cellsRow, LinearLayout.LayoutParams(-1, -2))
            addView(pinInput, LinearLayout.LayoutParams(dp(1), dp(1)))
        }
        fun renderPin() {
            val value = pinInput.text?.toString().orEmpty()
            pinCells.forEachIndexed { index, cell ->
                cell.text = value.getOrNull(index)?.toString().orEmpty()
                val active = index == value.length && value.length < 6
                val stroke = when {
                    active -> blue
                    index < value.length -> if (themeMode == "LIGHT") Color.rgb(133, 183, 245) else Color.rgb(76, 119, 184)
                    else -> separator
                }
                cell.background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(surface)
                    setStroke(dp(if (active) 2 else 1), stroke)
                }
            }
        }
        pinInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = renderPin()
            override fun afterTextChanged(s: Editable?) = Unit
        })
        cellsRow.setOnClickListener {
            pinInput.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.showSoftInput(pinInput, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
        renderPin()

        val dialog = dialogBuilder()
            .setTitle("Restore encrypted history")
            .setView(content)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Restore", null)
            .create()
        dialog.setOnShowListener {
            val restoreButton = dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
            restoreButton.isEnabled = false
            restoreButton.setOnClickListener {
                val pin = pinInput.text?.toString().orEmpty()
                if (pin.length != 6 || pin.any { it !in '0'..'9' }) return@setOnClickListener
                dialog.dismiss()
                statusView?.text = "Restoring encrypted history…"
                E2EEBridgeManager.restorePin(sessionUserId, pin) { result, error ->
                    handler.post {
                        if (error != null) {
                            statusView?.text = error
                            toast("History restore failed: " + error)
                        } else {
                            val status = try { JSONObject(result.orEmpty()).optString("status") } catch (_: Exception) { "" }
                            when (status) {
                                "restored" -> {
                                    val pinVerified = try { JSONObject(result.orEmpty()).optBoolean("pinVerified", false) } catch (_: Exception) { false }
                                    setE2EEHistoryRestored(sessionUserId, true)
                                    statusView?.text = if (pinVerified) {
                                        "Secure Storage PIN verified and encrypted history restored."
                                    } else {
                                        "Existing Secure Storage enrollment completed. This attempt did not verify the PIN."
                                    }
                                    if (currentScreen == "conversation" && selectedThreadId.isNotBlank()) {
                                        maybeLoadE2EEHistory(selectedThreadId, force = true)
                                    }
                                    toast(if (pinVerified) "Messenger encrypted history restored."
                                        else "History enrollment completed; PIN was not checked.")
                                }
                                "already_restored" -> {
                                    setE2EEHistoryRestored(sessionUserId, true)
                                    statusView?.text = "Encrypted history is already restored. The PIN entered was not checked."
                                    if (currentScreen == "conversation" && selectedThreadId.isNotBlank()) {
                                        maybeLoadE2EEHistory(selectedThreadId, force = true)
                                    }
                                    toast("History already restored; PIN was not verified.")
                                }
                                "invalid_pin" -> {
                                    val attempts = try { JSONObject(result.orEmpty()).optInt("attemptsRemaining", -1) } catch (_: Exception) { -1 }
                                    val suffix = if (attempts >= 0) " Attempts remaining: " + attempts + "." else ""
                                    statusView?.text = "Incorrect Secure Storage PIN." + suffix
                                    toast("Incorrect PIN." + suffix)
                                }
                                "enrollment_pending" -> {
                                    statusView?.text = "Secure Storage enrollment is pending. Try restore again when the connection is stable."
                                    toast("Secure Storage enrollment is pending.")
                                }
                                "no_backup" -> {
                                    statusView?.text = "No Messenger Secure Storage backup was found."
                                    toast("No Secure Storage backup found.")
                                }
                                "pin_not_enabled" -> {
                                    statusView?.text = "This Messenger backup does not have a PIN enabled."
                                    toast("Secure Storage PIN is not enabled.")
                                }
                                else -> {
                                    statusView?.text = "Secure Storage recovery status: " + status.ifBlank { "unknown" }
                                    toast(statusView?.text?.toString() ?: "Secure Storage recovery status: " + status.ifBlank { "unknown" })
                                }
                            }
                        }
                    }
                }
            }
            pinInput.requestFocus()
            pinInput.post {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                imm.showSoftInput(pinInput, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
        }
        pinInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.isEnabled = s?.length == 6
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        dialog.show()
    }

    private fun requestE2EEHistoryRestore(statusView: TextView) {
        if (!E2EEBridgeManager.isConnected(sessionUserId)) {
            toast("Secure messaging is still connecting. Try again shortly.")
            return
        }
        E2EEBridgeManager.getSecureStorageStatus(sessionUserId) { raw, error ->
            handler.post {
                if (error != null) {
                    statusView.text = "Secure Storage status unavailable: " + error.take(160)
                    toast(statusView.text.toString())
                    return@post
                }
                val state = try { JSONObject(raw.orEmpty()) } catch (_: Exception) {
                    statusView.text = "Messenger Secure Storage returned an unreadable status."
                    toast(statusView.text.toString())
                    return@post
                }
                when {
                    state.optBoolean("historyRestored", false) -> {
                        setE2EEHistoryRestored(sessionUserId, true)
                        statusView.text = "Encrypted history is already restored. No PIN is required."
                        toast("Encrypted history is already restored.")
                        if (currentScreen == "conversation" && selectedThreadId.isNotBlank()) {
                            maybeLoadE2EEHistory(selectedThreadId, force = true)
                        }
                    }
                    state.optBoolean("enrollmentPending", false) -> {
                        statusView.text = "Completing the pending Secure Storage enrollment…"
                        E2EEBridgeManager.retryHistoryEnrollment(sessionUserId) { result, retryError ->
                            handler.post {
                                if (retryError != null) {
                                    statusView.text = "Secure Storage enrollment failed: " + retryError.take(160)
                                    toast(statusView.text.toString())
                                } else {
                                    val resultStatus = try { JSONObject(result.orEmpty()).optString("status") } catch (_: Exception) { "" }
                                    if (resultStatus == "restored" || resultStatus == "already_restored") {
                                        setE2EEHistoryRestored(sessionUserId, true)
                                        statusView.text = "Existing Secure Storage enrollment completed. No PIN was checked."
                                        if (currentScreen == "conversation" && selectedThreadId.isNotBlank()) {
                                            maybeLoadE2EEHistory(selectedThreadId, force = true)
                                        }
                                    } else {
                                        statusView.text = "Secure Storage enrollment remains pending."
                                    }
                                }
                            }
                        }
                    }
                    !state.optBoolean("hasBackup", false) -> {
                        statusView.text = "No Messenger Secure Storage backup was found."
                        toast(statusView.text.toString())
                    }
                    !state.optBoolean("hasPIN", false) -> {
                        statusView.text = "This Messenger backup does not have a PIN enabled."
                        toast(statusView.text.toString())
                    }
                    else -> promptE2EEPin(statusView)
                }
            }
        }
    }

    private fun parseE2EEHistoryPage(raw: String, threadId: String): Pair<JSONArray, Boolean> {
        val page = JSONObject(raw)
        val archived = page.optJSONArray("messages") ?: JSONArray()
        val converted = JSONArray()
        val participants = findThread(threadId)?.optJSONArray("participants") ?: JSONArray()
        for (index in 0 until archived.length()) {
            val source = archived.optJSONObject(index) ?: continue
            val senderId = source.optString("senderId").ifBlank { source.optString("senderID") }.trim()
            val rawMessageId = source.optString("id").ifBlank { source.optString("messageId") }
                .ifBlank { source.optString("messageID") }.ifBlank { source.optString("stanzaId") }.trim()
            val attachments = source.optJSONArray("attachments") ?: JSONArray()
            val body = source.optString("text").ifBlank { source.optString("body") }
            val timestamp = messageTimestampMillis(source) ?: 0L
            val messageId = rawMessageId.ifBlank {
                if (senderId.isNotBlank() && (body.isNotBlank() || attachments.length() > 0)) {
                    "archive:$senderId:$timestamp:${body.hashCode()}:${attachments.toString().hashCode()}"
                } else ""
            }
            if (messageId.isBlank()) continue
            val sender = (0 until participants.length()).asSequence()
                .mapNotNull { participants.optJSONObject(it) }
                .firstOrNull { participantId(it) == senderId }
            val senderName = if (senderId == sessionUserId) "You" else sender?.let {
                it.optString("name").ifBlank { it.optString("fullName") }
                    .ifBlank { it.optString("firstName") }.ifBlank { it.optString("displayName") }
            }.orEmpty().ifBlank { "Facebook user" }
            val senderPhoto = sender?.let {
                listOf("profilePicture", "thumbSrc", "profileUrl", "avatarUrl", "imageSrc", "photoUrl")
                    .asSequence().map { key -> it.optString(key).trim() }
                    .firstOrNull { url -> url.startsWith("https://", true) || url.startsWith("http://", true) }
            }.orEmpty()
            if (body.isBlank() && attachments.length() == 0) continue
            val item = JSONObject()
                .put("messageID", messageId)
                .put("threadID", threadId)
                .put("senderID", senderId)
                .put("senderName", senderName)
                .put("senderPhoto", senderPhoto)
                .put("senderJid", source.optString("senderJid"))
                .put("chatJid", source.optString("chatJid"))
                .put("body", body)
                .put("timestamp", messageTimestampMillis(source) ?: 0L)
                .put("type", "message")
                .put("isE2EE", true)
            if (attachments.length() > 0) item.put("attachments", attachments)
            arrayOf(
                "replyTo", "messageReply", "message_reply", "replyMetadata", "reply_metadata",
                "replyToMessage", "replyToMessageId", "reply_message_id", "reply_to_message",
                "repliedToMessage", "replied_to_message", "replyMessage", "quotedMessage", "quoted_message"
            ).forEach { key ->
                val value = source.opt(key)
                if (value != null && value != JSONObject.NULL) item.put(key, value)
            }
            converted.put(item)
        }
        return Pair(converted, page.optBoolean("hasMoreBefore", page.optBoolean("hasMore", false)) || archived.length() >= 50)
    }

    private fun maybeLoadE2EEHistory(threadId: String, force: Boolean = false) {
        if (!force && !ExternalPreferences.get(this, "omega_e2ee").getBoolean("history_restored_$sessionUserId", false)) return
        if (threadId != selectedThreadId || !E2EEBridgeManager.isConnected(sessionUserId)) return
        val thread = findThread(threadId) ?: return
        val threadType = thread.optInt("threadType", thread.optInt("thread_type", thread.optInt("type", 0)))
        val effectiveType = effectiveThreadType(threadId, threadType)
        val encrypted = isE2EEThread(threadId, thread, threadType)
        val groupHistory = isE2EEGroupThread(threadId, thread, threadType)
        val historyRestored = isE2EEHistoryRestored(sessionUserId)
        AppDebugLog.record("INFO", "E2EE",
            "Encrypted history routing: threadType=" + effectiveType + " encrypted=" + encrypted +
                " group=" + groupHistory + " restored=" + historyRestored + " connected=true")
        if (!encrypted) return
        val serverThreadKey = thread.optString("serverThreadKey").takeIf { it.isNotBlank() && it != "null" } ?: threadId
        synchronized(e2eeHistoryRequests) { if (!e2eeHistoryRequests.add(threadId)) return }
        E2EEBridgeManager.fetchHistory(sessionUserId, threadId, serverThreadKey, groupHistory, 0L, 50) { raw, error ->
            handler.post {
                synchronized(e2eeHistoryRequests) { e2eeHistoryRequests.remove(threadId) }
                if (threadId != selectedThreadId || currentScreen != "conversation") return@post
                if (error != null) {
                    AppDebugLog.record("WARN", "E2EE", "Encrypted history page could not be loaded: " + error.take(160))
                    if (currentMessages.length() == 0) {
                        messageListContainer?.removeAllViews()
                        messageListContainer?.addView(label("Encrypted history couldn't be loaded. Tap to retry.", 13, muted, false).apply {
                            gravity = Gravity.CENTER
                            setPadding(dp(18), dp(24), dp(18), dp(24))
                            setOnClickListener { maybeLoadE2EEHistory(threadId, force = true) }
                        })
                    }
                    return@post
                }
                try {
                    val archivePage = JSONObject(raw.orEmpty())
                    val archiveCount = archivePage.optJSONArray("messages")?.length() ?: 0
                    val decodeErrors = archivePage.optInt("decodeErrors", 0)
                    val (converted, hasMoreBefore) = parseE2EEHistoryPage(raw.orEmpty(), threadId)
                    hasMoreMessages = hasMoreBefore
                    val renderedCount = converted.length()
                    AppDebugLog.record(
                        if (renderedCount > 0) "INFO" else "WARN",
                        "E2EE",
                        "Decrypted history page: group=$groupHistory received=$archiveCount rendered=$renderedCount " +
                            "decodeErrors=$decodeErrors hasMoreBefore=$hasMoreBefore"
                    )
                    val cleanCurrent = JSONArray()
                    for (index in 0 until currentMessages.length()) {
                        val cached = currentMessages.optJSONObject(index) ?: continue
                        val cachedBody = cached.optString("body").ifBlank { cached.optString("snippet") }.trim()
                        val encryptedPlaceholder = !cached.optBoolean("isE2EE", false) &&
                            (cachedBody.equals("Encrypted", true) ||
                                cachedBody.equals("Encrypted message", true) ||
                                cachedBody.equals("End-to-end encrypted message", true) ||
                                cachedBody.equals("This message is encrypted", true))
                        if (!encryptedPlaceholder) cleanCurrent.put(cached)
                    }
                    if (renderedCount == 0) {
                        hasMoreMessages = false
                        if (cleanCurrent.length() != currentMessages.length()) {
                            currentMessages = cleanCurrent
                            messageMemoryCache[threadId] = JSONArray(cleanCurrent.toString())
                        }
                        if (cleanCurrent.length() > 0) {
                            renderMessages(cleanCurrent, scrollToBottom = false)
                        } else {
                            messageListContainer?.removeAllViews()
                            val emptyText = if (archiveCount > 0 && decodeErrors > 0) {
                                "Couldn't decrypt this history page. Tap to retry."
                            } else {
                                "No messages yet"
                            }
                            messageListContainer?.addView(label(emptyText, 13, muted, false).apply {
                                gravity = Gravity.CENTER
                                setPadding(dp(8), dp(24), dp(8), dp(24))
                                if (archiveCount > 0 && decodeErrors > 0) {
                                    setOnClickListener { maybeLoadE2EEHistory(threadId, force = true) }
                                }
                            })
                            oldestMessagesButton?.visibility = View.GONE
                        }
                        return@post
                    }
                    val previousContentHeight = messageListContainer?.height ?: 0
                    val previousScrollY = messageScroll?.scrollY ?: 0
                    val wasAtBottom = currentMessages.length() == 0 || (messageScroll?.let { view ->
                        val child = view.getChildAt(0)
                        child != null && view.scrollY + view.height >= child.height - dp(48)
                    } ?: true)
                    currentMessages = mergeMessages(cleanCurrent, converted)
                    // The archive page is additional history, not a replacement for the live tail.
                    // Render the full combined first page so its newest messages are not clipped out.
                    messageRenderWindowSizes[threadId] = maxOf(messageRenderWindowSizes[threadId] ?: messageRenderWindowSize, currentMessages.length())
                    messageRenderStartIndices[threadId] = 0
                    messageMemoryCache[threadId] = JSONArray(currentMessages.toString())
                    renderMessages(currentMessages, scrollToBottom = false)
                    restoreMessageViewportAfterHistoryMerge(
                        threadId, previousContentHeight, previousScrollY, wasAtBottom
                    )
                    val snapshot = JSONArray(currentMessages.toString())
                    val accountId = sessionUserId
                    io.execute {
                        try { MessageCache.save(this, accountId, threadId, snapshot) }
                        catch (_: Exception) { AppDebugLog.record("WARN", "E2EE", "Encrypted history cache save failed") }
                    }
                } catch (parseError: Exception) {
                    AppDebugLog.recordException("WARN", "E2EE", "Encrypted history response could not be parsed", parseError)
                    if (currentMessages.length() == 0) {
                        messageListContainer?.removeAllViews()
                        messageListContainer?.addView(label("Encrypted history couldn't be read. Tap to retry.", 13, muted, false).apply {
                            gravity = Gravity.CENTER
                            setPadding(dp(18), dp(24), dp(18), dp(24))
                            setOnClickListener { maybeLoadE2EEHistory(threadId, force = true) }
                        })
                    }
                }
            }
        }
    }

    private fun showSettings() {
        cacheChatsScreenIfVisible()
        currentScreen = "settings"
        root.animate().cancel()
        root.removeAllViews()
        root.alpha = 0.94f
        root.animate().alpha(1f).setDuration(170).start()
        root.addView(header("Menu", "‹") { showChats() })
        root.addView(runtimeStatus)

        val settingsScroll = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        val settingsContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(16))
        }
        settingsScroll.addView(settingsContent)
        root.addView(settingsScroll, LinearLayout.LayoutParams(-1, 0, 1f))

        settingsContent.addView(label("Account", 18, ink, true).apply { setPadding(dp(18), dp(18), dp(18), dp(6)) })
        settingsContent.addView(label("Facebook ID: $sessionUserId", 14, muted, false).apply {
            setPadding(dp(18), dp(4), dp(18), dp(18))
        })
        settingsContent.addView(label("Session cookies are encrypted with Android Keystore. Passwords are not saved.", 13, muted, false).apply {
            setPadding(dp(18), dp(4), dp(18), dp(18))
        })
        val savedMessagesButton = actionButton("Saved Messages")
        settingsContent.addView(savedMessagesButton, LinearLayout.LayoutParams(-1, dp(46)).apply {
            setMargins(dp(18), dp(0), dp(18), dp(12))
        })
        savedMessagesButton.setOnClickListener { showSavedItems() }
        settingsContent.addView(label("End-to-end encryption", 18, ink, true).apply {
            setPadding(dp(18), dp(10), dp(18), dp(6))
        })
        val e2eeStatus = label(
            if (E2EEBridgeManager.isConnected(sessionUserId)) "Connected to Messenger end-to-end encrypted messaging."
            else E2EEBridgeManager.statusText(),
            12, muted, false
        ).apply { setPadding(dp(18), dp(2), dp(18), dp(8)) }
        settingsContent.addView(e2eeStatus)
        settingsContent.addView(label(
            "Encrypted transport connects automatically after login. Facebook decides which conversations are end-to-end encrypted; OmegA does not locally force encryption onto unencrypted chats.",
            12, muted, false
        ).apply { setPadding(dp(18), 0, dp(18), dp(8)) })
        val restoreHistoryButton = actionButton("Restore old encrypted messages")
        settingsContent.addView(restoreHistoryButton, LinearLayout.LayoutParams(-1, dp(48)).apply {
            setMargins(dp(18), dp(2), dp(18), dp(4))
        })
        restoreHistoryButton.setOnClickListener {
            requestE2EEHistoryRestore(e2eeStatus)
        }
        settingsContent.addView(label(
            "Messenger Secure Storage PIN is entered only on this device. Signal and history-device state are encrypted with Android Keystore. Encrypted media sending is not yet enabled; encrypted conversations never fall back to plaintext.",
            12, muted, false
        ).apply { setPadding(dp(18), dp(2), dp(18), dp(14)) })
        settingsContent.addView(label("Diagnostics", 18, ink, true).apply {
            setPadding(dp(18), dp(10), dp(18), dp(8))
        })
        val logsButton = actionButton("Open Debug Logs")
        settingsContent.addView(logsButton, LinearLayout.LayoutParams(-1, dp(48)).apply {
            setMargins(dp(18), dp(2), dp(18), dp(14))
        })
        logsButton.setOnClickListener { showDebugLogs() }
        settingsContent.addView(label("Storage Access", 18, ink, true).apply {
            setPadding(dp(18), dp(10), dp(18), dp(8))
        })
        allFilesAccessButton = actionButton(if (Environment.isExternalStorageManager()) "All Files Access: Granted" else "Grant All Files Access")
        settingsContent.addView(allFilesAccessButton, LinearLayout.LayoutParams(-1, dp(48)).apply {
            setMargins(dp(18), dp(2), dp(18), dp(4))
        })
        allFilesAccessButton?.setOnClickListener {
            if (Environment.isExternalStorageManager()) {
                toast("All Files Access is already enabled.")
            } else {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
                } catch (_: Exception) {
                    try { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                    catch (error: Exception) { toast("Cannot open storage permission settings: ${safeMessage(error)}") }
                }
            }
        }
        settingsContent.addView(label("Android will ask you to allow this special access in system Settings. App-specific OmegA data works without it; full access is provided only after you enable it.", 12, muted, false).apply {
            setPadding(dp(18), dp(0), dp(18), dp(10))
        })
        settingsContent.addView(label("Background Battery Usage", 18, ink, true).apply {
            setPadding(dp(18), dp(10), dp(18), dp(8))
        })
        val batteryGuideButton = actionButton("Battery Usage · Setup Guide")
        settingsContent.addView(batteryGuideButton, LinearLayout.LayoutParams(-1, dp(48)).apply {
            setMargins(dp(18), dp(2), dp(18), dp(4))
        })
        batteryGuideButton.setOnClickListener { showBatteryUsageGuide() }
        settingsContent.addView(label(
            "Allow unrestricted background battery usage so Android is less likely to pause message sync when OmegA is not on screen.",
            12, muted, false
        ).apply { setPadding(dp(18), 0, dp(18), dp(10)) })

        settingsContent.addView(label("Chat Heads", 18, ink, true).apply {
            setPadding(dp(18), dp(10), dp(18), dp(6))
        })
        val chatHeadPrefs = ExternalPreferences.get(this, "omega_chat_heads")
        val chatHeadRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(4), dp(18), dp(4))
        }
        chatHeadRow.addView(label("Floating Chat Heads", 14, ink, true), LinearLayout.LayoutParams(0, -2, 1f))
        val chatHeadsSwitch = android.widget.Switch(this).apply {
            isChecked = chatHeadPrefs.getBoolean("enabled", false)
            textOn = "ON"
            textOff = "OFF"
            showText = true
            setOnCheckedChangeListener { _, checked ->
                if (!checked) {
                    chatHeadPrefs.edit().putBoolean("enabled", false).putBoolean("permission_pending", false).apply()
                    stopService(Intent(this@MainActivity, ChatHeadService::class.java))
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this@MainActivity)) {
                    chatHeadPrefs.edit().putBoolean("enabled", false).apply()
                    isChecked = false
                    showChatHeadRestrictedSettingsGuide()
                } else {
                    chatHeadPrefs.edit().putBoolean("enabled", true).apply()
                }
            }
        }
        chatHeadRow.addView(chatHeadsSwitch, LinearLayout.LayoutParams(-2, dp(48)))
        settingsContent.addView(chatHeadRow, LinearLayout.LayoutParams(-1, dp(54)))
        settingsContent.addView(label("Off by default. Turn it on and grant Android Display over other apps permission. Long-press a conversation and choose Open Chat Head to show its bubble.", 12, muted, false).apply {
            setPadding(dp(18), 0, dp(18), dp(8))
        })
        settingsContent.addView(label("Appearance", 18, ink, true).apply {
            setPadding(dp(18), dp(10), dp(18), dp(8))
        })
        val themeChoices = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(14), dp(2), dp(14), dp(10))
        }
        listOf("LIGHT" to "Light", "DARK" to "Dark").forEach { (mode, title) ->
            val choice = Button(this).apply {
                text = title
                isAllCaps = false
                setTextColor(Color.WHITE)
                background = rounded(if (themeMode == mode) blue else surface, 22)
                setOnClickListener {
                    applyTheme(mode)
                    showSettings()
                }
            }
            themeChoices.addView(choice, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                setMargins(dp(4), 0, dp(4), 0)
            })
        }
        settingsContent.addView(themeChoices)
        settingsContent.addView(label("App Updates", 18, ink, true).apply {
            setPadding(dp(18), dp(10), dp(18), dp(8))
        })
        val updatePrefs = ExternalPreferences.get(this@MainActivity, "omega_updates")
        val installBeta = updatePrefs.getString("channel", "stable") == "beta"
        val updateButton = actionButton(if (getSavedMessengerDownload() != null) "Downloading" else "Check for Updates")
        updateSettingsButton = updateButton
        settingsContent.addView(updateButton, LinearLayout.LayoutParams(-1, dp(48)).apply {
            setMargins(dp(18), dp(2), dp(18), dp(2))
        })
        updateButton.setOnClickListener {
            if (getSavedMessengerDownload() != null) showSavedMessengerDownload()
            else checkForMessengerUpdate(updateButton)
        }
        val betaOption = android.widget.CheckBox(this).apply {
            text = "Install Beta Version"
            isChecked = installBeta
            textSize = 12f
            setTextColor(ink)
            buttonTintList = android.content.res.ColorStateList.valueOf(blue)
            setPadding(0, 0, 0, 0)
            minHeight = 0
            setOnCheckedChangeListener { _, checked ->
                updatePrefs.edit().putString("channel", if (checked) "beta" else "stable").apply()
                showSettings()
            }
        }
        settingsContent.addView(betaOption, LinearLayout.LayoutParams(-2, dp(34)).apply {
            gravity = Gravity.START
            setMargins(dp(18), 0, dp(18), dp(2))
        })
        if (installBeta) {
            settingsContent.addView(label(
                "Beta is a preview build. The first time you open an installed Beta version, enter the one-time password from Developer Contact.",
                12, muted, false
            ).apply { setPadding(dp(18), 0, dp(18), dp(10)) })
        }
        settingsContent.addView(label("Channel: ${if (installBeta) "Beta" else "Stable"} · Stable is the default update channel.", 12, muted, false).apply {
            setPadding(dp(18), dp(0), dp(18), dp(12))
        })
        settingsContent.addView(label("Facebook", 18, ink, true).apply {
            setPadding(dp(18), dp(8), dp(18), dp(8))
        })
        val facebookSettings = actionButton("Open Facebook Settings")
        settingsContent.addView(facebookSettings, LinearLayout.LayoutParams(-1, dp(48)).apply {
            setMargins(dp(18), dp(2), dp(18), dp(8))
        })
        facebookSettings.setOnClickListener {
            showInAppBrowser("https://www.facebook.com/settings/", "Facebook Settings")
        }
        val logoutButton = actionButton("Log out")
        settingsContent.addView(logoutButton, LinearLayout.LayoutParams(-1, dp(48)).apply {
            setMargins(dp(18), dp(12), dp(18), dp(8))
        })
        logoutButton.setOnClickListener { logout() }

        // Secondary, compact developer contacts stay separate from primary settings.
        val developerContacts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(7), dp(10), dp(8))
            background = rounded(surface, 12)
        }
        developerContacts.addView(label("CONTACT DEVELOPER", 10, muted, true).apply {
            setPadding(dp(3), 0, 0, dp(5))
        })
        val developerContactRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        developerContactRow.addView(contactButton("f", "Facebook", Color.rgb(24, 119, 242),
            "https://www.facebook.com/61561645647195"))
        developerContactRow.addView(contactButton("➤", "Telegram", Color.rgb(34, 158, 217),
            "https://t.me/dark_shades1"))
        developerContacts.addView(developerContactRow, LinearLayout.LayoutParams(-1, dp(36)))
        developerContacts.addView(label("Md SalmaN (NirZon)", 10, muted, false).apply {
            setPadding(dp(3), dp(5), 0, 0)
        })
        settingsContent.addView(developerContacts, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(dp(18), dp(8), dp(18), dp(8))
        })
        root.addView(bottomBar())
    }

    private fun showBatteryUsageGuide() {
        val powerManager = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        val exemptFromDoze = powerManager.isIgnoringBatteryOptimizations(packageName)
        val dialog = android.app.Dialog(this)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(22), dp(22), dp(18))
            background = rounded(surface, 26)
        }
        card.addView(label("OMEGA MESSENGER  ·  BACKGROUND ACCESS", 11, blue, true).apply {
            letterSpacing = 0.05f
        })
        card.addView(label("Keep messages in sync", 22, ink, true).apply {
            setPadding(0, dp(9), 0, dp(7))
        })
        card.addView(label(
            "For reliable background message updates, set OmegA Messenger's battery usage to Unrestricted in Android Settings.",
            13, muted, false
        ).apply { setPadding(0, 0, 0, dp(14)) })

        val steps = listOf(
            "Open App info for OmegA Messenger.",
            "Tap App battery usage (or Battery).",
            "Open Allow background usage.",
            "Select Unrestricted, then return to OmegA Messenger."
        )
        steps.forEachIndexed { index, step ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(11), dp(12), dp(11))
                background = rounded(if (themeMode == "LIGHT") Color.rgb(241, 244, 249) else Color.rgb(39, 43, 53), 14)
            }
            row.addView(label((index + 1).toString().padStart(2, '0'), 12, blue, true), LinearLayout.LayoutParams(dp(30), -2))
            row.addView(label(step, 13, ink, false), LinearLayout.LayoutParams(0, -2, 1f))
            card.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(7) })
        }
        card.addView(label(
            "Device menus can use different wording. If these labels are unavailable, look for Battery optimization or Background usage and choose the least restrictive option.",
            11, muted, false
        ).apply { setPadding(dp(2), dp(5), dp(2), dp(8)) })
        card.addView(label(
            "Android Doze exemption: ${if (exemptFromDoze) "Allowed" else "Not granted"}. This is separate from the Unrestricted setting; confirm App battery usage in Settings.",
            11, muted, false
        ).apply { setPadding(dp(2), 0, dp(2), dp(10)) })

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val later = TextView(this).apply {
            text = "Not now"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(muted)
            gravity = Gravity.CENTER
            minHeight = dp(46)
            setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener { dialog.dismiss() }
        }
        val openSettings = actionButton("Open App Settings").apply {
            setOnClickListener {
                dialog.dismiss()
                try {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                } catch (error: Exception) {
                    toast("Could not open App info: ${safeMessage(error)}")
                }
            }
        }
        actions.addView(later, LinearLayout.LayoutParams(0, dp(48), 0.85f))
        actions.addView(openSettings, LinearLayout.LayoutParams(0, dp(48), 1.4f))
        card.addView(actions)
        dialog.setContentView(card)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setDimAmount(0.62f)
            addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        dialog.show()
        dialog.window?.setLayout((resources.displayMetrics.widthPixels - dp(40)).coerceAtMost(dp(420)), -2)
    }

    private fun checkForMessengerUpdate(button: Button) {
        val channel = ExternalPreferences.get(this@MainActivity, "omega_updates")
            .getString("channel", "stable")?.lowercase(java.util.Locale.ROOT)
            ?.takeIf { it == "beta" } ?: "stable"
        AppDebugLog.record("INFO", "UPDATES", "Manual $channel update check started")
        button.isEnabled = false
        button.text = "Checking…"
        io.execute {
            try {
                val release = MessengerUpdates.latest(channel)
                val packageInfo = packageManager.getPackageInfo(packageName, 0)
                val installed = if (Build.VERSION.SDK_INT >= 28) packageInfo.longVersionCode
                    else {
                        @Suppress("DEPRECATION")
                        packageInfo.versionCode.toLong()
                    }
                val installedName = packageInfo.versionName.orEmpty()
                handler.post {
                    button.isEnabled = true
                    refreshUpdateSettingsButton()
                    if (release.versionCode <= installed && release.versionName == installedName) {
                        AppDebugLog.record("INFO", "UPDATES", "Manual $channel check: installed release matches selected channel (version=$installedName, code=$installed)")
                        toast("You're using the latest ${channel} version.")
                    } else if (release.versionCode <= installed) {
                        AppDebugLog.record("WARN", "UPDATES", "Manual $channel channel switch unavailable: target=${release.versionName} code=${release.versionCode}, installed=$installedName code=$installed")
                        dialogBuilder().setTitle("Newer ${channel.replaceFirstChar { it.uppercase() }} release required")
                            .setMessage(
                                "The latest ${channel} release (${release.versionName}) is older than the installed package ($installedName). Android blocks installing an older version over a newer one. Once a newer ${channel} build is published, you can switch channels here without uninstalling or losing app data."
                            )
                            .setPositiveButton("OK", null)
                            .show()
                    } else {
                        AppDebugLog.record("INFO", "UPDATES", "Manual $channel check found version ${release.versionName}")
                        showMessengerUpdateDialog(release, channel)
                    }
                }
            } catch (error: Exception) {
                AppDebugLog.record("ERROR", "UPDATES", "Manual $channel check failed: ${safeMessage(error)}")
                handler.post {
                    button.isEnabled = true
                    refreshUpdateSettingsButton()
                    toast("Update check temporarily unavailable. Try again later.")
                }
            }
        }
    }

    private fun showMessengerUpdateDialog(release: MessengerRelease, channel: String) {
        val cleanNotes = release.notes
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .filterNot { it.startsWith("OOMEGA_VERSION_CODE:", true) }
            .filterNot { it.startsWith("Automated OmegA Messenger", true) }
            .filterNot { it.equals("Stable", true) || it.equals("Beta", true) }
            .joinToString("\n")
            .ifBlank { "This update includes the latest improvements and fixes." }

        val dialog = android.app.Dialog(this)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(20), dp(22), dp(18))
            background = rounded(surface, 24)
        }
        val topLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val brand = label("OmegA messenger", 17, ink, true)
        topLine.addView(brand, LinearLayout.LayoutParams(0, -2, 1f))
        val channelBadge = TextView(this).apply {
            text = channel.uppercase(java.util.Locale.ROOT)
            textSize = 10f
            letterSpacing = 0.08f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = rounded(if (channel.equals("beta", true)) Color.rgb(122, 92, 220) else Color.rgb(35, 160, 105), 18)
        }
        topLine.addView(channelBadge)
        card.addView(topLine)

        card.addView(label("A new update is ready", 23, ink, true).apply {
            setPadding(0, dp(18), 0, dp(4))
        })
        card.addView(label("Version ${release.versionName}", 14, blue, true))
        card.addView(label(
            if (channel.equals("beta", true))
                "A newer Beta version is available. Beta installation requires a one-time password the first time you open the app. If you don't know it, contact the developer."
            else "A newer Stable version of OmegA messenger is available. Update to get the latest improvements.",
            13, muted, false
        ).apply { setPadding(0, dp(8), 0, dp(18)) })

        val notesPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = rounded(page, 16)
        }
        notesPanel.addView(label("WHAT'S NEW", 10, muted, true))
        val noteTagStyles = mapOf(
            "FEATURE" to (Color.rgb(39, 145, 116) to "FEATURE"),
            "FIX" to (Color.rgb(210, 92, 83) to "FIX"),
            "IMPROVEMENT" to (Color.rgb(65, 125, 205) to "IMPROVEMENT"),
            "UI" to (Color.rgb(135, 100, 205) to "UI"),
            "SECURITY" to (Color.rgb(190, 125, 45) to "SECURITY"),
            "PERFORMANCE" to (Color.rgb(35, 145, 155) to "PERFORMANCE"),
            "IMPORTANT" to (Color.rgb(205, 105, 45) to "IMPORTANT"),
            "NOTE" to (Color.rgb(105, 120, 140) to "NOTE"),
            "DEBUG" to (Color.rgb(105, 120, 140) to "DEBUG")
        )
        // Parse tags by locating the closing bracket instead of relying on a
        // whole-line regex. This also tolerates CRLF, BOMs and leading whitespace
        // in release bodies returned by GitHub.
        val noteRows = cleanNotes
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .lineSequence()
            .map { it.trim().removePrefix("\uFEFF").trim() }
            .filter { it.isNotBlank() }
            .take(12)
        noteRows.forEach { line ->
            val closingBracket = if (line.startsWith("[")) line.indexOf(']') else -1
            val validTag = closingBracket in 2..24
            val tag = if (validTag) line.substring(1, closingBracket).trim()
                .uppercase(java.util.Locale.ROOT) else null
            val message = if (validTag) line.substring(closingBracket + 1).trim() else line
            val style = tag?.let { noteTagStyles[it] }
            if (style != null && message.isNotBlank()) {
                val noteRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.TOP
                    setPadding(0, dp(7), 0, dp(3))
                }
                val tagView = TextView(this).apply {
                    text = style.second
                    textSize = 9f
                    letterSpacing = 0.035f
                    typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(5), dp(8), dp(5))
                    background = rounded(style.first, 9)
                }
                noteRow.addView(tagView, LinearLayout.LayoutParams(-2, -2).apply {
                    setMargins(0, dp(1), dp(9), 0)
                })
                noteRow.addView(label(message, 13, ink, false), LinearLayout.LayoutParams(0, -2, 1f))
                notesPanel.addView(noteRow)
            } else {
                notesPanel.addView(label(line, 13, ink, false).apply {
                    setPadding(0, dp(7), 0, dp(3))
                })
            }
        }
        // Keep release notes in a compact, independently scrollable area so
        // long changelogs can never push the update actions off-screen.
        val notesScroll = android.widget.ScrollView(this).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = true
            overScrollMode = android.view.View.OVER_SCROLL_IF_CONTENT_SCROLLS
            clipToPadding = false
            addView(notesPanel, android.widget.FrameLayout.LayoutParams(-1, -2))
        }
        card.addView(notesScroll, LinearLayout.LayoutParams(-1, dp(176)))

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(18), 0, 0)
        }
        val later = TextView(this).apply {
            text = "Later"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(muted)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            background = rounded(page, 18)
            isClickable = true
            isFocusable = true
            setPadding(dp(18), dp(13), dp(18), dp(13))
            setOnClickListener { dialog.dismiss() }
        }
        actions.addView(later, LinearLayout.LayoutParams(0, dp(48), 1f).apply { setMargins(0, 0, dp(9), 0) })
        val download = TextView(this).apply {
            text = "Download update  ↓"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            background = rounded(blue, 18)
            isClickable = true
            isFocusable = true
            setPadding(dp(15), dp(13), dp(15), dp(13))
            setOnClickListener {
                dialog.dismiss()
                downloadMessengerUpdate(release)
            }
        }
        actions.addView(download, LinearLayout.LayoutParams(0, dp(48), 1f))
        card.addView(actions)

        dialog.setContentView(card)
        dialog.setCancelable(true)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setLayout((resources.displayMetrics.widthPixels - dp(36)).coerceAtLeast(dp(280)), -2)
    }

    private fun clearPendingMessengerDownload() {
        PrivateUpdateDownloader.clear(this)
        ExternalPreferences.get(this@MainActivity, "omega_updates").edit()
            .remove("pending_download_id").remove("pending_download_version")
            .remove("pending_download_channel").remove("pending_download_url")
            .remove("pending_download_retry_count").remove("install_download_id")
            .remove("install_pending").apply()
    }

    private fun getSavedMessengerDownload(): Pair<MessengerRelease, Long>? {
        val release = PrivateUpdateDownloader.savedRelease(this) ?: return null
        return if (PrivateUpdateDownloader.hasPending(this)) release to 0L else null
    }

    private fun showSavedMessengerDownload() {
        val saved = getSavedMessengerDownload()
        if (saved == null) {
            refreshUpdateSettingsButton()
            toast("No active update download.")
            return
        }
        showMessengerDownloadProgress(saved.first, 0L)
    }

    private fun refreshUpdateSettingsButton() {
        updateSettingsButton?.let { button ->
            button.text = when {
                PrivateUpdateDownloader.completedFile(this) != null -> "Install Update"
                getSavedMessengerDownload() != null -> "Downloading"
                else -> "Check for Updates"
            }
        }
    }

    private fun downloadMessengerUpdate(release: MessengerRelease) {
        try {
            PrivateUpdateDownloader.prepare(this, release)
            ExternalPreferences.get(this@MainActivity, "omega_updates").edit()
                .putString("pending_download_version", release.versionName)
                .putString("pending_download_channel", release.channel)
                .putString("pending_download_url", release.apkUrl).apply()
            refreshUpdateSettingsButton()
            showMessengerDownloadProgress(release, 0L)
        } catch (error: Exception) {
            toast("Could not prepare private update download: " + safeMessage(error))
        }
    }

    private fun showMessengerDownloadProgress(release: MessengerRelease, @Suppress("UNUSED_PARAMETER") downloadId: Long) {
        val dialog = android.app.Dialog(this)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(22), dp(22), dp(18))
            background = rounded(surface, 24)
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(circle("↓", if (themeMode == "LIGHT") Color.rgb(224, 239, 255) else Color.rgb(42, 67, 96), 48, 27).apply {
            setTextColor(if (themeMode == "LIGHT") Color.rgb(35, 105, 180) else Color.rgb(220, 235, 255))
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        val heading = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(13), 0, 0, 0)
            addView(label("Downloading OmegA Messenger", 16, ink, true))
            addView(label("Version ${release.versionName} · ${release.channel.uppercase()}", 12, muted, false).apply { setPadding(0, dp(4), 0, 0) })
        }
        top.addView(heading, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(top)
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 10000
            progress = 0
            if (Build.VERSION.SDK_INT >= 21) {
                progressTintList = android.content.res.ColorStateList.valueOf(blue)
                progressBackgroundTintList = android.content.res.ColorStateList.valueOf(separator)
            }
        }
        card.addView(progress, LinearLayout.LayoutParams(-1, dp(6)).apply { topMargin = dp(24); bottomMargin = dp(12) })
        val detail = label("Preparing secure in-app download…", 12, muted, false)
        card.addView(detail)
        card.addView(label("Saved temporarily in private app storage. SHA-256 is checked before Android Installer opens.", 12, muted, false).apply {
            setPadding(0, dp(12), 0, dp(18))
        })
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val hide = actionButton("Hide").apply {
            setTextColor(ink)
            background = selectableBackground(rounded(separator, 22), 22)
            setOnClickListener { dialog.dismiss() }
        }
        val cancelDownload = actionButton("Cancel download").apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            background = rounded(Color.rgb(190, 55, 55), 22)
            setOnClickListener {
                dialogBuilder().setTitle("Cancel download?")
                    .setMessage("The private update transfer will stop and its temporary APK files will be removed.")
                    .setNegativeButton("Keep downloading", null)
                    .setPositiveButton("Cancel download") { _, _ ->
                        PrivateUpdateDownloader.cancel()
                        dialog.dismiss()
                        handler.postDelayed({
                            clearPendingMessengerDownload()
                            refreshUpdateSettingsButton()
                            toast("Update download cancelled.")
                        }, 700)
                    }.show()
            }
        }
        actions.addView(hide, LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(6) })
        actions.addView(cancelDownload, LinearLayout.LayoutParams(0, dp(44), 1.35f).apply { leftMargin = dp(6) })
        card.addView(actions)
        dialog.setContentView(card)
        dialog.setCancelable(false)
        dialog.setOnDismissListener { refreshUpdateSettingsButton() }
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setLayout(minOf(resources.displayMetrics.widthPixels - dp(40), dp(420)), -2)

        PrivateUpdateDownloader.start(this, release) { downloaded, total, state, error ->
            handler.post {
                if (!dialog.isShowing || isFinishing) return@post
                when (state) {
                    "downloading" -> {
                        if (total > 0L) {
                            progress.progress = ((downloaded * 10000L) / total).toInt().coerceIn(0, 10000)
                            detail.text = "${formatUpdateBytes(downloaded)} of ${formatUpdateBytes(total)} · ${(downloaded * 100L / total).toInt().coerceIn(0, 100)}%"
                        } else detail.text = "${formatUpdateBytes(downloaded)} downloaded"
                    }
                    "retrying" -> detail.text = error ?: "Connection interrupted; retrying…"
                    "complete" -> {
                        progress.progress = 10000
                        detail.text = "SHA-256 verified · opening Android Installer…"
                        dialog.dismiss()
                        refreshUpdateSettingsButton()
                        val file = PrivateUpdateDownloader.completedFile(this)
                        if (file != null) installDownloadedMessengerUpdate(file) else toast("Verified update APK is missing.")
                    }
                    "cancelled" -> {
                        detail.text = "Download cancelled."
                        dialog.dismiss()
                        refreshUpdateSettingsButton()
                    }
                    "error" -> {
                        detail.text = error ?: "Update download failed."
                        cancelDownload.text = "Close"
                        cancelDownload.setOnClickListener { dialog.dismiss() }
                        toast(error ?: "Update download failed.")
                    }
                }
            }
        }
    }

    private fun formatUpdateBytes(bytes: Long): String {
        if (bytes < 1024L) return "${bytes} B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(java.util.Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(java.util.Locale.US, "%.2f MB", mb)
        return String.format(java.util.Locale.US, "%.2f GB", mb / 1024.0)
    }

    private fun installDownloadedMessengerUpdate(apkFile: java.io.File) {
        if (!apkFile.isFile || apkFile.length() <= 0L) {
            toast("Downloaded APK could not be opened.")
            return
        }
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            ExternalPreferences.get(this@MainActivity, "omega_updates").edit().putBoolean("install_pending", true).apply()
            toast("Allow OmegA Messenger to install updates, then return to the app.")
            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            return
        }
        try {
            val apkUri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", apkFile)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(installIntent)
        } catch (error: Exception) {
            toast("Could not open Android installer: ${safeMessage(error)}")
        }
    }

    override fun onResume() {
        super.onResume()
        val chatPrefs = ExternalPreferences.get(this, "omega_chat_heads")
        if (chatPrefs.getInt("permission_guide_stage", 0) == 1) {
            handler.post { if (!isFinishing) showChatHeadRestrictedSettingsGuide() }
        }
        if (chatPrefs.getBoolean("permission_pending", false)) {
            val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
            chatPrefs.edit().putBoolean("permission_pending", false).putBoolean("enabled", granted).apply()
            val id = chatPrefs.getString("pending_thread_id", "").orEmpty()
            val name = chatPrefs.getString("pending_thread_name", "").orEmpty()
            val avatar = chatPrefs.getString("pending_thread_avatar", "").orEmpty()
            chatPrefs.edit().remove("pending_thread_id").remove("pending_thread_name").remove("pending_thread_avatar").apply()
            if (granted && id.isNotBlank()) startChatHead(id, name, avatar)
            if (currentScreen == "settings") showSettings()
            toast(if (granted) "Chat Heads enabled." else "Display over other apps permission was not granted.")
        }
        val prefs = ExternalPreferences.get(this@MainActivity, "omega_updates")
        val installPending = prefs.getBoolean("install_pending", false)
        if (installPending && (Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls())) {
            prefs.edit().remove("install_pending").apply()
            handler.post { PrivateUpdateDownloader.completedFile(this)?.let { installDownloadedMessengerUpdate(it) } }
        }
        allFilesAccessButton?.text = if (Environment.isExternalStorageManager()) "All Files Access: Granted" else "Grant All Files Access"
    }

    private fun dialogBuilder(): android.app.AlertDialog.Builder {
        val style = if (themeMode == "LIGHT") R.style.OmegaDialogLight else R.style.OmegaDialogDark
        return android.app.AlertDialog.Builder(android.view.ContextThemeWrapper(this, style))
    }

    private fun showDebugLogs() {
        currentScreen = "debug-logs"
        root.animate().cancel()
        root.removeAllViews()
        root.alpha = 0.94f
        root.animate().alpha(1f).setDuration(170).start()
        root.addView(header("Debug Logs", "‹") { showSettings() })
        root.addView(label("Private on-device diagnostics. Credentials and request payloads are not intentionally recorded.", 12, muted, false).apply {
            setPadding(dp(18), dp(2), dp(18), dp(10))
        })
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(4), dp(12), dp(8))
        }
        fun smallAction(title: String, action: () -> Unit): Button {
            val button = actionButton(title)
            button.textSize = 12f
            button.setOnClickListener { action() }
            actions.addView(button, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                setMargins(dp(4), 0, dp(4), 0)
            })
            return button
        }
        val logText = label("", 11, ink, false).apply {
            typeface = Typeface.MONOSPACE
            setPadding(dp(12), dp(10), dp(12), dp(16))
        }
        installSelectableTextActions(logText)
        val scroll = ScrollView(this)
        scroll.addView(logText)
        fun refresh() {
            val content = AppDebugLog.read(this)
            logText.text = if (content.isBlank()) "No diagnostic entries yet. Reproduce the issue, then refresh." else content
            // Always open and refresh at the newest entries, not the oldest lines at the top.
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
        smallAction("Refresh") { refresh() }
        smallAction("Copy") {
            val content = AppDebugLog.read(this)
            if (content.isBlank()) toast("No logs to copy.")
            else {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("OmegA Debug Logs", content))
                toast("Logs copied")
            }
        }
        smallAction("Share") {
            val content = AppDebugLog.read(this)
            if (content.isBlank()) toast("No logs to share.")
            else {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "OmegA Messenger Debug Logs")
                    putExtra(Intent.EXTRA_TEXT, content)
                }
                startActivity(Intent.createChooser(intent, "Share diagnostic logs"))
            }
        }
        val clearButton = actionButton("Clear Logs")
        clearButton.textSize = 12f
        clearButton.setOnClickListener {
            dialogBuilder()
                .setTitle("Clear diagnostic logs?")
                .setMessage("This only clears the local debug log. It does not delete messages or account data.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear") { _, _ ->
                    AppDebugLog.clear(this)
                    refresh()
                    toast("Diagnostic logs cleared")
                }.show()
        }
        actions.addView(clearButton, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
            setMargins(dp(4), 0, dp(4), 0)
        })
        root.addView(actions)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        refresh()
    }

    private fun contactButton(mark: String, title: String, brandColor: Int, url: String, openInApp: Boolean = false): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(4), 0, dp(4), 0)
            background = selectableBackground(rounded(surface, 9), 9)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                copyContactLink(title, url)
                toast("$title link copied")
                when {
                    openInApp -> {
                        val id = Uri.parse(url).lastPathSegment.orEmpty()
                        if (id.isNotBlank()) openConversation(id, title, newConversation = findThread(id) == null) else showInAppBrowser(url, title)
                    }
                    title.equals("Facebook", true) -> openFacebookProfile(Uri.parse(url).lastPathSegment.orEmpty())
                    else -> openExternalInChrome(url)
                }
            }
        }
        val logo = TextView(this).apply {
            text = mark
            textSize = if (mark == "f") 15f else 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(brandColor)
            }
            includeFontPadding = false
            contentDescription = "$title logo"
        }
        row.addView(logo, LinearLayout.LayoutParams(dp(21), dp(21)))
        row.addView(label(title, 10, ink, true).apply {
            setPadding(dp(4), 0, 0, 0)
        }, LinearLayout.LayoutParams(-2, -2))
        row.layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f).apply {
            setMargins(dp(2), 0, dp(2), 0)
        }
        return row
    }

    private fun avatarView(url: String, name: String, size: Int): FrameLayout {
        val frame = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
            }
            clipToOutline = true
        }
        frame.addView(circle(name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?", blue, size, 19),
            FrameLayout.LayoutParams(-1, -1))
        if (url.startsWith("http")) {
            val image = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
            }
            frame.addView(image, FrameLayout.LayoutParams(-1, -1))
            loadImage(url, image)
        }
        return frame
    }

    private fun loadImage(url: String, view: ImageView) {
        view.tag = url
        avatarCache.get(url)?.let { cached ->
            view.setImageBitmap(cached)
            return
        }

        // A conversation can show the same sender/avatar many times. Join an existing
        // request instead of opening a parallel network connection for every bubble.
        val startRequest = synchronized(imageRequestLock) {
            val waiting = pendingImageViews[url]
            if (waiting != null) {
                waiting.add(WeakReference(view))
                false
            } else {
                pendingImageViews[url] = mutableListOf(WeakReference(view))
                true
            }
        }
        if (!startRequest) return

        imageIo.execute {
            var bitmap: Bitmap? = null
            try {
                bitmap = MediaCache.load(this, url) ?: MediaCache.fetch(this, url)
                if (bitmap != null) avatarCache.put(url, bitmap)
            } catch (error: Exception) {
                android.util.Log.w("OmegAMedia", "Image load failed", error)
            }

            val targets = synchronized(imageRequestLock) {
                pendingImageViews.remove(url).orEmpty().mapNotNull { it.get() }
            }
            val loaded = bitmap
            if (loaded != null && targets.isNotEmpty()) {
                handler.post {
                    targets.forEach { target ->
                        if (target.tag == url) target.setImageBitmap(loaded)
                    }
                }
            }
        }
    }

    private fun participantAvatar(participants: JSONArray): String {
        for (i in 0 until participants.length()) {
            val p = participants.optJSONObject(i) ?: continue
            val id = participantId(p)
            if (id == sessionUserId) continue
            val url = listOf("profilePicture", "thumbSrc", "profileUrl", "avatarUrl", "imageSrc", "photoUrl")
                .asSequence()
                .map { p.optString(it).trim() }
                .firstOrNull { it.startsWith("https://", true) || it.startsWith("http://", true) }
            if (!url.isNullOrBlank()) return url
        }
        return ""
    }

    private fun openMedia(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        catch (_: Exception) { toast("Cannot open this attachment.") }
    }

    private fun messageTimestampMillis(message: JSONObject): Long? {
        // Prefer explicit millisecond/precise fields when both a coarse timestamp
        // and a precise timestamp are present in the same Messenger payload.
        val keys = listOf(
            "timestampMs", "timestamp_ms", "timestampInMs", "timestamp_in_ms",
            "timestampPrecise", "timestamp_precise", "timestamp", "sentAt", "sent_at",
            "createdAt", "created_at", "created_time", "messageTimestamp"
        )
        for (key in keys) {
            val parsed = parseTimestampMillis(message.optString(key))
            if (parsed != null && parsed > 0L) return parsed
        }
        val metadata = message.optJSONObject("messageMetadata") ?: message.optJSONObject("message_metadata")
        if (metadata != null) {
            for (key in keys) {
                val parsed = parseTimestampMillis(metadata.optString(key))
                if (parsed != null && parsed > 0L) return parsed
            }
        }
        return null
    }

    private fun formatTimestamp(message: JSONObject): String =
        messageTimestampMillis(message)?.let { formatTimestampMillis(it) }.orEmpty()

    private fun parseTimestampMillis(raw: String): Long? {
        val value = raw.trim()
        if (value.isBlank() || value == "null") return null
        (value.toLongOrNull() ?: value.toDoubleOrNull()?.toLong())?.let { numeric ->
            if (numeric <= 0L) return null
            return if (numeric < 1_000_000_000_000L) numeric * 1000L else numeric
        }
        return try {
            java.time.Instant.parse(value).toEpochMilli()
        } catch (_: Exception) {
            try { java.time.OffsetDateTime.parse(value).toInstant().toEpochMilli() }
            catch (_: Exception) {
                try { java.time.LocalDateTime.parse(value)
                    .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli() }
                catch (_: Exception) { null }
            }
        }
    }

    private fun formatTimestamp(raw: String): String {
        val millis = parseTimestampMillis(raw) ?: return ""
        return formatTimestampMillis(millis)
    }

    private fun formatTimestampMillis(millis: Long): String = try {
        java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault())
            .format(java.util.Date(millis))
    } catch (_: Exception) { "" }

    private fun formatMessageDayDivider(timestampMillis: Long): String {
        val zone = java.time.ZoneId.systemDefault()
        val messageDate = java.time.Instant.ofEpochMilli(timestampMillis).atZone(zone).toLocalDate()
        val today = java.time.LocalDate.now(zone)
        val daysAgo = java.time.temporal.ChronoUnit.DAYS.between(messageDate, today)
        return when (daysAgo) {
            0L -> "Today"
            1L -> "Yesterday"
            in 2L..6L -> messageDate.dayOfWeek.getDisplayName(
                java.time.format.TextStyle.FULL, java.util.Locale.getDefault()
            )
            else -> java.text.SimpleDateFormat("MMMM d, yyyy", java.util.Locale.getDefault())
                .format(java.util.Date(timestampMillis))
        }
    }

    private fun formatConversationTimestamp(raw: String): String {
        if (raw.isBlank() || raw == "null") return ""
        formatTimestamp(raw).takeIf { it.isNotBlank() }?.let { return it }
        return try {
            val parsed = java.time.Instant.parse(raw).toEpochMilli()
            val date = java.util.Date(parsed)
            val now = java.util.Calendar.getInstance()
            val then = java.util.Calendar.getInstance().apply { time = date }
            val sameDay = now.get(java.util.Calendar.YEAR) == then.get(java.util.Calendar.YEAR) &&
                now.get(java.util.Calendar.DAY_OF_YEAR) == then.get(java.util.Calendar.DAY_OF_YEAR)
            if (sameDay) java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault()).format(date)
            else java.text.SimpleDateFormat("MMM d", java.util.Locale.getDefault()).format(date)
        } catch (_: Exception) { "" }
    }

    private fun selectableBackground(
        content: android.graphics.drawable.Drawable? = null,
        radius: Int = 14
    ): android.graphics.drawable.Drawable {
        // Explicit theme-aware ripple remains visible on both light and dark custom surfaces.
        val rippleColor = if (themeMode == "LIGHT") Color.argb(42, 25, 42, 66)
            else Color.argb(58, 255, 255, 255)
        return android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(rippleColor),
            content,
            rounded(Color.WHITE, radius)
        )
    }
    private fun premiumIconButton(symbol: String, description: String, size: Int, filled: Boolean): TextView =
        TextView(this).apply {
            val light = themeMode == "LIGHT"
            text = symbol
            textSize = if (symbol == "+") 26f else 21f
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            contentDescription = description
            isClickable = true
            isFocusable = true
            setTextColor(
                if (filled) Color.WHITE
                else if (light) Color.rgb(57, 105, 166) else Color.rgb(222, 226, 232)
            )
            val base = if (filled) GradientDrawable(GradientDrawable.Orientation.TL_BR,
                if (light) intArrayOf(Color.rgb(65, 145, 245), Color.rgb(27, 101, 207))
                else intArrayOf(Color.rgb(62, 66, 73), Color.rgb(31, 34, 39))).apply {
                    shape = GradientDrawable.OVAL
                    setStroke(dp(1), if (light) Color.rgb(115, 174, 250) else Color.rgb(91, 96, 105))
                }
            else GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (light) Color.rgb(241, 246, 253) else Color.rgb(39, 42, 48))
                setStroke(dp(1), if (light) Color.rgb(218, 229, 245) else Color.rgb(67, 72, 81))
            }
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(
                    if (light) Color.argb(55, 40, 105, 190) else Color.argb(75, 255, 255, 255)
                ),
                base,
                GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
            )
            elevation = dp(if (filled) 3 else 1).toFloat()
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
        }

    private fun premiumActionButton(symbol: String): Button = Button(this).apply {
        val light = themeMode == "LIGHT"
        text = symbol
        textSize = 20f
        isAllCaps = false
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(
                if (light) Color.argb(55, 40, 105, 190) else Color.argb(75, 255, 255, 255)
            ),
            GradientDrawable(GradientDrawable.Orientation.TL_BR,
                if (light) intArrayOf(Color.rgb(65, 145, 245), Color.rgb(27, 101, 207))
                else intArrayOf(Color.rgb(62, 66, 73), Color.rgb(31, 34, 39))).apply {
                shape = GradientDrawable.OVAL
                setStroke(dp(1), if (light) Color.rgb(115, 174, 250) else Color.rgb(91, 96, 105))
            },
            GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
        )
        minWidth = dp(48)
        minimumWidth = dp(48)
        minHeight = dp(48)
        minimumHeight = dp(48)
        elevation = dp(3).toFloat()
        stateListAnimator = null
        contentDescription = "Send message"
    }

    private fun actionButton(text: String): Button = Button(this).apply {
        val light = themeMode == "LIGHT"
        val isNavControl = text in setOf("‹", "↑", "↓")
        this.text = text
        textSize = if (isNavControl) 23f else 14f
        isAllCaps = false
        includeFontPadding = false
        gravity = Gravity.CENTER
        minHeight = dp(if (isNavControl) 42 else 44)
        minimumHeight = minHeight
        minWidth = dp(if (isNavControl) 42 else 64)
        minimumWidth = minWidth
        setPadding(dp(if (isNavControl) 8 else 16), 0, dp(if (isNavControl) 8 else 16), 0)
        val fill = when {
            light && isNavControl -> intArrayOf(Color.rgb(57, 132, 231), Color.rgb(35, 105, 207))
            !light && isNavControl -> intArrayOf(Color.rgb(49, 53, 60), Color.rgb(34, 37, 43))
            light -> intArrayOf(Color.rgb(232, 241, 253), Color.rgb(220, 234, 252))
            else -> intArrayOf(Color.rgb(39, 43, 50), Color.rgb(31, 35, 41))
        }
        val foreground = if (light && isNavControl) Color.WHITE
            else if (light) Color.rgb(39, 101, 183)
            else Color.rgb(231, 234, 239)
        setTextColor(foreground)
        val shape = GradientDrawable(GradientDrawable.Orientation.TL_BR, fill).apply {
            cornerRadius = dp(if (isNavControl) 21 else 15).toFloat()
            setStroke(dp(1), if (light) Color.rgb(197, 216, 242) else Color.rgb(65, 71, 81))
        }
        background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(
                if (light) Color.argb(48, 35, 105, 190) else Color.argb(58, 255, 255, 255)
            ),
            shape,
            GradientDrawable().apply {
                cornerRadius = dp(if (isNavControl) 21 else 15).toFloat()
                setColor(Color.WHITE)
            }
        )
        elevation = dp(if (isNavControl) 2 else 1).toFloat()
        stateListAnimator = null
    }

    private fun circle(text: String, color: Int, size: Int, textSize: Int): TextView =
        TextView(this).apply {
            this.text = text
            this.textSize = textSize.toFloat()
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
            }
            layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
        }

    private fun label(value: String, size: Int, color: Int, bold: Boolean): TextView =
        TextView(this).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun safeMessage(error: Throwable): String =
        (error.message ?: "Unexpected error").replace(Regex("[\\r\\n]+"), " ").replace(Regex("(?i)FCA"), "messaging service").take(300)

    private fun toast(message: String) {
        if (message.contains(Regex("(?i)(failed|could not|unable|error|unavailable|expired|denied)"))) {
            AppDebugLog.record("ERROR", "UI", "User-visible error: " + message)
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val REQUEST_ATTACHMENT = 7201
        private const val REQUEST_NOTIFICATIONS = 7202
        private const val NOTIFICATION_CHANNEL = "omega_messenger_messages"
    }
}
