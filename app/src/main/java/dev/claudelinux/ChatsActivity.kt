package dev.claudelinux

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.text.Editable
import android.text.TextWatcher
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/** Set by ChatsActivity, picked up by MainActivity: open this saved chat with `claude --resume <id>`. */
object Pending {
    @Volatile var resumeId: String? = null
    /** (tab title, bash command) to run in a new terminal tab; set by Developer tools. */
    @Volatile var shell: Pair<String, String>? = null
    /** Ask the main screen to re-check what to show (set after switching Linux systems). */
    @Volatile var reroute = false
    /** Start a new Claude Code session in the current starting folder (set by Projects). */
    @Volatile var claude = false
    /** Open the next Claude Code session in the raw terminal instead of the chat screen. */
    @Volatile var terminal = false
    /** Open a new chat tab through the start-up shell: the shell boots Claude Code, then the tab opens ready to talk (set by the chat's + button). */
    @Volatile var newTab = false
}

/**
 * Lists the chats Claude Code saved inside Linux (/root/.claude/projects/<folder>/<id>.jsonl),
 * exports them to a phone file (.jsonl to re-import, .md to read, .zip for everything)
 * and imports them back so a chat can be continued later, even after a Linux reset.
 */
class ChatsActivity : Activity() {
    private class Chat(val file: File, val id: String, val title: String, val time: Long)

    private lateinit var listBox: LinearLayout
    private lateinit var status: TextView
    private var exportSrc: File? = null
    private var exportMode = "jsonl"
    private var chats: List<Chat> = emptyList()
    private lateinit var search: EditText
    /** Chat titles keyed by file path; reused while a file is unchanged so reopening this screen stays instant. */
    private val titleCache = ConcurrentHashMap<String, Pair<Long, String>>()
    @Volatile private var loadGen = 0

    private fun dp(v: Int) = Ui.dp(this, v)
    private fun toast(t: String) = runOnUiThread { Toast.makeText(this, t, Toast.LENGTH_LONG).show() }

    private fun projectsDir() = File(Linux.rootfs(this), "root/.claude/projects")
    /** Claude Code names a project folder after its path with every non-alphanumeric character turned into "-". */
    private fun encode(p: String) = p.replace(Regex("[^A-Za-z0-9]"), "-")
    private fun curProjectDir() = File(projectsDir(), encode(Config.workDir(this)))

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG) }

        root.addView(Ui.header(this, "Chats", "Export, import and continue later") { finish() }.first, Ui.lp())

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(4), dp(16), dp(24)) }

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(Ui.primary(this, "Import chat…") { pickImport() }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6) })
        actions.addView(Ui.ghost(this, "Export all (.zip)") { startExportAll() }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(6) })
        col.addView(actions, Ui.lp(top = 8, c = this))

        search = Ui.input(this, "", "Search chats…", plain = true)
        Ui.show(search, false)
        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { renderList() }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        col.addView(search, Ui.lp(top = 14, c = this))
        status = Ui.text(this, "", 12.5f, Ui.DIM)
        col.addView(status, Ui.lp(top = 12, c = this))
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(listBox, Ui.lp(top = 6, c = this))
        col.addView(Ui.text(this,
            "Chats are stored by Claude Code inside Linux, so \"Reset / change Linux\" deletes them. Export first. " +
                "To continue later: Import the .jsonl file (or the .zip), then tap the chat and choose Continue.",
            11.5f, Ui.DIM).apply { setLineSpacing(0f, 1.1f) }, Ui.lp(top = 16, c = this))

        root.addView(ScrollView(this).apply {
            isFillViewport = true; isVerticalScrollBarEnabled = false
            addView(col, ViewGroup.LayoutParams(-1, -2))
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    override fun onResume() { super.onResume(); load() }

    // ---------- reading chats ----------
    private fun textOf(c: Any?): String = when (c) {
        is String -> c
        is JSONArray -> buildString {
            for (i in 0 until c.length()) {
                val b = c.optJSONObject(i) ?: continue
                if (b.optString("type") == "text") append(b.optString("text")).append("\n")
            }
        }
        else -> ""
    }

    private fun titleOf(f: File): String {
        try {
            f.bufferedReader().useLines { seq ->
                for (line in seq.take(400)) {
                    if (line.length > 200_000 || !line.contains("\"user\"")) continue
                    try {
                        val o = JSONObject(line)
                        if (o.optString("type") != "user" || o.optBoolean("isMeta")) continue
                        val t = textOf(o.optJSONObject("message")?.opt("content")).trim()
                        if (t.isNotEmpty() && !t.startsWith("<")) return t.replace(Regex("\\s+"), " ").take(70)
                    } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {}
        return ""
    }

    private fun load() {
        if (!Linux.extracted(this)) { status.text = "Finish setup first. No Linux installed yet."; return }
        if (chats.isEmpty()) status.text = "Loading…"
        val gen = ++loadGen
        thread {
            val out = mutableListOf<Chat>()
            projectsDir().listFiles()?.forEach { d ->
                if (d.isDirectory) d.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }?.forEach { f ->
                    val len = f.length()
                    if (len > 0) {
                        val stamp = f.lastModified() xor len
                        val hit = titleCache[f.absolutePath]
                        val t = if (hit != null && hit.first == stamp) hit.second
                        else titleOf(f).also { titleCache[f.absolutePath] = Pair(stamp, it) }
                        if (t.isNotEmpty()) out += Chat(f, f.name.removeSuffix(".jsonl"), t, f.lastModified())
                    }
                }
            }
            out.sortByDescending { it.time }
            runOnUiThread { if (gen == loadGen && !isFinishing) render(out) }
        }
    }

    private fun size(n: Long) = if (n >= 1_048_576) "%.1f MB".format(n / 1_048_576.0) else "${maxOf(1L, n / 1024)} KB"

    private fun render(list: List<Chat>) {
        chats = list
        Ui.show(search, list.size >= 6)
        renderList()
    }

    private fun renderList() {
        listBox.removeAllViews()
        val q = search.text.toString().trim()
        val list = if (q.isEmpty() || search.visibility != View.VISIBLE) chats else chats.filter { it.title.contains(q, ignoreCase = true) }
        status.text = when {
            chats.isEmpty() -> "No saved chats yet. Chats appear here after you talk to Claude."
            list.isEmpty() -> "No chat matches \"$q\""
            q.isNotEmpty() -> "${list.size} of ${chats.size} chats"
            else -> "${list.size} saved chat${if (list.size == 1) "" else "s"}"
        }
        val fmt = SimpleDateFormat("d MMM yyyy, HH:mm", Locale.getDefault())
        val cur = encode(Config.workDir(this))
        for (c in list) {
            val other = if (c.file.parentFile?.name != cur) "  ·  other folder" else ""
            listBox.addView(Ui.navRow(this, "›_", c.title, fmt.format(Date(c.time)) + "  ·  " + size(c.file.length()) + other, chevron = true) { chatMenu(c) }, Ui.lp())
        }
    }

    private fun chatMenu(c: Chat) {
        Ui.sheet(this, c.title.take(40)) { box, close ->
            box.addView(Ui.navRow(this, "↺", "Continue this chat", "Opens a new session with claude --resume") { close(); resume(c) }, Ui.lp())
            box.addView(Ui.navRow(this, "⇪", "Export to a file (.jsonl)", "Import it later to continue the chat") { close(); startExport(c, "jsonl") }, Ui.lp())
            box.addView(Ui.navRow(this, "☰", "Export as readable text (.md)", "To read or share. Cannot be continued.") { close(); startExport(c, "md") }, Ui.lp())
            box.addView(Ui.navRow(this, "✕", "Delete this chat", danger = true) {
                close()
                Ui.confirm(this, "Delete chat?", c.title, "Delete", danger = true) {
                    if (!c.file.delete()) toast("Could not delete this chat")
                    titleCache.remove(c.file.absolutePath); load()
                }
            }, Ui.lp())
        }.show()
    }

    private fun resume(c: Chat) {
        if (!Linux.ready(this)) { toast("Finish setup first"); return }
        thread {
            try {
                val dir = curProjectDir()
                // Claude only finds a chat in the project folder of the folder it starts in, so copy it there if needed.
                val id = if (c.file.parentFile?.name == dir.name) c.id
                else c.file.inputStream().use { install(it, c.file.name, dir) } ?: throw Exception("Could not open this chat")
                Pending.resumeId = id
                runOnUiThread { finish() }
            } catch (e: Exception) { toast("Failed: ${e.message}") }
        }
    }

    // ---------- export ----------
    private fun startExport(c: Chat, mode: String) {
        exportSrc = c.file; exportMode = mode
        val base = c.title.take(30).replace(Regex("[^A-Za-z0-9]+"), "-").trim('-').ifEmpty { "chat" }
        val name = base + "-" + c.id.take(8) + if (mode == "md") ".md" else ".jsonl"
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (mode == "md") "text/markdown" else "application/octet-stream"
            putExtra(Intent.EXTRA_TITLE, name)
        }
        try { startActivityForResult(i, REQ_EXPORT) } catch (_: Exception) { toast("No file picker found on this phone") }
    }

    private fun startExportAll() {
        if (chats.isEmpty()) { toast("Nothing to export yet"); return }
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, "claude-chats-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".zip")
        }
        try { startActivityForResult(i, REQ_ALL) } catch (_: Exception) { toast("No file picker found on this phone") }
    }

    private fun toMarkdown(f: File): String {
        val sb = StringBuilder("# Claude Code chat\n\n")
        f.bufferedReader().useLines { seq ->
            for (l in seq) {
                if (l.length > 2_000_000) continue
                try {
                    val o = JSONObject(l)
                    val t = o.optString("type")
                    if ((t != "user" && t != "assistant") || o.optBoolean("isMeta")) continue
                    val txt = textOf(o.optJSONObject("message")?.opt("content")).trim()
                    if (txt.isEmpty() || (t == "user" && txt.startsWith("<"))) continue
                    sb.append(if (t == "user") "## You\n\n" else "## Claude\n\n").append(txt).append("\n\n")
                } catch (_: Exception) {}
            }
        }
        return sb.toString()
    }

    // ---------- import ----------
    private fun pickImport() {
        if (!Linux.extracted(this)) { toast("Finish setup first"); return }
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }
        try { startActivityForResult(i, REQ_IMPORT) } catch (_: Exception) { toast("No file picker found on this phone") }
    }

    /** Writes one chat into [dir] under a safe id (a new id if that one is taken), fixing the session id and folder inside it. Null if it is not a chat file. */
    private fun install(input: InputStream, fileName: String, dir: File): String? {
        dir.mkdirs()
        var id = fileName.removeSuffix(".jsonl").removeSuffix(".json")
        if (!Regex("[A-Za-z0-9-]{8,64}").matches(id) || File(dir, "$id.jsonl").exists()) id = UUID.randomUUID().toString()
        val out = File(dir, "$id.jsonl")
        val n = rewrite(input, out, id)
        if (n == 0) { out.delete(); return null }
        return id
    }

    private fun rewrite(input: InputStream, out: File, id: String): Int {
        val cwd = Config.workDir(this)
        var n = 0
        out.bufferedWriter().use { w ->
            input.bufferedReader().useLines { lines ->
                for (l in lines) {
                    if (l.isBlank()) continue
                    var line = l
                    try {
                        val o = JSONObject(l)
                        n++
                        var changed = false
                        if (o.has("sessionId")) { o.put("sessionId", id); changed = true }
                        if (o.has("cwd")) { o.put("cwd", cwd); changed = true }
                        if (changed) line = o.toString()
                    } catch (_: Exception) {}
                    w.write(line); w.newLine()
                }
            }
        }
        return n
    }

    private fun displayName(uri: android.net.Uri): String = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (_: Exception) { null } ?: "chat.jsonl"

    private fun importUri(uri: android.net.Uri) {
        thread {
            val tmp = File(cacheDir, "import.tmp")
            try {
                val name = displayName(uri)
                contentResolver.openInputStream(uri)!!.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
                val isZip = tmp.inputStream().use { it.read() == 'P'.code && it.read() == 'K'.code }
                val dir = curProjectDir()
                if (isZip) {
                    var n = 0
                    ZipInputStream(tmp.inputStream()).use { zis ->
                        var e: ZipEntry? = zis.nextEntry
                        while (e != null) {
                            if (!e.isDirectory && e.name.endsWith(".jsonl")) {
                                val keepOpen = object : FilterInputStream(zis) { override fun close() {} }
                                if (install(keepOpen, e.name.substringAfterLast('/'), dir) != null) n++
                            }
                            e = zis.nextEntry
                        }
                    }
                    toast(if (n == 0) "No chats found in that zip" else "Imported $n chat${if (n == 1) "" else "s"}")
                    runOnUiThread { load() }
                } else {
                    val id = tmp.inputStream().use { install(it, name, dir) }
                    if (id == null) { toast("That file is not a Claude Code chat (.jsonl)"); return@thread }
                    runOnUiThread {
                        load()
                        Ui.confirm(this, "Chat imported", "Continue this chat now in a new session?", "Continue") {
                            Pending.resumeId = id; finish()
                        }
                    }
                }
            } catch (e: Exception) {
                toast("Import failed: ${e.message}")
            } finally { tmp.delete() }
        }
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        when (requestCode) {
            REQ_EXPORT -> {
                val src = exportSrc ?: return
                val mode = exportMode
                thread {
                    try {
                        contentResolver.openOutputStream(uri, "wt")!!.use { o ->
                            if (mode == "md") o.write(toMarkdown(src).toByteArray()) else src.inputStream().use { it.copyTo(o) }
                        }
                        toast("Exported")
                    } catch (e: Exception) { toast("Export failed: ${e.message}") }
                }
            }
            REQ_ALL -> {
                val all = chats
                thread {
                    try {
                        ZipOutputStream(contentResolver.openOutputStream(uri, "wt")!!).use { z ->
                            val used = HashSet<String>()
                            for (c in all) {
                                var entry = "chats/${c.id}.jsonl"
                                var n = 2
                                while (!used.add(entry)) { entry = "chats/${c.id}-$n.jsonl"; n++ }
                                z.putNextEntry(ZipEntry(entry))
                                c.file.inputStream().use { it.copyTo(z) }
                                z.closeEntry()
                            }
                        }
                        toast("Exported ${all.size} chats")
                    } catch (e: Exception) { toast("Export failed: ${e.message}") }
                }
            }
            REQ_IMPORT -> importUri(uri)
        }
    }

    companion object {
        private const val REQ_EXPORT = 21
        private const val REQ_ALL = 22
        private const val REQ_IMPORT = 23
    }
}
