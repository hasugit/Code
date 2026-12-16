package dev.claudelinux

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/** What "Copy" and "Cut" remember, so you can paste in another folder or even the other storage. */
object FsClip {
    var root: GuestFs.Root? = null
    var paths: List<String> = emptyList()
    var move = false
    fun clear() { root = null; paths = emptyList() }
}

/**
 * Workspace file manager: browse, create, edit, rename, copy, move and delete files directly in the
 * Linux system or in the phone's shared storage. Extras: "root" = "linux" | "phone", "path" = start folder.
 */
class FilesActivity : Activity() {
    private lateinit var root: GuestFs.Root
    private var cwd = "/"
    private var all: List<GuestFs.Entry> = emptyList()
    private var shown: List<GuestFs.Entry> = emptyList()
    private var filter = ""
    private var showHidden = false
    private val selected = LinkedHashSet<String>()
    private var busy = false

    private lateinit var headerSub: TextView
    private lateinit var headerTitle: TextView
    private lateinit var crumbs: LinearLayout
    private lateinit var crumbScroll: HorizontalScrollView
    private lateinit var searchBox: EditText
    private lateinit var status: TextView
    private lateinit var pasteBar: LinearLayout
    private lateinit var pasteText: TextView
    private lateinit var selBar: LinearLayout
    private lateinit var selText: TextView
    private lateinit var list: ListView
    private lateinit var empty: LinearLayout
    private lateinit var emptyTitle: TextView
    private lateinit var emptyBody: TextView
    private lateinit var emptyBtn: TextView
    private val adapter = Rows()
    private val dateFmt = SimpleDateFormat("d MMM yyyy, HH:mm", Locale.getDefault())

    private fun dp(v: Int) = Ui.dp(this, v)

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        root = GuestFs.rootFor(this, intent.getStringExtra("root"))
        cwd = GuestFs.norm(intent.getStringExtra("path") ?: "/")
        showHidden = Config.getBool(this, "ws_hidden", false)

        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG) }
        val (hdr, sub) = Ui.header(this, root.label, "") { goUp() }
        headerSub = sub
        headerTitle = (hdr.getChildAt(1) as LinearLayout).getChildAt(0) as TextView
        headerTitle.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        hdr.addView(headBtn("⌕") { toggleSearch() })
        hdr.addView(headBtn("＋") { newMenu() })
        hdr.addView(headBtn("⋮") { folderMenu() })
        page.addView(hdr, Ui.lp())

        crumbs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, dp(14), dp(6)) }
        crumbScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(crumbs) }
        page.addView(crumbScroll, Ui.lp())

        searchBox = Ui.input(this, "", "Filter this folder…").apply {
            visibility = View.GONE
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(e: Editable?) { filter = e?.toString()?.trim() ?: ""; applyFilter() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        page.addView(searchBox, Ui.lp(top = 0, c = this).apply { leftMargin = dp(14); rightMargin = dp(14); bottomMargin = dp(6) })

        status = Ui.text(this, "", 12.5f, Ui.WARN).apply { visibility = View.GONE; setPadding(dp(18), 0, dp(18), dp(4)) }
        page.addView(status, Ui.lp())

        pasteBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE
            background = Ui.round(Ui.ACCENT_SOFT, 14, this@FilesActivity, Ui.ACCENT)
            setPadding(dp(14), dp(6), dp(8), dp(6))
        }
        pasteText = Ui.text(this, "", 13f, Ui.TEXT).apply { maxLines = 2 }
        pasteBar.addView(pasteText, LinearLayout.LayoutParams(0, -2, 1f))
        pasteBar.addView(Ui.chip(this, "Paste here", selected = true) { paste() }, Ui.lp(-2, -2).apply { leftMargin = dp(8) })
        pasteBar.addView(headBtn("✕") { FsClip.clear(); refreshBars() })
        page.addView(pasteBar, Ui.lp().apply { leftMargin = dp(12); rightMargin = dp(12); bottomMargin = dp(6) })

        val body = android.widget.FrameLayout(this)
        list = ListView(this).apply {
            divider = null; selector = android.graphics.drawable.ColorDrawable(0)
            setPadding(dp(8), 0, dp(8), dp(12)); clipToPadding = false
            adapter = this@FilesActivity.adapter
            isVerticalScrollBarEnabled = false
        }
        body.addView(list, android.widget.FrameLayout.LayoutParams(-1, -1))
        empty = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(32), dp(24), dp(32), dp(24)); visibility = View.GONE }
        emptyTitle = Ui.text(this, "", 17f, Ui.TEXT, true).apply { gravity = Gravity.CENTER }
        emptyBody = Ui.text(this, "", 13.5f, Ui.DIM).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.15f) }
        emptyBtn = Ui.chip(this, "", selected = true) {}.apply { visibility = View.GONE }
        empty.addView(emptyTitle, Ui.lp()); empty.addView(emptyBody, Ui.lp(top = 8, c = this))
        empty.addView(emptyBtn, Ui.lp(-2, -2, top = 16, c = this))
        body.addView(empty, android.widget.FrameLayout.LayoutParams(-1, -1))
        page.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))

        selBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE
            setBackgroundColor(Ui.SURFACE); setPadding(dp(14), dp(8), dp(10), dp(10))
        }
        selText = Ui.text(this, "", 14f, Ui.TEXT, true)
        selBar.addView(selText, LinearLayout.LayoutParams(0, -2, 1f))
        fun sb(l: String, danger: Boolean = false, f: () -> Unit) =
            selBar.addView(Ui.chip(this, l) { f() }.apply { if (danger) setTextColor(Ui.ERR) }, Ui.lp(-2, -2).apply { leftMargin = dp(6) })
        sb("Copy") { clipSelected(false) }
        sb("Cut") { clipSelected(true) }
        sb("Delete", danger = true) { deleteMany(selected.toList()) }
        sb("✕") { clearSelection() }
        page.addView(Ui.divider(this), Ui.lp(h = 1))
        page.addView(selBar, Ui.lp())
        setContentView(page)
    }

    private fun headBtn(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label; textSize = 20f; setTextColor(Ui.TEXT); gravity = Gravity.CENTER
        minWidth = dp(42); minHeight = dp(40)
        background = Ui.ripple(Ui.round(android.graphics.Color.TRANSPARENT, 20, this@FilesActivity))
        isClickable = true
        setOnClickListener { Ui.tap(this); onClick() }
    }

    override fun onResume() { super.onResume(); reload() }

    override fun onBackPressed() {
        when {
            selected.isNotEmpty() -> clearSelection()
            searchBox.visibility == View.VISIBLE -> toggleSearch()
            cwd != "/" -> { cwd = GuestFs.parent(cwd); reload() }
            else -> super.onBackPressed()
        }
    }

    private fun goUp() = onBackPressed()

    private fun toast(t: String) = runOnUiThread { Toast.makeText(this, t, Toast.LENGTH_LONG).show() }

    // ---------- loading ----------
    private fun gate(): Boolean {
        if (root.id == "phone" && !Linux.storageGranted(this)) {
            showEmpty("Allow file access", "Android asks you once to let this app read and write the shared storage (Downloads, Documents, DCIM and the rest).", "Allow access") { requestStorage() }
            return true
        }
        if (root.id == "linux" && !Linux.extracted(this)) {
            showEmpty("Linux is not installed yet", "Finish the first-run setup on the Console screen, then come back.", null) {}
            return true
        }
        return false
    }

    private fun requestStorage() {
        if (Build.VERSION.SDK_INT >= 30) {
            val i = try { Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")) }
            catch (_: Exception) { Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION) }
            try { startActivity(i) } catch (_: Exception) { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
        } else {
            requestPermissions(arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE, android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 8)
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res); reload()
    }

    private fun showEmpty(title: String, body: String, btn: String?, act: () -> Unit) {
        list.visibility = View.GONE; empty.visibility = View.VISIBLE
        emptyTitle.text = title; emptyBody.text = body
        if (btn != null) { emptyBtn.visibility = View.VISIBLE; emptyBtn.text = btn; emptyBtn.setOnClickListener { act() } } else emptyBtn.visibility = View.GONE
    }

    private fun reload() {
        refreshHeader()
        if (gate()) { refreshBars(); return }
        try {
            // A path that no longer exists (deleted elsewhere) falls back to the nearest folder that does.
            while (cwd != "/" && !(try { GuestFs.resolve(root, cwd).file.isDirectory } catch (_: Exception) { false })) cwd = GuestFs.parent(cwd)
            all = GuestFs.list(root, cwd)
            selected.retainAll(all.map { it.vpath }.toSet())
            applyFilter()
        } catch (e: Exception) {
            all = emptyList(); shown = emptyList(); adapter.notifyDataSetChanged()
            showEmpty("Cannot open this folder", e.message ?: "Unknown error", null) {}
        }
        refreshHeader(); refreshBars()
    }

    private fun applyFilter() {
        val f = filter.lowercase()
        shown = all.filter { (showHidden || !it.name.startsWith(".")) && (f.isEmpty() || it.name.lowercase().contains(f)) }
        adapter.notifyDataSetChanged()
        if (shown.isEmpty()) {
            val hiddenCount = all.count { it.name.startsWith(".") }
            showEmpty(if (f.isNotEmpty()) "No match" else "This folder is empty",
                if (f.isNotEmpty()) "Nothing here matches \"$filter\"." else if (!showHidden && hiddenCount > 0) "$hiddenCount hidden item${if (hiddenCount == 1) "" else "s"}. Turn on Show hidden files in the ⋮ menu." else "Tap ＋ to create a file or a folder, or paste something here.",
                null) {}
        } else { empty.visibility = View.GONE; list.visibility = View.VISIBLE }
    }

    private fun refreshHeader() {
        headerSub.visibility = View.VISIBLE
        headerSub.text = root.display(cwd)
        headerTitle.text = if (cwd == "/") root.label else GuestFs.nameOf(cwd)
        crumbs.removeAllViews()
        fun crumb(label: String, path: String, last: Boolean) {
            crumbs.addView(Ui.chip(this, label, selected = last, mono = true) { cwd = path; reload() }.apply { minHeight = dp(32); textSize = 12f }, Ui.lp(-2, -2).apply { rightMargin = dp(5) })
        }
        crumb(if (root.prefix.isEmpty()) "/" else "sdcard", "/", cwd == "/")
        var p = ""
        val parts = cwd.split('/').filter { it.isNotEmpty() }
        parts.forEachIndexed { i, s -> p += "/$s"; crumb(s, p, i == parts.size - 1) }
        crumbScroll.post { crumbScroll.fullScroll(View.FOCUS_RIGHT) }
    }

    private fun refreshBars() {
        val clip = FsClip.paths
        if (clip.isNotEmpty() && FsClip.root != null) {
            pasteBar.visibility = View.VISIBLE
            pasteText.text = "${clip.size} item${if (clip.size == 1) "" else "s"} ${if (FsClip.move) "cut" else "copied"} · ${FsClip.root?.label}"
        } else pasteBar.visibility = View.GONE
        if (selected.isNotEmpty()) { selBar.visibility = View.VISIBLE; selText.text = "${selected.size} selected" } else selBar.visibility = View.GONE
    }

    private fun toggleSearch() {
        if (searchBox.visibility == View.VISIBLE) { searchBox.setText(""); searchBox.visibility = View.GONE; filter = ""; applyFilter() }
        else { searchBox.visibility = View.VISIBLE; searchBox.requestFocus() }
    }

    private fun clearSelection() { selected.clear(); adapter.notifyDataSetChanged(); refreshBars() }

    // ---------- list rows ----------
    private inner class H(val row: LinearLayout, val tile: TextView, val name: TextView, val sub: TextView, val more: TextView)

    private inner class Rows : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(i: Int) = shown[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, v: View?, parent: ViewGroup?): View {
            val h = (v?.tag as? H) ?: build()
            val e = shown[i]
            val sel = e.vpath in selected
            h.name.text = e.name
            h.name.setTextColor(if (e.broken) Ui.ERR else Ui.TEXT)
            h.sub.text = subtitle(e)
            h.tile.text = when {
                sel -> "✓"
                e.isLink && e.broken -> "!"
                e.isLink -> "↪"
                e.isDir -> "▣"
                (e.mode and 0x49) != 0 && root.id == "linux" -> "›_"
                else -> "▤"
            }
            h.tile.setTextColor(if (sel) android.graphics.Color.WHITE else if (e.isDir) Ui.ACCENT else Ui.DIM)
            h.tile.background = Ui.round(if (sel) Ui.ACCENT else if (e.isDir) Ui.ACCENT_SOFT else Ui.SURFACE2, 12, this@FilesActivity)
            h.row.background = Ui.ripple(Ui.round(if (sel) Ui.ACCENT_SOFT else android.graphics.Color.TRANSPARENT, 14, this@FilesActivity))
            h.row.setOnClickListener { rowTap(e) }
            h.row.setOnLongClickListener { Ui.tap(h.row); toggleSelect(e); true }
            h.more.setOnClickListener { Ui.tap(h.more); itemMenu(e) }
            h.more.visibility = if (selected.isNotEmpty()) View.INVISIBLE else View.VISIBLE
            return h.row
        }

        private fun build(): H {
            val row = LinearLayout(this@FilesActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(7), dp(2), dp(7)); minimumHeight = dp(58)
                layoutParams = ViewGroup.LayoutParams(-1, -2)
            }
            val tile = TextView(this@FilesActivity).apply {
                textSize = 15f; gravity = Gravity.CENTER; setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
            }
            row.addView(tile, LinearLayout.LayoutParams(dp(38), dp(38)).apply { rightMargin = dp(12) })
            val col = LinearLayout(this@FilesActivity).apply { orientation = LinearLayout.VERTICAL }
            val name = Ui.text(this@FilesActivity, "", 14.5f, Ui.TEXT).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }
            val sub = Ui.text(this@FilesActivity, "", 11.5f, Ui.DIM).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
            col.addView(name); col.addView(sub)
            row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            val more = TextView(this@FilesActivity).apply { text = "⋮"; textSize = 20f; setTextColor(Ui.DIM); gravity = Gravity.CENTER; isClickable = true }
            row.addView(more, LinearLayout.LayoutParams(dp(44), dp(44)))
            val h = H(row, tile, name, sub, more)
            row.tag = h
            return h
        }
    }

    private fun subtitle(e: GuestFs.Entry): String {
        val bits = ArrayList<String>()
        if (e.isLink) bits += "→ ${e.linkTarget ?: "?"}" + if (e.broken) " (missing)" else ""
        else {
            if (!e.isDir) bits += Transfer.fmt(e.size)
            bits += dateFmt.format(Date(e.modified))
            if (root.id == "linux") bits += GuestFs.modeText(e.mode, e.isDir, false)
        }
        return bits.joinToString(" · ")
    }

    private fun rowTap(e: GuestFs.Entry) {
        if (selected.isNotEmpty()) { toggleSelect(e); return }
        if (e.isDir) { openDir(e) } else openFile(e)
    }

    private fun openDir(e: GuestFs.Entry) {
        // A link to a folder opens the folder it really points to, so the path bar stays truthful.
        cwd = try { GuestFs.resolve(root, e.vpath).vpath } catch (_: Exception) { e.vpath }
        if (searchBox.visibility == View.VISIBLE) toggleSearch()
        reload(); list.setSelection(0)
    }

    private fun openFile(e: GuestFs.Entry) {
        startActivity(Intent(this, EditorActivity::class.java).putExtra("root", root.id).putExtra("path", e.vpath))
    }

    private fun toggleSelect(e: GuestFs.Entry) {
        if (!selected.add(e.vpath)) selected.remove(e.vpath)
        adapter.notifyDataSetChanged(); refreshBars()
    }

    // ---------- menus ----------
    /** Path of the current folder as Linux sees it, or null when Linux cannot see it. */
    private fun guestPath(vpath: String): String? {
        if (root.id == "linux") return vpath
        if (Linux.storageSource(this) == null) return null
        val mounted = if (Linux.storageMode(this) == "downloads") "/Download" else ""
        if (mounted.isNotEmpty() && !(vpath == mounted || vpath.startsWith("$mounted/"))) return null
        return "/sdcard" + vpath.removePrefix(mounted).let { if (it == "/") "" else it }
    }

    private fun shellHere(dirVpath: String) {
        val g = guestPath(dirVpath)
        if (g == null) { toast("Linux cannot see this folder. Turn on phone storage in Settings > Phone storage."); return }
        Pending.shell = Pair(GuestFs.nameOf(dirVpath).take(18), "cd ${GuestExec.q(g)} && exec bash -l"); GuestExec.toMain(this)
    }

    private fun claudeHere(dirVpath: String) {
        val g = guestPath(dirVpath)
        if (g == null) { toast("Linux cannot see this folder."); return }
        Config.put(this, "work_dir", g); Pending.claude = true; GuestExec.toMain(this)
    }

    private fun copyPath(vpath: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("path", guestPath(vpath) ?: root.display(vpath)))
        Toast.makeText(this, "Path copied", Toast.LENGTH_SHORT).show()
    }

    private fun newMenu() {
        Ui.sheet(this, "Create in ${GuestFs.nameOf(cwd).let { if (it == "/") root.label else it }}") { box, close ->
            box.addView(Ui.navRow(this, "▤", "New file", "Empty text file") { close(); nameDialog("New file", "notes.txt", false) }, Ui.lp())
            box.addView(Ui.navRow(this, "▣", "New folder") { close(); nameDialog("New folder", "folder", true) }, Ui.lp())
            if (FsClip.paths.isNotEmpty()) box.addView(Ui.navRow(this, "⎘", "Paste ${FsClip.paths.size} item${if (FsClip.paths.size == 1) "" else "s"} here") { close(); paste() }, Ui.lp())
        }.show()
    }

    private fun folderMenu() {
        Ui.sheet(this, root.display(cwd)) { box, close ->
            fun row(g: String, t: String, s: String = "", act: () -> Unit) = box.addView(Ui.navRow(this, g, t, s) { close(); act() }, Ui.lp())
            row("☑", "Select all") { selected.clear(); shown.forEach { selected.add(it.vpath) }; adapter.notifyDataSetChanged(); refreshBars() }
            row(if (showHidden) "◉" else "○", if (showHidden) "Hide hidden files" else "Show hidden files", "Names that start with a dot") {
                showHidden = !showHidden; Config.putBool(this, "ws_hidden", showHidden); applyFilter()
            }
            row("⟳", "Refresh") { reload() }
            if (guestPath(cwd) != null) {
                row("$", "Open a shell here") { shellHere(cwd) }
                row("›_", "Start Claude Code here", "Makes this the starting folder") { claudeHere(cwd) }
            }
            row("⧉", "Copy path") { copyPath(cwd) }
            row("ⓘ", "Folder properties") { properties(cwd) }
        }.show()
    }

    private fun itemMenu(e: GuestFs.Entry) {
        Ui.sheet(this, e.name) { box, close ->
            fun row(g: String, t: String, s: String = "", danger: Boolean = false, act: () -> Unit) =
                box.addView(Ui.navRow(this, g, t, s, danger) { close(); act() }, Ui.lp())
            if (e.isDir) row("▣", "Open") { openDir(e) } else row("✎", "Open in editor") { openFile(e) }
            row("✎", "Rename") { renameDialog(e) }
            row("⎘", "Copy") { selected.clear(); selected.add(e.vpath); clipSelected(false) }
            row("✂", "Cut (move)") { selected.clear(); selected.add(e.vpath); clipSelected(true) }
            if (root.id == "linux") row("⚿", "Permissions", GuestFs.modeText(e.mode, e.isDir, false)) { permDialog(e) }
            if (e.isDir && guestPath(e.vpath) != null) {
                row("$", "Open a shell here") { shellHere(e.vpath) }
                row("›_", "Start Claude Code here") { claudeHere(e.vpath) }
            }
            row("⧉", "Copy path") { copyPath(e.vpath) }
            row("ⓘ", "Properties") { properties(e.vpath) }
            row("✕", "Delete", danger = true) { deleteMany(listOf(e.vpath)) }
        }.show()
    }

    // ---------- actions ----------
    private fun nameDialog(title: String, hint: String, folder: Boolean) {
        val et = Ui.input(this, "", hint)
        Ui.modal(this, title, et,
            Ui.Btn("Cancel") { d -> d.dismiss() },
            Ui.Btn("Create", primary = true) { d ->
                val n = et.text.toString()
                d.dismiss()
                work("Creating…") {
                    val p = if (folder) GuestFs.makeDir(root, cwd, n) else GuestFs.makeFile(root, cwd, n)
                    if (!folder) runOnUiThread { startActivity(Intent(this, EditorActivity::class.java).putExtra("root", root.id).putExtra("path", p)) }
                }
            }).show()
        et.requestFocus()
    }

    private fun renameDialog(e: GuestFs.Entry) {
        val et = Ui.input(this, e.name, "New name")
        et.setSelection(0, e.name.substringBeforeLast('.', e.name).length)
        Ui.modal(this, "Rename", et,
            Ui.Btn("Cancel") { d -> d.dismiss() },
            Ui.Btn("Rename", primary = true) { d ->
                val n = et.text.toString(); d.dismiss()
                work("Renaming…") { GuestFs.rename(root, e.vpath, n) }
            }).show()
        et.requestFocus()
    }

    private fun permDialog(e: GuestFs.Entry) {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val et = Ui.input(this, "%03o".format(e.mode and 0x1FF), "e.g. 755")
        et.inputType = InputType.TYPE_CLASS_NUMBER
        col.addView(Ui.text(this, "Octal mode (owner, group, others)", 12f, Ui.DIM), Ui.lp())
        col.addView(et, Ui.lp(top = 6, c = this))
        val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((l, m) in listOf("644 file" to "644", "755 runnable" to "755", "600 private" to "600", "777 all" to "777"))
            chips.addView(Ui.chip(this, l) { et.setText(m) }, Ui.lp(-2, -2).apply { rightMargin = dp(6) })
        col.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chips) }, Ui.lp(top = 10, c = this))
        Ui.modal(this, "Permissions", col,
            Ui.Btn("Cancel") { d -> d.dismiss() },
            Ui.Btn("Apply", primary = true) ok@{ d ->
                val m = et.text.toString().trim().toIntOrNull(8)
                if (m == null || m !in 0..0x1FF) { Toast.makeText(this, "Use three octal digits, like 755", Toast.LENGTH_LONG).show(); return@ok }
                d.dismiss()
                work("Changing permissions…") { GuestFs.chmod(root, e.vpath, (e.mode and 0xE00) or m) }
            }).show()
    }

    private fun properties(vpath: String) {
        val tv = Ui.text(this, "Reading…", 13.5f, Ui.TEXT).apply { setLineSpacing(0f, 1.2f); setTextIsSelectable(true) }
        val d = Ui.modal(this, GuestFs.nameOf(vpath).let { if (it == "/") root.label else it }, tv, Ui.Btn("Close", primary = true) { x -> x.dismiss() })
        d.show()
        thread {
            val text = try {
                val own = GuestFs.resolve(root, vpath, followLast = false).file
                val link = GuestFs.isLink(own)
                val real = GuestFs.resolve(root, vpath).file
                val sb = StringBuilder()
                sb.append("Path: ").append(root.display(GuestFs.norm(vpath))).append('\n')
                if (link) sb.append("Link to: ").append(try { java.nio.file.Files.readSymbolicLink(own.toPath()) } catch (_: Exception) { "?" }).append('\n')
                if (real.isDirectory) {
                    val (b, n) = GuestFs.sizeOf(real)
                    sb.append("Type: folder\nContains: ").append(n - 1).append(if (n >= 20000) "+ items" else " items").append(", ").append(Transfer.fmt(b)).append('\n')
                } else sb.append("Type: file\nSize: ").append(Transfer.fmt(real.length())).append('\n')
                sb.append("Modified: ").append(dateFmt.format(Date(real.lastModified()))).append('\n')
                if (root.id == "linux") sb.append("Permissions: ").append(GuestFs.modeText(GuestFs.modeOf(own), real.isDirectory, link)).append(" (%03o)".format(GuestFs.modeOf(own) and 0x1FF))
                sb.toString().trimEnd()
            } catch (e: Exception) { "Could not read: ${e.message}" }
            runOnUiThread { tv.text = text }
        }
    }

    private fun clipSelected(move: Boolean) {
        if (selected.isEmpty()) return
        FsClip.root = root; FsClip.paths = selected.toList(); FsClip.move = move
        selected.clear(); adapter.notifyDataSetChanged(); refreshBars()
        Toast.makeText(this, if (move) "Cut. Open another folder and tap Paste here." else "Copied. Open another folder and tap Paste here.", Toast.LENGTH_SHORT).show()
    }

    private fun paste() {
        val src = FsClip.root ?: return
        val items = FsClip.paths; val move = FsClip.move
        work(if (move) "Moving…" else "Copying…") {
            var failed = 0; var last = ""
            for (p in items) try { GuestFs.transfer(src, p, root, cwd, move) } catch (e: Exception) { failed++; last = e.message ?: "" }
            if (move) FsClip.clear()
            if (failed > 0) throw java.io.IOException("$failed of ${items.size} could not be ${if (move) "moved" else "copied"}: $last")
        }
    }

    private fun deleteMany(paths: List<String>) {
        if (paths.isEmpty()) return
        val what = if (paths.size == 1) "\"${GuestFs.nameOf(paths[0])}\"" else "${paths.size} items"
        Ui.confirm(this, "Delete $what?", "Folders are deleted with everything inside. This cannot be undone.", "Delete", danger = true) {
            selected.clear()
            work("Deleting…") { for (p in paths) GuestFs.delete(root, p) }
        }
    }

    /** Runs [job] off the UI thread, shows what is happening, then reloads the list and reports an error if any. */
    private fun work(msg: String, job: () -> Unit) {
        if (busy) { toast("Still working, please wait"); return }
        busy = true
        status.visibility = View.VISIBLE; status.setTextColor(Ui.WARN); status.text = msg
        thread {
            var err: String? = null
            try { job() } catch (e: Exception) { err = e.message ?: e.javaClass.simpleName }
            runOnUiThread {
                busy = false
                if (err != null) { status.setTextColor(Ui.ERR); status.text = err } else status.visibility = View.GONE
                reload()
            }
        }
    }
}
