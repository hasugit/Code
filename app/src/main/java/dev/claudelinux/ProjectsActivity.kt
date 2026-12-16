package dev.claudelinux

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import kotlin.concurrent.thread

/**
 * Project workspace (idea from WanXiang's workspace): every folder in /root/work is a project.
 * Clone a repository (progress shows in a terminal tab), import a ZIP safely, start an empty project,
 * then start Claude Code, open a shell or open the Git screen for any of them.
 */
class ProjectsActivity : Activity() {
    private companion object {
        const val REQ_ZIP = 401
        const val ROOT = "/root/work"
        val URL_OK = Regex("^(https?://|ssh://|git@)[A-Za-z0-9._~:/?#@!$&()*+,=%\\[\\]-]+$")
    }

    private lateinit var listBox: LinearLayout
    private lateinit var status: TextView

    private fun dp(v: Int) = Ui.dp(this, v)
    private fun toast(t: String) = runOnUiThread { Toast.makeText(this, t, Toast.LENGTH_LONG).show() }
    private fun rootDir() = GuestExec.hostFile(this, ROOT).apply { mkdirs() }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG) }
        root.addView(Ui.header(this, "Projects", "Folders in $ROOT") { finish() }.first, Ui.lp())
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(6), dp(16), dp(28)) }
        root.addView(ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(box) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        box.addView(Ui.primary(this, "Clone a Git repository…") { cloneDialog() }, Ui.lp(top = 8, c = this))
        box.addView(Ui.ghost(this, "Import a ZIP project…") { pickZip() }, Ui.lp(top = 8, c = this))
        box.addView(Ui.ghost(this, "New empty project…") { newDialog() }, Ui.lp(top = 8, c = this))
        status = Ui.text(this, "", 13f, Ui.DIM)
        box.addView(status, Ui.lp(top = 10, c = this))
        box.addView(Ui.groupLabel(this, "Your projects"), Ui.lp(top = 14, c = this))
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(listBox, Ui.lp())
        when (intent.getStringExtra("do")) {
            "clone" -> cloneDialog()
            "zip" -> pickZip()
            "new" -> newDialog()
        }
    }

    override fun onResume() { super.onResume(); refresh() }

    // ---------- list ----------
    private fun branchOf(dir: File): String {
        val head = File(dir, ".git/HEAD")
        if (!head.isFile) return if (File(dir, ".git").exists()) "Git repository" else "not a Git repository"
        val t = try { head.readText().trim() } catch (_: Exception) { "" }
        return if (t.startsWith("ref: refs/heads/")) "Git · " + t.removePrefix("ref: refs/heads/") else "Git · detached"
    }

    private fun refresh() {
        listBox.removeAllViews()
        if (!Linux.extracted(this)) { listBox.addView(Ui.text(this, "Install Linux first.", 13.5f, Ui.DIM)); return }
        val dirs = (rootDir().listFiles() ?: emptyArray()).filter { it.isDirectory && !it.name.startsWith(".") }.sortedBy { it.name.lowercase() }
        if (dirs.isEmpty()) { listBox.addView(Ui.text(this, "Nothing here yet. Clone a repository or import a ZIP.", 13.5f, Ui.DIM), Ui.lp(top = 4, c = this)); return }
        val start = Config.workDir(this)
        for (d in dirs) {
            val guest = "$ROOT/${d.name}"
            val sub = branchOf(d) + if (guest == start) "  ·  starting folder" else ""
            listBox.addView(Ui.navRow(this, "▣", d.name, sub, chevron = true) { projectMenu(d.name, guest, d) }, Ui.lp())
        }
    }

    private fun projectMenu(name: String, guest: String, host: File) {
        Ui.sheet(this, name) { box, close ->
            box.addView(Ui.navRow(this, "›_", "Start Claude Code here", "Makes this the starting folder") {
                close(); Config.put(this, "work_dir", guest); Pending.claude = true; GuestExec.toMain(this)
            }, Ui.lp())
            box.addView(Ui.navRow(this, "⎇", "Git", "Status, diff, commit, branches, log") {
                close(); startActivity(Intent(this, GitActivity::class.java).putExtra("dir", guest))
            }, Ui.lp())
            box.addView(Ui.navRow(this, "$", "Open a shell here") {
                close(); Pending.shell = Pair(name, "cd ${GuestExec.q(guest)} && exec bash -l"); GuestExec.toMain(this)
            }, Ui.lp())
            box.addView(Ui.navRow(this, "◎", "Use as starting folder", "For new Claude Code sessions") {
                close(); Config.put(this, "work_dir", guest); refresh(); status.text = "Starting folder is now $guest."
            }, Ui.lp())
            box.addView(Ui.navRow(this, "✕", "Delete project", danger = true) {
                close()
                Ui.confirm(this, "Delete $name?", "Deletes the whole folder and its files. This cannot be undone.", "Delete", danger = true) {
                    status.text = "Deleting…"
                    thread {
                        val err = try { GuestFs.deleteTree(host); null } catch (e: Exception) { e.message }
                        runOnUiThread { refresh(); status.text = err ?: "Deleted $name." }
                    }
                }
            }, Ui.lp())
        }.show()
    }

    // ---------- clone ----------
    private fun field(label: String, value: String, hint: String): Pair<LinearLayout, android.widget.EditText> {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(Ui.text(this, label, 12f, Ui.DIM), Ui.lp())
        val et = Ui.input(this, value, hint, plain = true)
        col.addView(et, Ui.lp(top = 4, c = this))
        return Pair(col, et)
    }

    private fun nameFromUrl(url: String): String {
        val last = url.trimEnd('/').substringAfterLast('/').substringAfterLast(':').removeSuffix(".git")
        return ZipSafe.safeName(last, "repo")
    }

    private fun cloneDialog() {
        if (!Linux.ready(this)) { Toast.makeText(this, "Finish installing Linux and Claude Code first", Toast.LENGTH_LONG).show(); return }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val (urlRow, url) = field("Repository URL", "", "https://github.com/owner/repo")
        val (nameRow, name) = field("Folder name (optional)", "", "repo")
        col.addView(urlRow, Ui.lp()); col.addView(nameRow, Ui.lp(top = 10, c = this))
        col.addView(Ui.text(this, "Progress shows in a terminal tab. For a private repository, save a token first in Git > Sign-in for push and clone.", 12f, Ui.DIM), Ui.lp(top = 10, c = this))
        Ui.modal(this, "Clone a repository", col,
            Ui.Btn("Cancel") { d -> d.dismiss() },
            Ui.Btn("Clone", primary = true) ok@{ d ->
                val u = url.text.toString().trim()
                if (!URL_OK.matches(u)) { Toast.makeText(this, "That does not look like a Git URL", Toast.LENGTH_LONG).show(); return@ok }
                val n = ZipSafe.safeName(name.text.toString().ifBlank { nameFromUrl(u) }, "repo")
                if (File(rootDir(), n).exists()) { Toast.makeText(this, "A project called $n already exists", Toast.LENGTH_LONG).show(); return@ok }
                d.dismiss()
                val cmd = "mkdir -p $ROOT && cd $ROOT && git clone --progress ${GuestExec.q(u)} ${GuestExec.q(n)}; rc=\$?; echo; echo \"[\$rc] finished\"; read -r -p 'Press Enter to close ' _"
                Pending.shell = Pair("Clone $n", cmd); GuestExec.toMain(this)
            }).show()
    }

    // ---------- new empty ----------
    private fun newDialog() {
        val (row, name) = field("Project name", "", "my-app")
        Ui.modal(this, "New empty project", row,
            Ui.Btn("Cancel") { d -> d.dismiss() },
            Ui.Btn("Create", primary = true) ok@{ d ->
                val n = ZipSafe.safeName(name.text.toString(), "")
                if (n.isEmpty()) { Toast.makeText(this, "Enter a name", Toast.LENGTH_LONG).show(); return@ok }
                val dir = File(rootDir(), n)
                if (dir.exists()) { Toast.makeText(this, "$n already exists", Toast.LENGTH_LONG).show(); return@ok }
                d.dismiss()
                dir.mkdirs()
                status.text = "Created $n."
                thread { GuestExec.run(this, "cd ${GuestExec.q("$ROOT/$n")} && git init -q"); runOnUiThread { refresh() } }
            }).show()
    }

    // ---------- ZIP import ----------
    private fun pickZip() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }
        startActivityForResult(i, REQ_ZIP)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_ZIP || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        importZip(uri)
    }

    private fun displayName(uri: Uri): String = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "project"
    } catch (_: Exception) { "project" }

    private fun importZip(uri: Uri) {
        if (!Linux.extracted(this)) { Toast.makeText(this, "Install Linux first", Toast.LENGTH_LONG).show(); return }
        status.text = "Unpacking…"
        val zipName = displayName(uri).substringBeforeLast('.')
        thread {
            val tmp = File(filesDir, "tmp/proj-import-${System.currentTimeMillis()}")
            try {
                val n = contentResolver.openInputStream(uri)!!.use { ZipSafe.extract(it, tmp) }
                val top = ZipSafe.singleRoot(tmp)
                var name = ZipSafe.safeName(if (top == tmp) zipName else top.name, "project")
                // GitHub archives are called repo-branch; keep that name rather than guessing.
                var target = File(rootDir(), name); var k = 2
                while (target.exists()) { target = File(rootDir(), "$name-$k"); k++ }
                name = target.name
                if (!top.renameTo(target)) { ZipSafe.copyTree(top, target) }
                runOnUiThread { status.text = "Imported $name ($n files)."; refresh() }
            } catch (e: Exception) {
                runOnUiThread { status.text = "Import failed: ${e.message}" }
            } finally { tmp.deleteRecursively() }
        }
    }
}
