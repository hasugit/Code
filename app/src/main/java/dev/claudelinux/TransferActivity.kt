package dev.claudelinux

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Copy or move files/folders: phone -> Linux and Linux -> phone. */
class TransferActivity : Activity() {
    private companion object {
        const val REQ_DOCS = 101
        const val REQ_TREE_IN = 102
        const val REQ_TREE_OUT = 103
    }

    private var toLinux = true
    private var move = false
    private var conflict = Transfer.Conflict.BOTH
    private var linuxDest = "/root/work"
    private var linuxSel: List<String> = emptyList()
    private var busy = false
    private var result = ""
    private var resultOk = true
    private val cancel = AtomicBoolean(false)

    private lateinit var content: LinearLayout
    private var statusText: TextView? = null

    private fun dp(v: Int) = Ui.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        linuxDest = Config.get(this, "xfer_dest", "/root/work")
        toLinux = Config.get(this, "xfer_dir", "in") == "in"
        move = Config.getBool(this, "xfer_move", false)
        conflict = runCatching { Transfer.Conflict.valueOf(Config.get(this, "xfer_conflict", "BOTH")) }.getOrDefault(Transfer.Conflict.BOTH)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG) }
        root.addView(Ui.header(this, "Transfer files", "Phone ⇄ Linux, copy or move") { onBackPressed() }.first, Ui.lp())

        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(6), dp(16), dp(24)) }
        root.addView(ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(content) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        if (!Linux.extracted(this)) {
            Toast.makeText(this, "Install Linux first", Toast.LENGTH_LONG).show()
            finish(); return
        }
        render()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (busy) { Toast.makeText(this, "Transfer running. Tap Cancel first.", Toast.LENGTH_SHORT).show(); return }
        super.onBackPressed()
    }

    // ---------- UI ----------
    private fun lp(top: Int = 0) = Ui.lp(top = top, c = this)

    private fun chipRow(vararg chips: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        for (c in chips) addView(c, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
    }

    private fun label(s: String) = Ui.groupLabel(this, s)

    private fun lock(v: View): View { v.isEnabled = !busy; v.alpha = if (busy) 0.5f else 1f; return v }

    private fun render() {
        content.removeAllViews()
        statusText = null

        // direction
        content.addView(label("DIRECTION"))
        content.addView(chipRow(
            lock(Ui.chip(this, "Phone → Linux", toLinux) { if (!busy) { toLinux = true; Config.put(this, "xfer_dir", "in"); result = ""; render() } }),
            lock(Ui.chip(this, "Linux → Phone", !toLinux) { if (!busy) { toLinux = false; Config.put(this, "xfer_dir", "out"); result = ""; render() } })
        ), lp(6))

        // copy / move
        content.addView(label("ACTION"), lp(16))
        content.addView(chipRow(
            lock(Ui.chip(this, "Copy", !move) { if (!busy) { move = false; Config.putBool(this, "xfer_move", false); render() } }),
            lock(Ui.chip(this, "Move (delete original)", move) { if (!busy) { move = true; Config.putBool(this, "xfer_move", true); render() } })
        ), lp(6))

        // conflicts
        content.addView(label("IF A FILE ALREADY EXISTS"), lp(16))
        fun cc(name: String, v: Transfer.Conflict) =
            lock(Ui.chip(this, name, conflict == v) { if (!busy) { conflict = v; Config.put(this, "xfer_conflict", v.name); render() } })
        content.addView(chipRow(cc("Keep both", Transfer.Conflict.BOTH), cc("Overwrite", Transfer.Conflict.OVERWRITE), cc("Skip", Transfer.Conflict.SKIP)), lp(6))

        // direction-specific card
        val card = Ui.card(this)
        if (toLinux) buildImportCard(card) else buildExportCard(card)
        content.addView(card, lp(20))

        // status / result
        if (busy) {
            val st = Ui.card(this)
            statusText = Ui.text(this, "Starting…", 13f, Ui.TEXT)
            st.addView(statusText)
            val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                isIndeterminate = true
                indeterminateDrawable.setColorFilter(Ui.ACCENT, android.graphics.PorterDuff.Mode.SRC_IN)
            }
            st.addView(pb, Ui.lp(top = 12, c = this))
            st.addView(Ui.ghost(this, "Cancel") { cancel.set(true); statusText?.text = "Cancelling…" }, Ui.lp(top = 12, c = this))
            content.addView(st, lp(16))
        } else if (result.isNotEmpty()) {
            val st = Ui.card(this)
            st.addView(Ui.text(this, result, 13f, if (resultOk) Ui.OK else Ui.WARN))
            content.addView(st, lp(16))
        }

        val hint = if (toLinux)
            "Files land in the Linux folder above. Claude Code sees them right away.\n\nAndroid won't let apps open the top level of Download or of internal storage as a folder. Open a subfolder, or pick files instead."
        else
            "Pick the Linux files or folders, then a phone folder to put them in. In the phone picker use \"Create new folder\" if you want a fresh one.\n\nAndroid blocks the top level of Download and internal storage, so choose or create a subfolder."
        content.addView(Ui.text(this, hint, 12f, Ui.DIM).apply { setLineSpacing(0f, 1.15f) }, lp(16))
    }

    private fun primaryBtn(text: String, on: () -> Unit): Button = Ui.primary(this, text) { if (!busy) on() }.also { lock(it) }
    private fun ghostBtn(text: String, on: () -> Unit): Button = Ui.ghost(this, text) { if (!busy) on() }.also { lock(it) }

    private fun buildImportCard(card: LinearLayout) {
        card.addView(Ui.text(this, "Save into (Linux folder)", 12f, Ui.DIM))
        card.addView(Ui.text(this, linuxDest, 15f, Ui.TEXT, true).apply { typeface = android.graphics.Typeface.MONOSPACE }, lp(4))
        card.addView(ghostBtn("Change folder…") {
            LinuxPicker.pick(this, linuxDest, false, "Linux destination") { l ->
                linuxDest = l.first(); Config.put(this, "xfer_dest", linuxDest); render()
            }
        }, lp(10))
        card.addView(primaryBtn("Pick files…") { pickDocs() }, lp(18))
        card.addView(ghostBtn("Pick a folder…") { pickTree(REQ_TREE_IN) }, lp(10))
    }

    private fun buildExportCard(card: LinearLayout) {
        card.addView(Ui.text(this, "From Linux", 12f, Ui.DIM))
        val sel = if (linuxSel.isEmpty()) "Nothing selected" else
            "${linuxSel.size} selected\n" + linuxSel.take(4).joinToString("\n") + (if (linuxSel.size > 4) "\n…" else "")
        card.addView(Ui.text(this, sel, 14f, if (linuxSel.isEmpty()) Ui.DIM else Ui.TEXT).apply {
            typeface = android.graphics.Typeface.MONOSPACE
        }, lp(4))
        card.addView(ghostBtn("Choose files / folders…") {
            val start = linuxSel.firstOrNull()?.let { s -> s.substringBeforeLast('/', "").ifEmpty { "/" } } ?: Config.get(this, "xfer_from", "/root/work")
            LinuxPicker.pick(this, start, true, "Select from Linux") { l ->
                linuxSel = l
                l.firstOrNull()?.let { f -> Config.put(this, "xfer_from", f.substringBeforeLast('/', "").ifEmpty { "/" }) }
                render()
            }
        }, lp(10))
        val go = primaryBtn(if (move) "Move to phone folder…" else "Copy to phone folder…") {
            if (linuxSel.isEmpty()) Toast.makeText(this, "Choose something from Linux first", Toast.LENGTH_SHORT).show()
            else pickTree(REQ_TREE_OUT)
        }
        if (linuxSel.isEmpty()) go.alpha = 0.5f
        card.addView(go, lp(18))
    }

    // ---------- pickers ----------
    private fun pickDocs() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        try { startActivityForResult(i, REQ_DOCS) } catch (_: Exception) { noPicker() }
    }

    private fun pickTree(req: Int) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        try { startActivityForResult(i, req) } catch (_: Exception) { noPicker() }
    }

    private fun noPicker() = Toast.makeText(this, "No file picker available on this phone", Toast.LENGTH_LONG).show()

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        when (requestCode) {
            REQ_DOCS -> {
                val l = ArrayList<Uri>()
                data.clipData?.let { for (k in 0 until it.itemCount) l += it.getItemAt(k).uri }
                if (l.isEmpty()) data.data?.let { l += it }
                if (l.isNotEmpty()) startTransfer(l, null, null)
            }
            REQ_TREE_IN -> data.data?.let { startTransfer(emptyList(), it, null) }
            REQ_TREE_OUT -> data.data?.let { startTransfer(emptyList(), null, it) }
        }
    }

    // ---------- run ----------
    /** Exactly one of docs / importTree / exportTree is used. */
    private fun startTransfer(docs: List<Uri>, importTree: Uri?, exportTree: Uri?) {
        if (busy) return
        busy = true; result = ""; cancel.set(false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        render()
        val job = Transfer.Job(this, move, conflict, cancel) { st ->
            runOnUiThread {
                statusText?.text = "${st.files} file(s) · ${Transfer.fmt(st.bytes)}\n${st.current}"
            }
        }
        val paths = linuxSel
        val dest = linuxDest
        thread {
            val st = try {
                when {
                    exportTree != null -> Transfer.export(job, paths, exportTree)
                    importTree != null -> Transfer.importTree(job, importTree, dest)
                    else -> Transfer.importDocs(job, docs, dest)
                }
            } catch (e: Throwable) { job.fail("transfer", e); job.st }
            runOnUiThread { done(st, exportTree != null) }
        }
    }

    private fun done(st: Transfer.Stats, exported: Boolean) {
        busy = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val sb = StringBuilder()
        sb.append(if (move) "Moved " else "Copied ").append(st.files).append(" file(s) · ").append(Transfer.fmt(st.bytes))
        if (st.cancelled) sb.append("\nCancelled.")
        if (st.skipped > 0) sb.append("\nSkipped ${st.skipped} (already there, or not a regular file)")
        if (st.keptOriginals > 0) sb.append("\n${st.keptOriginals} original(s) could not be deleted")
        if (st.failed > 0) {
            sb.append("\nFailed ${st.failed}:")
            for (e in st.errors) sb.append("\n• ").append(e)
        }
        result = sb.toString()
        resultOk = st.failed == 0 && st.keptOriginals == 0
        if (exported && move) linuxSel = linuxSel.filter { Transfer.host(this, it).exists() }
        render()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (busy) cancel.set(true)
    }
}
