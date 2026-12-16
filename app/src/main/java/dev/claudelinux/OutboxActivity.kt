package dev.claudelinux

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Files Claude has sent to the phone (via the cc-send command). Preview, open, save, share or delete them. */
class OutboxActivity : Activity() {
    private companion object {
        const val REQ_SAVE_ONE = 301
        const val REQ_SAVE_ALL = 302
    }

    private lateinit var list: LinearLayout
    private lateinit var sub: TextView
    private val ui = Handler(Looper.getMainLooper())
    private var signature = ""
    private var pendingSave: File? = null

    private fun dp(v: Int) = Ui.dp(this, v)

    private val poll = object : Runnable {
        override fun run() { render(false); ui.postDelayed(this, 2000) }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG) }
        val h = Ui.header(this, "Outbox", "Files Claude sent to your phone") { finish() }
        sub = h.second
        root.addView(h.first, Ui.lp())
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(6), dp(16), dp(28)) }
        root.addView(ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(list) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    override fun onResume() { super.onResume(); render(true); ui.postDelayed(poll, 2000) }
    override fun onPause() { super.onPause(); ui.removeCallbacksAndMessages(null) }

    private fun render(force: Boolean) {
        val files = Outbox.list(this)
        val sig = files.joinToString("|") { it.name + ":" + it.length() + ":" + it.lastModified() }
        if (!force && sig == signature) return
        signature = sig
        list.removeAllViews()
        sub.text = if (files.isEmpty()) "Nothing yet" else "${files.size} file(s)"
        if (files.isEmpty()) {
            list.addView(Ui.text(this, "When Claude sends you an image, video, ZIP or any other file, it shows up here.\n\n" +
                "Ask it, for example: \"zip the project and send it to me\" or \"send me the screenshot\". " +
                "Claude uses the cc-send command for this; you can also run it yourself in a terminal tab:\n\n    cc-send /root/work/app.apk",
                13.5f, Ui.DIM).apply { setLineSpacing(0f, 1.2f) }, Ui.lp(top = 8, c = this))
            return
        }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(Ui.chip(this, "Save all to a folder…", selected = true) { saveAll() }, Ui.lp(-2, -2).apply { rightMargin = dp(8) })
        bar.addView(Ui.chip(this, "Clear all") {
            Ui.confirm(this, "Clear the Outbox?", "Deletes all ${files.size} file(s) from the Outbox. Copies you saved elsewhere are not touched.", "Clear", danger = true) {
                Outbox.list(this).forEach { it.delete() }; render(true)
            }
        })
        list.addView(bar, Ui.lp(top = 6, c = this))
        for (f in files) list.addView(row(f), Ui.lp(top = 10, c = this))
    }

    private fun row(f: File): View {
        val card = Ui.card(this)
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val thumb = FrameHolder(this)
        top.addView(thumb.view, LinearLayout.LayoutParams(dp(60), dp(60)))
        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        info.addView(Ui.text(this, f.name, 14.5f, Ui.TEXT, true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE })
        val ago = DateUtils.getRelativeTimeSpanString(f.lastModified(), System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
        info.addView(Ui.text(this, "${Transfer.fmt(f.length())} · $ago", 12f, Ui.DIM))
        top.addView(info, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(12) })
        card.addView(top, Ui.lp())

        val acts = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun act(label: String, danger: Boolean = false, go: () -> Unit) =
            acts.addView(Ui.chip(this, label, onClick = go).apply { if (danger) setTextColor(Ui.ERR) }, Ui.lp(-2, -2).apply { rightMargin = dp(6) })
        act("Open") { open(f) }
        act("Save") { saveOne(f) }
        act("Share") { share(f) }
        act("Delete", danger = true) { f.delete(); render(true) }
        card.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(acts) }, Ui.lp(top = 10, c = this))

        thumb.load(f)
        return card
    }

    /** Square preview: a decoded thumbnail for images and videos, a glyph for everything else. */
    private class FrameHolder(val a: Activity) {
        val img = ImageView(a).apply { scaleType = ImageView.ScaleType.CENTER_CROP; visibility = View.GONE; clipToOutline = true; background = Ui.round(Ui.SURFACE2, 10, a) }
        val glyph = TextView(a).apply { gravity = Gravity.CENTER; textSize = 26f; setTextColor(Ui.DIM); background = Ui.round(Ui.SURFACE2, 10, a, Ui.BORDER) }
        val view = android.widget.FrameLayout(a).apply { addView(glyph, -1, -1); addView(img, -1, -1) }

        fun load(f: File) {
            glyph.text = Outbox.glyph(f.name)
            val image = Outbox.isImage(f.name); val video = Outbox.isVideo(f.name)
            if (!image && !video) return
            thread {
                val bmp: Bitmap? = try {
                    if (image) {
                        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(f.path, o)
                        var s = 1
                        while (o.outWidth / (s * 2) >= 240 && o.outHeight / (s * 2) >= 240) s *= 2
                        BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = s })
                    } else {
                        val r = MediaMetadataRetriever()
                        try { r.setDataSource(f.path); r.getFrameAtTime(0) } finally { try { r.release() } catch (_: Exception) {} }
                    }
                } catch (_: Throwable) { null }
                if (bmp != null) a.runOnUiThread { img.setImageBitmap(bmp); img.visibility = View.VISIBLE }
            }
        }
    }

    // ---------- actions ----------
    private fun viewIntent(f: File, action: String): Intent {
        val u = Outbox.uri(f)
        return Intent(action).apply {
            setDataAndType(u, Outbox.mime(f.name))
            clipData = ClipData.newRawUri(f.name, u)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun open(f: File) {
        try { startActivity(viewIntent(f, Intent.ACTION_VIEW)) }
        catch (_: ActivityNotFoundException) { Toast.makeText(this, "No app on this phone can open this file. Use Save or Share.", Toast.LENGTH_LONG).show() }
    }

    private fun share(f: File) {
        val u = Outbox.uri(f)
        val i = Intent(Intent.ACTION_SEND).apply {
            type = Outbox.mime(f.name)
            putExtra(Intent.EXTRA_STREAM, u)
            clipData = ClipData.newRawUri(f.name, u)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try { startActivity(Intent.createChooser(i, "Share " + f.name)) } catch (_: Exception) { Toast.makeText(this, "Nothing to share with", Toast.LENGTH_SHORT).show() }
    }

    private fun saveOne(f: File) {
        pendingSave = f
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = Outbox.mime(f.name); putExtra(Intent.EXTRA_TITLE, f.name)
        }
        try { startActivityForResult(i, REQ_SAVE_ONE) } catch (_: Exception) { Toast.makeText(this, "No file picker available on this phone", Toast.LENGTH_LONG).show() }
    }

    private fun saveAll() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        try { startActivityForResult(i, REQ_SAVE_ALL) } catch (_: Exception) { Toast.makeText(this, "No file picker available on this phone", Toast.LENGTH_LONG).show() }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val u: Uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        when (requestCode) {
            REQ_SAVE_ONE -> {
                val f = pendingSave ?: return
                thread {
                    val ok = try {
                        contentResolver.openOutputStream(u, "wt")!!.use { o -> f.inputStream().use { it.copyTo(o) } }; true
                    } catch (_: Exception) { false }
                    runOnUiThread { Toast.makeText(this, if (ok) "Saved ${f.name}" else "Could not save ${f.name}", Toast.LENGTH_LONG).show() }
                }
            }
            REQ_SAVE_ALL -> {
                val names = Outbox.list(this).map { Outbox.GUEST_DIR + "/" + it.name }
                if (names.isEmpty()) return
                val job = Transfer.Job(this, false, Transfer.Conflict.BOTH, AtomicBoolean(false)) { }
                thread {
                    val st = try { Transfer.export(job, names, u) } catch (e: Throwable) { job.fail("save", e); job.st }
                    runOnUiThread {
                        Toast.makeText(this, "Saved ${st.files} file(s) · ${Transfer.fmt(st.bytes)}" + (if (st.failed > 0) " · ${st.failed} failed" else ""), Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }
}
