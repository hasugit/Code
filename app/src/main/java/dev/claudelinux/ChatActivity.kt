package dev.claudelinux

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Chat screen for Claude Code: message bubbles, a + button for images, videos, ZIPs and any file, and files Claude sends back. */
class ChatActivity : Activity() {
    private companion object {
        const val REQ_MEDIA = 401
        const val REQ_FILE = 402
    }

    private lateinit var scroll: ScrollView
    private lateinit var msgs: LinearLayout
    private lateinit var input: EditText
    private lateinit var sendBtn: TextView
    private lateinit var sub: TextView
    private lateinit var statusRow: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var attachRow: LinearLayout
    private lateinit var attachScroll: HorizontalScrollView
    private lateinit var banner: TextView
    private lateinit var tabRow: LinearLayout
    private lateinit var empty: View
    private val views = HashMap<ChatSession.Item, View>()
    private val updaters = HashMap<ChatSession.Item, () -> Unit>()
    private val pending = ArrayList<ChatSession.Att>()

    private fun dp(v: Int) = Ui.dp(this, v)

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG) }

        val h = Ui.header(this, "Claude Code", "") { finish() }
        sub = h.second
        sub.visibility = View.VISIBLE
        h.first.addView(roundBtn("⌨", "Switch to terminal") { toTerminal() }, LinearLayout.LayoutParams(dp(44), dp(44)).apply { leftMargin = dp(8) })
        h.first.addView(roundBtn("⋮", "Menu") { menu() }, LinearLayout.LayoutParams(dp(44), dp(44)).apply { leftMargin = dp(8) })
        root.addView(h.first, Ui.lp())

        tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), dp(2), dp(12), dp(8)) }
        root.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(tabRow) }, Ui.lp())

        banner = Ui.text(this, "Read-only: Claude can read files and answer, but edits and commands are blocked. Tap to turn on “Never ask” in Settings.", 12f, Ui.WARN).apply {
            setPadding(dp(16), dp(6), dp(16), dp(8)); setLineSpacing(0f, 1.1f)
            setOnClickListener { startActivity(Intent(this@ChatActivity, SettingsActivity::class.java)) }
        }
        root.addView(banner, Ui.lp())

        msgs = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(6), dp(12), dp(12)) }
        scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(msgs) }
        empty = buildEmpty()
        val content = FrameLayout(this).apply { addView(scroll, -1, -1); addView(empty, -1, -1) }
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))

        statusRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(18), dp(4), dp(12), dp(4)); setBackgroundColor(Ui.BG) }
        statusText = Ui.text(this, "", 12.5f, Ui.DIM)
        statusRow.addView(statusText, LinearLayout.LayoutParams(0, -2, 1f))
        statusRow.addView(Ui.chip(this, "■ Stop") { ChatSession.stop() })
        root.addView(statusRow, Ui.lp())

        attachRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(10), dp(6), dp(10), 0) }
        attachScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; setBackgroundColor(Ui.SURFACE); addView(attachRow); visibility = View.GONE }
        root.addView(attachScroll, Ui.lp())

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM; setPadding(dp(6), dp(6), dp(6), dp(6))
            background = Ui.round(Ui.SURFACE2, 28, this@ChatActivity, Ui.BORDER)
        }
        row.addView(roundBtn("+", "Attach images, videos, ZIPs or other files", 26f) { attachMenu() }.apply {
            background = Ui.ripple(Ui.round(android.graphics.Color.TRANSPARENT, 22, this@ChatActivity)); setTextColor(Ui.ACCENT)
        }, LinearLayout.LayoutParams(dp(42), dp(42)))
        input = Ui.input(this, "", "Message Claude…").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 6; minLines = 1
            background = Ui.clear()
            setPadding(dp(8), dp(10), dp(8), dp(10))
        }
        // Hardware keyboard: Enter sends, Shift+Enter adds a line.
        input.setOnKeyListener { _, code, ev ->
            if (code == KeyEvent.KEYCODE_ENTER && !ev.isShiftPressed) { if (ev.action == KeyEvent.ACTION_UP) send(); true } else false
        }
        row.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        sendBtn = TextView(this).apply {
            text = "↑"; textSize = 20f; setTextColor(android.graphics.Color.WHITE); gravity = Gravity.CENTER
            background = Ui.ripple(Ui.round(Ui.ACCENT, 21, this@ChatActivity))
            alpha = 0.4f; contentDescription = "Send"
            setOnClickListener { Ui.tap(this); send() }
        }
        row.addView(sendBtn, LinearLayout.LayoutParams(dp(42), dp(42)).apply { leftMargin = dp(4) })
        input.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { refreshSend() }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        val composer = FrameLayout(this).apply { setBackgroundColor(Ui.BG); setPadding(dp(10), dp(4), dp(10), dp(10)); addView(row, -1, -2) }
        root.addView(composer, Ui.lp())
        setContentView(root)

        if (b == null) handleIntent(intent)
        if (!ChatSession.hasChat) ChatSession.begin(this, "new", null, null)
        ChatSession.prewarm(this)   // start Claude Code while the screen is still opening
        input.setText(Config.get(this, "chat_draft"))
    }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); setIntent(i); handleIntent(i) }

    private fun handleIntent(i: Intent?) {
        if (i == null) return
        val mode = i.getStringExtra("mode")
        if (mode != null) {
            ChatSession.openFor(this, mode, i.getStringExtra("resume"), i.getStringExtra("prompt"))
            i.removeExtra("mode")
        }
        if (i.getBooleanExtra("share", false)) {
            val uris = ArrayList<Uri>()
            i.clipData?.let { cd -> for (k in 0 until cd.itemCount) cd.getItemAt(k).uri?.let { u -> uris += u } }
            i.removeExtra("share")
            val text = i.getStringExtra("text")
            if (!text.isNullOrBlank()) input.setText(text)
            if (uris.isNotEmpty()) attach(uris)
        }
    }

    override fun onResume() {
        super.onResume()
        ChatSession.onChange = { item -> onChat(item) }
        ChatSession.onUsage = { status() }
        ChatSession.onTabs = { renderTabs() }
        renderTabs()
        banner.visibility = if (Config.getBool(this, "yolo", false)) View.GONE else View.VISIBLE
        sync()
        updaters.values.toList().forEach { it() }   // items that changed while the screen was away
        status(); scrollDown(true)
    }

    override fun onPause() {
        super.onPause()
        ChatSession.onChange = null
        ChatSession.onUsage = null
        ChatSession.onTabs = null
        Config.put(this, "chat_draft", input.text.toString())
    }

    // ---------- list ----------
    private fun onChat(item: ChatSession.Item?) {
        if (item == null) { sync(); scrollDown(true) } else updaters[item]?.invoke()
        status()
        if (item != null) scrollDown(false)
    }

    private fun sync() {
        val items = ChatSession.items
        val keep = HashSet(items)
        views.keys.toList().forEach { if (it !in keep) { views.remove(it); updaters.remove(it) } }
        for ((idx, item) in items.withIndex()) {
            val v = views.getOrPut(item) { createView(item) }
            if (msgs.getChildAt(idx) !== v) {
                (v.parent as? LinearLayout)?.removeView(v)
                msgs.addView(v, idx.coerceAtMost(msgs.childCount))
            }
        }
        while (msgs.childCount > items.size) msgs.removeViewAt(msgs.childCount - 1)
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun scrollDown(force: Boolean) {
        val child = scroll.getChildAt(0) ?: return
        val near = child.bottom - (scroll.height + scroll.scrollY) < dp(160)
        if (force || near) scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun status() {
        val busy = ChatSession.busy
        statusRow.visibility = if (busy) View.VISIBLE else View.GONE
        val live = ChatSession.usage.live()
        statusText.text = if (busy && !ChatSession.alive) "Starting Claude Code… the first reply can take a few seconds"
            else if (live.isEmpty()) "Claude is working…" else "Claude is working…\n$live"
        sub.text = if (busy) "Working…" else ChatSession.model.ifEmpty { "Ready" }
        refreshSend()
    }

    private fun refreshSend() {
        if (!::sendBtn.isInitialized) return
        sendBtn.alpha = if ((input.text.isNullOrBlank() && pending.isEmpty()) || ChatSession.busy) 0.4f else 1f
    }

    private fun createView(item: ChatSession.Item): View = when (item.kind) {
        ChatSession.USER -> userView(item)
        ChatSession.AI -> aiView(item)
        ChatSession.TOOL -> toolView(item)
        ChatSession.FILE -> fileView(item)
        else -> noteView(item)
    }

    private fun userView(item: ChatSession.Item): View {
        val wrap = FrameLayout(this)
        val bubble = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(android.graphics.Color.parseColor("#E08863"), android.graphics.Color.parseColor("#C96A4A"))).apply {
                val r = dp(20).toFloat(); val t = dp(5).toFloat(); cornerRadii = floatArrayOf(r, r, r, r, t, t, r, r)
            }
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        if (item.images.isNotEmpty()) {
            val strip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (f in item.images.take(4)) {
                val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; clipToOutline = true; background = Ui.round(Ui.SURFACE2, 10, this@ChatActivity) }
                strip.addView(iv, LinearLayout.LayoutParams(dp(96), dp(96)).apply { rightMargin = dp(6) })
                thumb(f, iv)
            }
            bubble.addView(strip, Ui.lp(c = this))
        }
        val other = item.files.filter { p -> !Outbox.isImage(p.substringAfterLast('/')) }
        for (p in other) bubble.addView(Ui.text(this, Outbox.glyph(p) + "  " + p.substringAfterLast('/'), 12.5f, android.graphics.Color.WHITE), Ui.lp(top = 4, c = this))
        if (item.text.isNotBlank()) bubble.addView(Ui.text(this, item.text, 15f, android.graphics.Color.WHITE).apply { setTextIsSelectable(true); setLineSpacing(0f, 1.15f) }, Ui.lp(top = if (bubble.childCount > 0) 6 else 0, c = this))
        wrap.addView(bubble, FrameLayout.LayoutParams(-2, -2, Gravity.END))
        wrap.setPadding(dp(48), dp(6), 0, dp(6))
        return wrap
    }

    private fun aiView(item: ChatSession.Item): View {
        val outer = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), dp(4), dp(8)) }
        outer.addView(TextView(this).apply {
            text = "✦"; textSize = 14f; gravity = Gravity.CENTER; setTextColor(Ui.ACCENT)
            background = Ui.round(Ui.ACCENT_SOFT, 14, this@ChatActivity)
        }, LinearLayout.LayoutParams(dp(28), dp(28)).apply { rightMargin = dp(10); topMargin = dp(2) })
        val box = FrameLayout(this)
        outer.addView(box, LinearLayout.LayoutParams(0, -2, 1f))
        fun bind() {
            if (item.streaming) {
                val tv = box.getChildAt(0)
                if (box.childCount == 1 && tv is TextView && tv.tag == "stream") { tv.text = item.text + " ▍"; return }
                box.removeAllViews()
                box.addView(Ui.text(this, item.text + " ▍", 14.5f, Ui.TEXT).apply { tag = "stream"; setLineSpacing(0f, 1.2f) })
            } else {
                box.removeAllViews()
                box.addView(Md.render(this, item.text))
            }
        }
        bind()
        updaters[item] = { bind() }
        return outer
    }

    private fun toolView(item: ChatSession.Item): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.round(Ui.SURFACE, 12, this@ChatActivity, Ui.BORDER)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val head = Ui.text(this, "", 12.5f, Ui.DIM).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
        val body = Ui.text(this, "", 11.5f, Ui.TEXT).apply { typeface = android.graphics.Typeface.MONOSPACE; visibility = View.GONE; setTextIsSelectable(true) }
        card.addView(head, Ui.lp())
        card.addView(body, Ui.lp(top = 6, c = this))
        fun bind() {
            val mark = when { item.result == null -> if (ChatSession.busy) "…" else "·"; item.isError -> "✗"; else -> "✓" }
            head.text = "$mark  ${toolGlyph(item.toolName)} ${item.toolName}  ${item.text}"
            head.setTextColor(if (item.isError) Ui.ERR else if (item.result != null) Ui.DIM else Ui.WARN)
            body.text = (item.result ?: "").take(1500).ifEmpty { "(no output)" }
        }
        bind()
        card.setOnClickListener { body.visibility = if (body.visibility == View.GONE) View.VISIBLE else View.GONE; head.maxLines = if (body.visibility == View.VISIBLE) 6 else 2 }
        updaters[item] = { bind() }
        val wrap = FrameLayout(this).apply { setPadding(dp(38), dp(3), dp(24), dp(3)) }
        wrap.addView(card)
        return wrap
    }

    private fun toolGlyph(name: String) = when (name) {
        "Bash" -> "›_"; "Read" -> "▤"; "Write", "Edit", "MultiEdit", "NotebookEdit" -> "✎"
        "Grep", "Glob" -> "⌕"; "WebFetch", "WebSearch" -> "◎"; "Task" -> "❖"; else -> "⚙"
    }

    // ---------- tabs ----------
    private fun renderTabs() {
        if (!::tabRow.isInitialized) return
        tabRow.removeAllViews()
        val many = ChatSession.tabs.size > 1
        for (t in ChatSession.tabs) {
            val sel = t === ChatSession.current
            val pill = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                background = Ui.ripple(Ui.round(if (sel) Ui.ACCENT_SOFT else Ui.SURFACE, 18, this@ChatActivity, if (sel) Ui.ACCENT else Ui.BORDER))
                setPadding(dp(12), 0, dp(if (many && sel) 4 else 12), 0)
                isClickable = true
                setOnClickListener { Ui.tap(this); if (!sel) ChatSession.select(t) }
                setOnLongClickListener { closeTab(t); true }
            }
            val dot = when { t.busy -> "◐ "; t.unread -> "● "; else -> "" }
            pill.addView(TextView(this).apply {
                text = dot + t.title; textSize = 13f; maxLines = 1; maxWidth = dp(150)
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(if (sel) Ui.TEXT else Ui.DIM)
            })
            if (many && sel) pill.addView(TextView(this).apply {
                text = "✕"; textSize = 12f; gravity = Gravity.CENTER; setTextColor(Ui.DIM)
                setOnClickListener { closeTab(t) }
            }, LinearLayout.LayoutParams(dp(30), dp(34)))
            tabRow.addView(pill, LinearLayout.LayoutParams(-2, dp(36)).apply { rightMargin = dp(6) })
        }
        tabRow.addView(TextView(this).apply {
            text = "＋"; textSize = 16f; gravity = Gravity.CENTER; setTextColor(Ui.ACCENT)
            background = Ui.ripple(Ui.round(Ui.SURFACE, 18, this@ChatActivity, Ui.BORDER))
            contentDescription = "New Claude Code tab"; isClickable = true
            setOnClickListener {
                Ui.tap(this)
                newTabViaShell()
            }
        }, LinearLayout.LayoutParams(dp(40), dp(36)))
    }

    private fun closeTab(t: ChatTab) {
        val go = { ChatSession.close(t) }
        if (t.items.isEmpty() && !t.busy) go()
        else Ui.confirm(this, "Close this tab?", "Claude Code stops in this tab. The conversation stays saved under Saved chats.", "Close tab", true) { go() }
    }

    /** Welcome screen for an empty tab. */
    private fun buildEmpty(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(28), dp(24), dp(28), dp(24)) }
        col.addView(TextView(this).apply {
            text = "✦"; textSize = 30f; gravity = Gravity.CENTER; setTextColor(Ui.ACCENT)
            background = Ui.round(Ui.ACCENT_SOFT, 32, this@ChatActivity)
        }, LinearLayout.LayoutParams(dp(64), dp(64)))
        col.addView(Ui.text(this, "How can I help?", 22f, Ui.TEXT, true).apply { gravity = Gravity.CENTER }, Ui.lp(top = 16, c = this))
        col.addView(Ui.text(this, "Working in " + Config.workDir(this) + "\nTap + to attach images, videos, ZIPs or any file.", 13f, Ui.DIM).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.2f) }, Ui.lp(top = 6, c = this))
        val ideas = listOf("Explain this project", "Find and fix bugs", "Write tests", "Review my last changes")
        for (q in ideas) col.addView(Ui.chip(this, q) { input.setText(q); input.setSelection(q.length); input.requestFocus() },
            Ui.lp(-2, -2, 10, this))
        return FrameLayout(this).apply { addView(col, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER)) }
    }

    private fun noteView(item: ChatSession.Item): View =
        Ui.text(this, item.text, 12.5f, if (item.isError) Ui.ERR else Ui.DIM).apply {
            gravity = Gravity.CENTER; setPadding(dp(16), dp(8), dp(16), dp(8)); setTextIsSelectable(true)
        }

    /** A file Claude sent with cc-send: preview plus Open, Share and Save. */
    private fun fileView(item: ChatSession.Item): View {
        val f = File(Outbox.dir(this), item.text)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.round(Ui.SURFACE, 14, this@ChatActivity, Ui.ACCENT)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val glyph = TextView(this).apply { text = Outbox.glyph(item.text); textSize = 24f; gravity = Gravity.CENTER; setTextColor(Ui.DIM); background = Ui.round(Ui.SURFACE2, 10, this@ChatActivity, Ui.BORDER) }
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; clipToOutline = true; visibility = View.GONE; background = Ui.round(Ui.SURFACE2, 10, this@ChatActivity) }
        val frame = FrameLayout(this).apply { addView(glyph, -1, -1); addView(iv, -1, -1) }
        top.addView(frame, LinearLayout.LayoutParams(dp(64), dp(64)))
        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        info.addView(Ui.text(this, item.text, 14.5f, Ui.TEXT, true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE })
        info.addView(Ui.text(this, if (f.isFile) "Sent to you · " + Transfer.fmt(f.length()) else "No longer in the Outbox", 12f, Ui.DIM))
        top.addView(info, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(12) })
        card.addView(top, Ui.lp())
        if (f.isFile) {
            val acts = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            fun act(label: String, go: () -> Unit) = acts.addView(Ui.chip(this, label, onClick = go), Ui.lp(-2, -2).apply { rightMargin = dp(6) })
            act("Open") {
                try { startActivity(Outbox.openIntent(f)) } catch (_: ActivityNotFoundException) { Toast.makeText(this, "No app can open this file. Use Save or Share.", Toast.LENGTH_LONG).show() }
            }
            act("Share") { try { startActivity(Intent.createChooser(Outbox.shareIntent(f), "Share " + f.name)) } catch (_: Exception) {} }
            act("Save…") { startActivity(Intent(this, OutboxActivity::class.java)) }
            card.addView(acts, Ui.lp(top = 8, c = this))
            if (Outbox.isImage(f.name) || Outbox.isVideo(f.name)) { thumb(f, iv) { glyph.visibility = View.GONE; iv.visibility = View.VISIBLE } }
        }
        val wrap = FrameLayout(this).apply { setPadding(0, dp(6), dp(24), dp(6)) }
        wrap.addView(card)
        return wrap
    }

    /** Decodes a small preview off the main thread. */
    private fun thumb(f: File, iv: ImageView, ok: () -> Unit = {}) {
        thread {
            val bmp: Bitmap? = try {
                if (Outbox.isVideo(f.name)) {
                    val r = MediaMetadataRetriever()
                    try { r.setDataSource(f.path); r.getFrameAtTime(0) } finally { try { r.release() } catch (_: Exception) {} }
                } else {
                    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(f.path, o)
                    var s = 1
                    while (o.outWidth / (s * 2) >= 300 && o.outHeight / (s * 2) >= 300) s *= 2
                    BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = s })
                }
            } catch (_: Throwable) { null }
            if (bmp != null) runOnUiThread { iv.setImageBitmap(bmp); ok() }
        }
    }

    // ---------- input ----------
    private fun roundBtn(label: String, desc: String, sp: Float = 18f, onClick: () -> Unit) = TextView(this).apply {
        text = label; textSize = sp; setTextColor(Ui.TEXT); gravity = Gravity.CENTER
        background = Ui.ripple(Ui.round(Ui.SURFACE2, 22, this@ChatActivity, Ui.BORDER))
        contentDescription = desc; isClickable = true
        setOnClickListener { Ui.tap(this); onClick() }
    }

    private fun send() {
        if (ChatSession.busy) { Toast.makeText(this, "Claude is still working. Wait, or tap Stop.", Toast.LENGTH_SHORT).show(); return }
        val t = input.text.toString().trim()
        if (t.isEmpty() && pending.isEmpty()) return
        ChatSession.send(this, t, pending.toList())
        pending.clear(); renderAttach()
        input.setText("")
        Config.put(this, "chat_draft", "")
        scrollDown(true)
    }

    private fun attachMenu() {
        Ui.sheet(this, "Attach") { box, close ->
            box.addView(Ui.navRow(this, "▣", "Photos and videos", "Pick from your gallery") { close(); pick(true) }, Ui.lp())
            box.addView(Ui.navRow(this, "⧉", "Files, ZIPs and anything else", "Documents, archives, APKs, audio") { close(); pick(false) }, Ui.lp())
        }.show()
    }

    private fun pick(media: Boolean) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            if (media) { type = "*/*"; putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*")) } else type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        try { startActivityForResult(i, if (media) REQ_MEDIA else REQ_FILE) } catch (_: Exception) { Toast.makeText(this, "No file picker available on this phone", Toast.LENGTH_LONG).show() }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if ((requestCode != REQ_MEDIA && requestCode != REQ_FILE) || resultCode != RESULT_OK || data == null) return
        val l = ArrayList<Uri>()
        data.clipData?.let { for (k in 0 until it.itemCount) l += it.getItemAt(k).uri }
        if (l.isEmpty()) data.data?.let { l += it }
        attach(l)
    }

    /** Copies picked files into /root/inbox, then shows them above the message box until sent. */
    private fun attach(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val cancel = AtomicBoolean(false)
        val status = Ui.text(this, "Copying…", 14f, Ui.DIM)
        val dlg = Ui.modal(this, "Attaching ${uris.size} file(s)", status, Ui.Btn("Cancel") { d -> cancel.set(true); d.dismiss() })
        dlg.setCancelable(false)
        dlg.show()
        val job = Transfer.Job(this, false, Transfer.Conflict.BOTH, cancel) { st ->
            runOnUiThread { status.text = "${st.files} done · ${Transfer.fmt(st.bytes)}\n${st.current}" }
        }
        thread {
            val paths = try { Transfer.importAttachments(job, uris, Outbox.INBOX_GUEST_DIR) } catch (e: Throwable) { job.fail("attach", e); emptyList() }
            runOnUiThread {
                try { dlg.dismiss() } catch (_: Exception) {}
                for (p in paths) pending.add(ChatSession.Att(p, Transfer.host(this, p)))
                renderAttach()
                if (job.st.failed > 0) Toast.makeText(this, "Failed: " + job.st.errors.firstOrNull(), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun renderAttach() {
        attachRow.removeAllViews()
        attachScroll.visibility = if (pending.isEmpty()) View.GONE else View.VISIBLE
        for (a in pending.toList()) {
            attachRow.addView(Ui.chip(this, Outbox.glyph(a.name) + " " + a.name.take(22) + "  ✕") { pending.remove(a); renderAttach() }, Ui.lp(-2, -2).apply { rightMargin = dp(6) })
        }
        refreshSend()
    }

    // ---------- menus ----------
    private fun menu() {
        Ui.sheet(this, "Chat") { box, close ->
            fun row(g: String, t: String, s: String = "", act: () -> Unit) = box.addView(Ui.navRow(this, g, t, s) { close(); act() }, Ui.lp())
            row("＋", "New chat", "Start a fresh conversation") {
                if (ChatSession.items.isEmpty()) return@row
                Ui.confirm(this, "Start a new chat?", "The current conversation stays saved under Saved chats.", "New chat") {
                    ChatSession.begin(this, "new", null, null); pending.clear(); renderAttach()
                }
            }
            row("⧉", "New tab", "Run another Claude Code chat side by side") { newTabViaShell() }
            row("↓", "Outbox", "Files Claude sent to your phone") { startActivity(Intent(this, OutboxActivity::class.java)) }
            row("⇅", "Saved chats", "Open an earlier conversation") { startActivity(Intent(this, ChatsActivity::class.java)) }
            row("⌨", "Switch to terminal", "Continue this chat in the raw Claude Code terminal") { toTerminal() }
            row("⚙", "Settings") { startActivity(Intent(this, SettingsActivity::class.java)) }
        }.show()
    }

    /** New tab: go to the shell, let it boot Claude Code there, and open the tab when it is ready (see MainActivity.startNewTab). */
    private fun newTabViaShell() {
        if (ChatSession.tabs.size >= ChatSession.MAX_TABS) {
            Toast.makeText(this, "Up to ${ChatSession.MAX_TABS} tabs", Toast.LENGTH_SHORT).show(); return
        }
        Config.put(this, "chat_draft", input.text.toString())
        Pending.newTab = true
        finish()
    }

    /** Hands this conversation to the terminal version of Claude Code (same session id, so nothing is lost). */
    private fun toTerminal() {
        val id = ChatSession.sessionId
        ChatSession.stop()
        Pending.terminal = true
        if (id != null) Pending.resumeId = id else Pending.claude = true
        finish()
    }
}
