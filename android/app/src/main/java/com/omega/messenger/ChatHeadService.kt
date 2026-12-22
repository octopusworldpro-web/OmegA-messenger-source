package com.omega.messenger

import android.app.Service
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.util.concurrent.Executors

class ChatHeadService : Service() {
    private data class Head(
        val id: String,
        var name: String,
        var avatar: String,
        val frame: FrameLayout,
        val params: WindowManager.LayoutParams,
        val fallback: TextView,
        var image: ImageView?
    )

    private var wm: WindowManager? = null
    private val heads = linkedMapOf<String, Head>()
    private var closeTarget: TextView? = null
    private var closeTargetParams: WindowManager.LayoutParams? = null
    private val main = Handler(Looper.getMainLooper())
    private val imageIo = Executors.newFixedThreadPool(2)
    private var dragging = false
    private var expandedOverlay: ChatHeadOverlay? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        restoreHeads()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { expandedOverlay?.shutdown(); expandedOverlay = null; removeAllHeads(); stopSelf(); return START_NOT_STICKY }
            ACTION_REMOVE -> {
                val id = intent.getStringExtra(EXTRA_THREAD_ID).orEmpty()
                if (expandedOverlay?.isShowingThread(id) == true) expandedOverlay?.dismiss()
                removeHead(id)
                if (heads.isEmpty()) stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SHOW -> {
                val id = intent.getStringExtra(EXTRA_THREAD_ID).orEmpty()
                val name = intent.getStringExtra(EXTRA_THREAD_NAME).orEmpty()
                val avatar = intent.getStringExtra(EXTRA_AVATAR_URL).orEmpty()
                if (id.isBlank() || !ExternalPreferences.get(this, "omega_chat_heads").getBoolean("enabled", false)) {
                    stopSelf(); return START_NOT_STICKY
                }
                if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
                    stopSelf(); return START_NOT_STICKY
                }
                showBubble(id, name, avatar)
            }
        }
        return if (heads.isNotEmpty()) START_STICKY else START_NOT_STICKY
    }

    private fun showBubble(
        id: String,
        name: String,
        avatar: String,
        savedX: Int? = null,
        savedY: Int? = null,
        savedGravity: Int? = null
    ) {
        heads[id]?.let {
            it.name = name.ifBlank { it.name }
            it.avatar = avatar.ifBlank { it.avatar }
            it.frame.contentDescription = "Chat Head: ${it.name}"
            updateBubbleAppearance(it)
            if (expandedOverlay?.isShowingThread(id) == true) expandedOverlay?.show(id, it.name, it.avatar)
            persistHeads()
            return
        }
        val screenHeight = resources.displayMetrics.heightPixels
        val slotsPerEdge = ((screenHeight - dp(250)) / dp(68)).coerceAtLeast(1)
        var slot = 0
        var candidateGravity = Gravity.TOP or Gravity.RIGHT
        var candidateX = dp(12)
        var candidateY = dp(150)
        while (slot < 100) {
            val column = slot / slotsPerEdge
            val row = slot % slotsPerEdge
            val onLeft = column % 2 == 1
            candidateGravity = Gravity.TOP or if (onLeft) Gravity.LEFT else Gravity.RIGHT
            candidateX = dp(12) + (column / 2) * dp(66)
            candidateY = (dp(150) + row * dp(68)).coerceAtMost((screenHeight - dp(150)).coerceAtLeast(dp(72)))
            val occupied = heads.values.any { other ->
                other.params.gravity == candidateGravity &&
                    kotlin.math.abs(other.params.x - candidateX) < dp(48) &&
                    kotlin.math.abs(other.params.y - candidateY) < dp(48)
            }
            if (!occupied) break
            slot++
        }
        val params = WindowManager.LayoutParams(
            dp(58), dp(58), overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = savedGravity ?: candidateGravity
            x = (savedX ?: candidateX).coerceIn(dp(8), (resources.displayMetrics.widthPixels - dp(66)).coerceAtLeast(dp(8)))
            y = (savedY ?: candidateY).coerceIn(dp(72), (screenHeight - dp(150)).coerceAtLeast(dp(72)))
        }
        val frame = FrameLayout(this).apply {
            contentDescription = "Chat Head: $name"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(0, 132, 255))
                setStroke(dp(2), Color.WHITE)
            }
            elevation = dp(8).toFloat()
            clipToOutline = true
        }
        val fallback = TextView(this).apply {
            text = name.firstOrNull()?.uppercaseChar()?.toString() ?: "O"
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }
        frame.addView(fallback, FrameLayout.LayoutParams(-1, -1))
        val head = Head(id, name, avatar, frame, params, fallback, null)
        if (avatar.startsWith("http")) {
            val image = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            frame.addView(image, FrameLayout.LayoutParams(-1, -1))
            head.image = image
            loadAvatar(avatar, image, fallback)
        }
        frame.setOnTouchListener { view, event -> handleTouch(head, view, event) }
        try {
            wm?.addView(frame, params)
            heads[id] = head
            persistHeads()
        } catch (error: Exception) {
            android.util.Log.e("OmegaChatHeads", "Could not add chat head", error)
            stopSelf()
        }
    }

    private fun updateBubbleAppearance(head: Head) {
        head.fallback.text = head.name.firstOrNull()?.uppercaseChar()?.toString() ?: "O"
        head.fallback.visibility = View.VISIBLE
        head.image?.let { image ->
            image.setImageDrawable(null)
            image.tag = null
            head.frame.removeView(image)
        }
        head.image = null
        if (head.avatar.startsWith("http")) {
            val image = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            head.frame.addView(image, FrameLayout.LayoutParams(-1, -1))
            head.image = image
            loadAvatar(head.avatar, image, head.fallback)
        }
    }

    private fun loadAvatar(url: String, image: ImageView, fallback: TextView?) {
        image.tag = url
        imageIo.execute {
            try {
                val bitmap = URL(url).openConnection().apply {
                    connectTimeout = 8000
                    readTimeout = 10000
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                }.getInputStream().use { BitmapFactory.decodeStream(it) }
                if (bitmap != null) main.post {
                    if (image.tag == url) {
                        image.setImageBitmap(bitmap)
                        fallback?.visibility = View.GONE
                    }
                }
            } catch (_: Exception) { }
        }
    }

    private fun handleTouch(head: Head, view: View, event: MotionEvent): Boolean {
        var startX = 0f
        var startY = 0f
        var initialX = 0
        var initialY = 0
        // Store gesture coordinates on the view so each independent bubble owns its drag state.
        val state = view.tag as? FloatArray ?: FloatArray(5).also { view.tag = it }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                state[0] = event.rawX
                state[1] = event.rawY
                state[2] = head.params.x.toFloat()
                state[3] = head.params.y.toFloat()
                state[4] = 0f
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - state[0]
                val dy = event.rawY - state[1]
                if (kotlin.math.abs(dx) > dp(6) || kotlin.math.abs(dy) > dp(6)) {
                    state[4] = 1f
                    dragging = true
                    showCloseTarget()
                }
                if (state[4] == 1f) {
                    val horizontal = Gravity.getAbsoluteGravity(head.params.gravity, resources.configuration.layoutDirection) and Gravity.HORIZONTAL_GRAVITY_MASK
                    val leftAnchored = horizontal == Gravity.LEFT
                    val maxX = (resources.displayMetrics.widthPixels - dp(66)).coerceAtLeast(dp(8))
                    head.params.x = (state[2] + if (leftAnchored) dx else -dx).toInt().coerceIn(dp(8), maxX)
                    head.params.y = (state[3] + dy).toInt().coerceIn(dp(72), (resources.displayMetrics.heightPixels - dp(150)).coerceAtLeast(dp(72)))
                    try { wm?.updateViewLayout(head.frame, head.params) } catch (_: Exception) { }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasDragged = state[4] == 1f
                val screenHeight = resources.displayMetrics.heightPixels
                val screenWidth = resources.displayMetrics.widthPixels
                val droppedOnClose = wasDragged && event.rawY >= screenHeight - dp(118) &&
                    kotlin.math.abs(event.rawX - screenWidth / 2f) <= dp(120)
                hideCloseTarget()
                dragging = false
                if (droppedOnClose) {
                    removeHead(head.id)
                } else if (!wasDragged && event.actionMasked == MotionEvent.ACTION_UP) {
                    view.animate().cancel()
                    view.animate().scaleX(0.88f).scaleY(0.88f).alpha(0.82f).setDuration(75)
                        .withEndAction {
                            view.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(95).start()
                            openHead(head)
                        }.start()
                } else if (wasDragged) {
                    // Snap to the nearest horizontal edge for predictable one-handed access.
                    val width = resources.displayMetrics.widthPixels
                    head.params.gravity = Gravity.TOP or if (event.rawX < width / 2f) Gravity.LEFT else Gravity.RIGHT
                    head.params.x = dp(8)
                    head.params.y = head.params.y.coerceIn(dp(72), (screenHeight - dp(150)).coerceAtLeast(dp(72)))
                    try { wm?.updateViewLayout(head.frame, head.params) } catch (_: Exception) { }
                    persistHeads()
                }
                return true
            }
        }
        return true
    }

    private fun openHead(head: Head) {
        showExpandedChat(head.id, head.name, head.avatar)
    }

    private fun showExpandedChat(id: String, name: String, avatar: String) {
        if (expandedOverlay == null) {
            expandedOverlay = ChatHeadOverlay(
                this,
                wm ?: (getSystemService(WINDOW_SERVICE) as WindowManager),
                onMinimize = { expandedOverlay?.dismiss() },
                onCloseHead = { threadId ->
                    expandedOverlay?.dismiss()
                    removeHead(threadId)
                    if (heads.isEmpty()) stopSelf()
                },
                onSelectHead = { threadId, threadName, avatarUrl ->
                    showBubble(threadId, threadName, avatarUrl)
                    expandedOverlay?.show(threadId, threadName, avatarUrl)
                }
            )
        }
        expandedOverlay?.show(id, name, avatar)
    }

    private fun showCloseTarget() {
        if (closeTarget != null) return
        val target = TextView(this).apply {
            text = "×   Close Chat Head"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(0xffd93025.toInt())
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), Color.WHITE)
            }
            elevation = dp(12).toFloat()
        }
        val params = WindowManager.LayoutParams(
            dp(190), dp(52), overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = dp(28) }
        try {
            wm?.addView(target, params)
            closeTarget = target
            closeTargetParams = params
        } catch (_: Exception) { }
    }

    private fun hideCloseTarget() {
        try { closeTarget?.let { wm?.removeView(it) } } catch (_: Exception) { }
        closeTarget = null
        closeTargetParams = null
    }

    private fun removeHead(id: String) {
        val head = heads.remove(id) ?: return
        try { wm?.removeView(head.frame) } catch (_: Exception) { }
        persistHeads()
    }

    private fun removeAllHeads() {
        hideCloseTarget()
        expandedOverlay?.shutdown()
        expandedOverlay = null
        heads.values.toList().forEach { head ->
            try { wm?.removeView(head.frame) } catch (_: Exception) { }
        }
        heads.clear()
        persistHeads()
    }

    private fun restoreHeads() {
        if (!ExternalPreferences.get(this, "omega_chat_heads").getBoolean("enabled", false)) return
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) return
        val raw = ExternalPreferences.get(this, "omega_chat_heads").getString(KEY_ACTIVE_HEADS, "[]").orEmpty()
        try {
            val saved = JSONArray(raw)
            for (index in 0 until saved.length()) {
                val item = saved.optJSONObject(index) ?: continue
                val id = item.optString("id")
                if (id.isNotBlank()) showBubble(
                    id,
                    item.optString("name"),
                    item.optString("avatar"),
                    if (item.has("x")) item.optInt("x") else null,
                    if (item.has("y")) item.optInt("y") else null,
                    if (item.has("gravity")) item.optInt("gravity") else null
                )
            }
        } catch (error: Exception) {
            android.util.Log.w("OmegaChatHeads", "Saved chat heads could not be restored", error)
        }
    }

    private fun persistHeads() {
        val array = JSONArray()
        heads.values.forEach { head ->
            array.put(JSONObject()
                .put("id", head.id)
                .put("name", head.name)
                .put("avatar", head.avatar)
                .put("x", head.params.x)
                .put("y", head.params.y)
                .put("gravity", head.params.gravity))
        }
        ExternalPreferences.get(this, "omega_chat_heads").edit()
            .putString(KEY_ACTIVE_HEADS, array.toString()).apply()
    }

    @Suppress("DEPRECATION")
    private fun overlayType(): Int {
        return if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE
    }

    override fun onDestroy() {
        // Detach overlay views but keep the persisted bubble list so a system
        // service recreation can restore each conversation at its last position.
        hideCloseTarget()
        expandedOverlay?.shutdown()
        expandedOverlay = null
        heads.values.toList().forEach { head ->
            try { wm?.removeView(head.frame) } catch (_: Exception) { }
        }
        heads.clear()
        imageIo.shutdown()
        super.onDestroy()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val ACTION_SHOW = "com.omega.messenger.CHAT_HEAD_SHOW"
        const val ACTION_STOP = "com.omega.messenger.CHAT_HEAD_STOP"
        const val ACTION_REMOVE = "com.omega.messenger.CHAT_HEAD_REMOVE"
        const val EXTRA_THREAD_ID = "chat_head_thread_id"
        const val EXTRA_THREAD_NAME = "chat_head_thread_name"
        const val EXTRA_AVATAR_URL = "chat_head_avatar_url"
        const val KEY_ACTIVE_HEADS = "active_heads_json"
    }
}
