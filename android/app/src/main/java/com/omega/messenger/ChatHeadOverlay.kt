package com.omega.messenger

import android.content.Context
import android.content.Intent
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.util.concurrent.Executors

/**
 * Messenger-style expanded Chat Head rendered as a real TYPE_APPLICATION_OVERLAY
 * window owned by ChatHeadService (not an Activity/dialog).
 */
class ChatHeadOverlay(
    private val context: Context,
    private val windowManager: WindowManager,
    private val onMinimize: () -> Unit,
    private val onCloseHead: (String) -> Unit,
    private val onSelectHead: (String, String, String) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newFixedThreadPool(2)
    private val bg = 0xff17202d.toInt()
    private val surface = 0xff263447.toInt()
    private val muted = 0xffaeb9c9.toInt()
    private val blue = 0xff168bff.toInt()
    private val white = Color.WHITE

    private var root: LinearLayout? = null
    private var messageList: LinearLayout? = null
    private var scroll: ScrollView? = null
    private var input: EditText? = null
    private var title: TextView? = null
    private var avatar: ImageView? = null
    private var threadId = ""
    private var threadName = ""
    private var avatarUrl = ""
    private var sending = false
    private var showingPicker = false
    private var replyTarget: JSONObject? = null
    private var replyPreviewRow: LinearLayout? = null
    private var windowParams: WindowManager.LayoutParams? = null

    fun show(id: String, name: String, imageUrl: String) {
        val changedThread = threadId.isNotBlank() && threadId != id
        threadId = id
        threadName = name.ifBlank { "Conversation" }
        avatarUrl = imageUrl
        showingPicker = false
        if (root == null) createWindow()
        if (changedThread) setReplyTarget(null)
        title?.text = threadName
        loadAvatar()
        loadMessages()
        root?.let {
            it.alpha = 0f
            it.scaleX = 0.96f
            it.scaleY = 0.96f
            it.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).start()
        }
    }

    private fun createWindow() {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(bg)
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), 0xff40516a.toInt())
            }
            elevation = dp(20).toFloat()
        }
        root = card

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val avatarFrame = FrameLayout(context).apply {
            background = oval(blue)
            clipToOutline = true
        }
        val initial = TextView(context).apply {
            text = threadName.firstOrNull()?.uppercaseChar()?.toString() ?: "O"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(white)
        }
        avatarFrame.addView(initial, FrameLayout.LayoutParams(-1, -1))
        val avatarImage = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        avatar = avatarImage
        avatarFrame.addView(avatarImage, FrameLayout.LayoutParams(-1, -1))
        header.addView(avatarFrame, LinearLayout.LayoutParams(dp(42), dp(42)))

        val titleColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(4), 0)
        }
        val titleView = label(threadName, 15, white, true)
        title = titleView
        titleColumn.addView(titleView)
        titleColumn.addView(label("Active conversation", 11, muted, false))
        header.addView(titleColumn, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(headerButton("⋯", "Conversation options") { showOptions() },
            LinearLayout.LayoutParams(dp(38), dp(40)))
        header.addView(headerButton("–", "Minimize Chat Head") { minimize() },
            LinearLayout.LayoutParams(dp(38), dp(40)))
        header.addView(headerButton("×", "Close Chat Head") { onCloseHead(threadId) },
            LinearLayout.LayoutParams(dp(38), dp(40)))
        card.addView(header)

        val allChats = label("All conversations  ›", 12, blue, true).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(9), dp(4), dp(9))
            isClickable = true
            setOnClickListener { loadConversations() }
        }
        card.addView(allChats)

        scroll = ScrollView(context).apply {
            isFillViewport = true
            clipToPadding = false
        }
        messageList = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(8), dp(2), dp(8))
        }
        scroll?.addView(messageList)
        card.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        replyPreviewRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(9), dp(6), dp(7), dp(6))
            background = rounded(surface, 12)
        }
        card.addView(replyPreviewRow, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(0, dp(6), 0, 0)
        })

        val composer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        input = EditText(context).apply {
            hint = "Message"
            textSize = 14f
            setTextColor(white)
            setHintTextColor(muted)
            maxLines = 4
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = rounded(surface, 22)
        }
        composer.addView(input, LinearLayout.LayoutParams(0, dp(46), 1f))
        val send = TextView(context).apply {
            text = "➤"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(white)
            background = oval(blue)
            contentDescription = "Send message"
            isClickable = true
            setOnClickListener { sendMessage() }
        }
        composer.addView(send, LinearLayout.LayoutParams(dp(44), dp(44)).apply {
            setMargins(dp(8), 0, 0, 0)
        })
        card.addView(composer)

        val width = dp(380).coerceAtMost(context.resources.displayMetrics.widthPixels - dp(20))
        val height = dp(610).coerceAtMost(context.resources.displayMetrics.heightPixels - dp(72))
        val params = WindowManager.LayoutParams(
            width, height, overlayType(),
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            title = "OmegA Messenger Chat Head"
        }
        windowParams = params
        try {
            windowManager.addView(card, params)
        } catch (error: Exception) {
            root = null
            android.util.Log.e("OmegaChatHeads", "Could not show expanded chat overlay", error)
        }
    }

    private fun headerButton(symbol: String, description: String, action: () -> Unit) =
        TextView(context).apply {
            text = symbol
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(white)
            contentDescription = description
            background = rounded(surface, 13)
            isClickable = true
            setOnClickListener { action() }
        }

    private fun showOptions() {
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = rounded(surface, 16)
        }
        val options = listOf(
            "All conversations" to { loadConversations() },
            "Minimize" to { minimize() },
            "Close this Chat Head" to { onCloseHead(threadId) }
        )
        options.forEach { (name, action) ->
            list.addView(label(name, 14, white, false).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(12), dp(8), dp(12))
                isClickable = true
                setOnClickListener { action() }
            }, LinearLayout.LayoutParams(-1, -2))
        }
        replaceMessagesWith(list)
    }

    private fun loadConversations() {
        val requestedId = threadId
        io.execute {
            try {
                val result = FcaBridgeClient.call(
                    "threads", JSONObject().put("limit", 60).put("folder", "INBOX"), 60000
                )
                val rows = result.optJSONArray("threads") ?: JSONArray()
                val items = mutableListOf<Triple<String, String, String>>()
                for (index in 0 until rows.length()) {
                    val row = rows.optJSONObject(index) ?: continue
                    val id = row.optString("threadID").takeIf { it.isNotBlank() && it != "null" } ?: continue
                    val name = row.optString("name").takeIf { it.isNotBlank() && it != "null" } ?: "Conversation"
                    items.add(Triple(id, name, row.optString("imageSrc")))
                }
                main.post {
                    if (threadId != requestedId) return@post
                    showingPicker = true
                    val picker = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(2), dp(2), dp(2), dp(8))
                    }
                    picker.addView(label("‹  Back to $threadName", 13, blue, true).apply {
                        setPadding(dp(8), dp(12), dp(8), dp(12))
                        isClickable = true
                        setOnClickListener { showingPicker = false; loadMessages() }
                    })
                    if (items.isEmpty()) picker.addView(label("No conversations found.", 12, muted, false))
                    items.forEach { item ->
                        picker.addView(label(item.second, 14, white, true).apply {
                            setPadding(dp(10), dp(13), dp(10), dp(13))
                            isClickable = true
                            setOnClickListener {
                                showingPicker = false
                                onSelectHead(item.first, item.second, item.third)
                            }
                        }, LinearLayout.LayoutParams(-1, -2))
                    }
                    replaceMessagesWith(picker)
                }
            } catch (error: Exception) {
                main.post { showMessage("Couldn't load conversations. Open OmegA Messenger and try again.") }
            }
        }
    }

    private fun isEncryptedThread(requestedId: String): Boolean {
        val stored = SessionVault.load(context) ?: return false
        val liveType = E2EEBridgeManager.getThreadType(stored.userId, requestedId)
        if (E2EEBridgeManager.isE2EEThreadType(liveType)) return true
        val rows = ThreadCache.load(context, stored.userId, "INBOX") ?: return false
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val id = row.optString("threadID").ifBlank { row.optString("threadId") }
            if (id != requestedId) continue
            val type = row.optInt("threadType", row.optInt("thread_type", row.optInt("type", 0)))
            return row.optBoolean("isE2EE", false) || row.optBoolean("isEncrypted", false) ||
                E2EEBridgeManager.isE2EEThreadType(type)
        }
        return false
    }

    private fun loadMessages() {
        val requestedId = threadId
        io.execute {
            try {
                if (isEncryptedThread(requestedId)) {
                    main.post {
                        if (threadId == requestedId) showMessage("This is an end-to-end encrypted chat. Open it in OmegA Messenger to view secure history.")
                    }
                    return@execute
                }
                val result = FcaBridgeClient.call(
                    "messages", JSONObject().put("threadId", requestedId).put("limit", 60), 60000
                )
                val rows = result.optJSONArray("messages") ?: JSONArray()
                main.post {
                    if (threadId != requestedId || showingPicker) return@post
                    renderMessages(rows)
                }
            } catch (error: Exception) {
                main.post {
                    if (threadId == requestedId) showMessage("Couldn't load this conversation. Open OmegA Messenger and try again.")
                }
            }
        }
    }

    private fun renderMessages(rows: JSONArray) {
        val list = messageList ?: return
        list.removeAllViews()
        for (index in 0 until rows.length()) {
            val message = rows.optJSONObject(index) ?: continue
            if (message.optString("type") == "event") continue
            val body = ReplyMetadata.previewText(message).takeUnless { it == "Message" || it == "Attachment" }
                ?: message.optString("body").takeIf { it.isNotBlank() && it != "null" }
                ?: message.optString("snippet").takeIf { it.isNotBlank() && it != "null" }
                ?: if ((message.optJSONArray("attachments")?.length() ?: 0) > 0) "Attachment" else ""
            val attachments = message.optJSONArray("attachments") ?: JSONArray()
            if (body.isBlank() && attachments.length() == 0) continue
            val mine = message.optBoolean("isSender", false) || message.optBoolean("isMe", false)
            val bubble = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(11), dp(8), dp(11), dp(7))
                background = rounded(if (mine) 0xff0866d9.toInt() else surface, 16)
            }
            if (!mine) {
                val sender = message.optString("senderName").ifBlank { message.optString("authorName") }
                    .ifBlank { "Facebook user" }
                bubble.addView(label(sender, 10, 0xff91c7ff.toInt(), true))
            }
            val replied = ReplyMetadata.resolve(message, rows)
            if (replied != null) {
                val quote = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(8), dp(5), dp(8), dp(5))
                    background = rounded(if (mine) 0xff0756b4.toInt() else 0xff34465d.toInt(), 9)
                }
                val sender = replied.optString("senderName").ifBlank { replied.optString("authorName") }
                    .ifBlank { if (ReplyMetadata.senderId(replied).isNotBlank()) "Original sender" else "Message" }
                quote.addView(label("Replying to $sender", 10, 0xffa9d4ff.toInt(), true))
                quote.addView(label(ReplyMetadata.previewText(replied), 11, white, false).apply {
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                bubble.addView(quote, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, dp(6)) })
            }
            if (body.isNotBlank()) bubble.addView(label(body, 13, white, false))
            for (attachmentIndex in 0 until attachments.length()) {
                val attachment = attachments.optJSONObject(attachmentIndex) ?: continue
                val type = attachment.optString("type").lowercase()
                val url = listOf("url", "previewUrl", "thumbnailUrl", "playableUrl")
                    .map { attachment.optString(it) }.firstOrNull { it.startsWith("http") }.orEmpty()
                if (type.contains("photo") || type.contains("image") || type.contains("sticker")) {
                    if (url.isNotBlank()) {
                        val image = ImageView(context).apply {
                            scaleType = ImageView.ScaleType.CENTER_CROP
                            setOnClickListener { openMedia(url) }
                        }
                        bubble.addView(image, LinearLayout.LayoutParams(-1, dp(170)).apply {
                            setMargins(0, dp(5), 0, dp(4))
                        })
                        loadImage(url, image)
                    } else bubble.addView(label("Photo attachment", 12, white, false))
                } else {
                    val name = attachment.optString("filename").ifBlank { attachment.optString("name") }
                    val titleText = when {
                        type.contains("video") -> "▶ Video"
                        type.contains("audio") -> "♫ Audio"
                        type.contains("file") -> "📄 " + name.ifBlank { "File" }
                        type.contains("share") -> attachment.optString("title").ifBlank { "Shared link" }
                        else -> "📎 " + name.ifBlank { "Attachment" }
                    }
                    bubble.addView(label(titleText, 12, 0xffa9d4ff.toInt(), true).apply {
                        setPadding(0, dp(6), 0, dp(4))
                        if (url.isNotBlank()) setOnClickListener { openMedia(url) }
                    })
                }
            }
            val reactionText = reactionSummary(message)
            if (reactionText.isNotBlank()) bubble.addView(label(reactionText, 11, white, true).apply {
                setPadding(0, dp(5), 0, 0)
            })
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = if (mine) Gravity.END else Gravity.START
                setPadding(0, dp(3), 0, dp(3))
                addView(bubble, LinearLayout.LayoutParams(-2, -2).apply { width = dp(280) })
            }
            bubble.isLongClickable = true
            bubble.setOnLongClickListener {
                val popup = PopupMenu(context, bubble)
                popup.menu.add("Reply")
                if (body.isNotBlank()) popup.menu.add("Copy text")
                popup.setOnMenuItemClickListener { item ->
                    when (item.title.toString()) {
                        "Reply" -> { setReplyTarget(message); true }
                        "Copy text" -> {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("Message text", body))
                            true
                        }
                        else -> false
                    }
                }
                popup.show()
                true
            }
            list.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
        scroll?.post { scroll?.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun reactionSummary(message: JSONObject): String {
        val source = message.opt("reactions") ?: message.opt("messageReactions") ?: message.opt("reactionSummary")
        val values = mutableListOf<String>()
        when (source) {
            is JSONArray -> for (index in 0 until source.length()) {
                val item = source.optJSONObject(index)
                if (item != null) {
                    val emoji = item.optString("reaction").ifBlank { item.optString("emoji") }
                        .ifBlank { item.optString("type") }
                    if (emoji.isNotBlank()) values.add(emoji + if (item.optInt("count", 1) > 1) " " + item.optInt("count", 1) else "")
                } else if (source.opt(index) is String) values.add(source.optString(index))
            }
            is String -> if (source.isNotBlank()) values.add(source)
        }
        return values.distinct().joinToString("  ")
    }

    private fun sendMessage() {
        val body = input?.text?.toString().orEmpty()
        if (body.isBlank() || sending) return
        val targetId = threadId
        val payload = JSONObject().put("threadId", targetId).put("body", body).put("userInitiated", true)
        replyTarget?.let { target ->
            val replyId = ReplyMetadata.messageId(target)
            if (replyId.isNotBlank()) {
                payload.put("replyToMessage", replyId)
                payload.put("replyPreview", JSONObject()
                    .put("messageID", replyId)
                    .put("senderName", target.optString("senderName").ifBlank { target.optString("authorName") })
                    .put("body", ReplyMetadata.previewText(target)))
            }
        }
        sending = true
        input?.isEnabled = false
        io.execute {
            try {
                if (isEncryptedThread(targetId)) {
                    main.post {
                        sending = false
                        input?.isEnabled = true
                        showMessage("Secure sending is not available in Chat Head yet. Open this conversation in OmegA Messenger; no plaintext message was sent.")
                    }
                    return@execute
                }
                FcaBridgeClient.call("send", payload, 60000)
                main.post {
                    sending = false
                    input?.isEnabled = true
                    input?.setText("")
                    setReplyTarget(null)
                    loadMessages()
                }
            } catch (error: Exception) {
                main.post {
                    sending = false
                    input?.isEnabled = true
                    showMessage("Message not sent: " + (error.message ?: "Unknown error"))
                }
            }
        }
    }

    private fun setReplyTarget(message: JSONObject?) {
        val id = message?.let { ReplyMetadata.messageId(it) }.orEmpty()
        replyTarget = message?.takeIf { id.isNotBlank() }
        val row = replyPreviewRow ?: return
        row.removeAllViews()
        val target = replyTarget
        if (target == null) {
            row.visibility = View.GONE
            input?.hint = "Message"
            return
        }
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val sender = target.optString("senderName").ifBlank { target.optString("authorName") }
            .ifBlank { "Original sender" }
        column.addView(label("Replying to $sender", 10, 0xff91c7ff.toInt(), true))
        column.addView(label(ReplyMetadata.previewText(target), 11, white, false).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        row.addView(column, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(label("×", 22, muted, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), 0, dp(5), 0)
            isClickable = true
            setOnClickListener { setReplyTarget(null) }
        }, LinearLayout.LayoutParams(dp(34), dp(36)))
        row.visibility = View.VISIBLE
        input?.hint = "Write a reply…"
    }

    private fun showMessage(value: String) {
        val list = messageList ?: return
        list.removeAllViews()
        list.addView(label(value, 12, muted, false).apply { setPadding(dp(8), dp(12), dp(8), dp(12)) })
    }

    private fun replaceMessagesWith(view: View) {
        messageList?.removeAllViews()
        (view.parent as? android.view.ViewGroup)?.removeView(view)
        messageList?.addView(view, LinearLayout.LayoutParams(-1, -1))
    }

    private fun loadAvatar() {
        val requested = avatarUrl
        val target = avatar ?: return
        target.tag = requested
        if (!requested.startsWith("http")) {
            target.setImageDrawable(null)
            return
        }
        io.execute {
            try {
                val bitmap = URL(requested).openConnection().apply {
                    connectTimeout = 8000
                    readTimeout = 10000
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                }.getInputStream().use { BitmapFactory.decodeStream(it) }
                if (bitmap != null) main.post { if (target.tag == requested) target.setImageBitmap(bitmap) }
            } catch (_: Exception) { }
        }
    }

    private fun loadImage(url: String, image: ImageView) {
        image.tag = url
        io.execute {
            try {
                val bitmap = URL(url).openConnection().apply {
                    connectTimeout = 8000
                    readTimeout = 10000
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                }.getInputStream().use { BitmapFactory.decodeStream(it) }
                if (bitmap != null) main.post { if (image.tag == url) image.setImageBitmap(bitmap) }
            } catch (_: Exception) { }
        }
    }

    private fun openMedia(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) { }
    }

    private fun minimize() {
        root?.animate()?.alpha(0f)?.scaleX(0.96f)?.scaleY(0.96f)?.setDuration(120)?.withEndAction {
            dismiss()
            onMinimize()
        }?.start() ?: onMinimize()
    }

    fun dismiss() {
        val view = root
        root = null
        try { if (view != null) windowManager.removeView(view) } catch (_: Exception) { }
    }

    fun isShowingThread(id: String): Boolean = root != null && threadId == id

    fun shutdown() {
        dismiss()
        io.shutdown()
    }

    private fun label(value: String, size: Int, color: Int, bold: Boolean) =
        TextView(context).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun oval(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    @Suppress("DEPRECATION")
    private fun overlayType(): Int =
        if (android.os.Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()
}
