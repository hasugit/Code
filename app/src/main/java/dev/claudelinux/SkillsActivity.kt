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
 * Claude Code skills manager (idea from WanXiang's skill import).
 * Skills are folders with a SKILL.md inside /root/.claude/skills; Claude Code finds them by itself.
 * Here you can list them, read one, import one or many from a ZIP, scan your project folders for
 * SKILL.md files and delete skills. Imports never overwrite a skill you already have.
 */
class SkillsActivity : Activity() {
    private companion object { const val REQ_ZIP = 301 }

    private class Skill(val dir: File, val name: String, val desc: String)

    private lateinit var listBox: LinearLayout
    private lateinit var status: TextView

    private fun dp(v: Int) = Ui.dp(this, v)
    private fun toast(t: String) = runOnUiThread { Toast.makeText(this, t, Toast.LENGTH_LONG).show() }
    private fun skillsRoot() = File(Linux.rootfs(this), "root/.claude/skills")
    private fun tmpDir() = File(filesDir, "tmp/skill-import").apply { mkdirs() }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG) }
        root.addView(Ui.header(this, "Skills", "Claude Code skills in /root/.claude/skills") { finish() }.first, Ui.lp())
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(6), dp(16), dp(28)) }
        root.addView(ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(box) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        box.addView(Ui.text(this, "A skill is a folder with a SKILL.md. Claude Code reads every skill here by itself and uses it when the task fits. Start a new session after importing.", 13f, Ui.DIM), Ui.lp(top = 6, c = this))
        box.addView(Ui.primary(this, "Import from a ZIP…") { pickZip() }, Ui.lp(top = 12, c = this))
        box.addView(Ui.ghost(this, "Find skills in my project folders") { scanProjects() }, Ui.lp(top = 8, c = this))
        status = Ui.text(this, "", 13f, Ui.DIM)
        box.addView(status, Ui.lp(top = 10, c = this))
        box.addView(Ui.groupLabel(this, "Installed"), Ui.lp(top = 14, c = this))
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(listBox, Ui.lp())
    }

    override fun onResume() { super.onResume(); refresh() }

    // ---------- list ----------
    private fun readSkill(dir: File): Skill? {
        val md = File(dir, "SKILL.md")
        if (!md.isFile) return null
        var name = dir.name; var desc = ""
        try {
            val lines = md.readLines().take(60)
            if (lines.firstOrNull()?.trim() == "---") {
                var i = 1
                while (i < lines.size && lines[i].trim() != "---") {
                    val l = lines[i]
                    when {
                        l.startsWith("name:") -> name = l.substringAfter(':').trim().trim('"', '\'').ifEmpty { dir.name }
                        l.startsWith("description:") -> {
                            var v = l.substringAfter(':').trim()
                            if (v == ">" || v == "|" || v == ">-" || v == "|-") {
                                val sb = StringBuilder()
                                while (i + 1 < lines.size && (lines[i + 1].startsWith(" ") || lines[i + 1].startsWith("\t"))) { i++; sb.append(lines[i].trim()).append(' ') }
                                v = sb.toString().trim()
                            }
                            desc = v.trim('"', '\'')
                        }
                    }
                    i++
                }
            }
        } catch (_: Exception) {}
        return Skill(dir, name, desc)
    }

    private fun installed(): List<Skill> =
        (skillsRoot().listFiles() ?: emptyArray()).filter { it.isDirectory }.mapNotNull { readSkill(it) }.sortedBy { it.dir.name.lowercase() }

    private fun refresh() {
        listBox.removeAllViews()
        val all = installed()
        if (all.isEmpty()) {
            listBox.addView(Ui.text(this, "No skills yet.", 13.5f, Ui.DIM), Ui.lp(top = 4, c = this))
            return
        }
        for (s in all) {
            listBox.addView(Ui.navRow(this, "✦", s.dir.name, s.desc.take(110).ifEmpty { "No description" }, chevron = true) { skillMenu(s) }, Ui.lp())
        }
    }

    private fun skillMenu(s: Skill) {
        Ui.sheet(this, s.dir.name) { box, close ->
            box.addView(Ui.navRow(this, "≡", "Read SKILL.md") { close(); readIt(s) }, Ui.lp())
            box.addView(Ui.navRow(this, "✕", "Delete this skill", danger = true) {
                close()
                Ui.confirm(this, "Delete skill?", "Removes the folder ${s.dir.name} and everything in it.", "Delete", danger = true) {
                    thread { s.dir.deleteRecursively(); runOnUiThread { refresh(); status.text = "Deleted ${s.dir.name}." } }
                }
            }, Ui.lp())
        }.show()
    }

    private fun readIt(s: Skill) {
        val text = try { File(s.dir, "SKILL.md").readText().take(8000) } catch (e: Exception) { "Could not read the file." }
        val tv = Ui.text(this, text, 12.5f, Ui.TEXT).apply { typeface = android.graphics.Typeface.MONOSPACE; setTextIsSelectable(true) }
        Ui.modal(this, s.name, tv, Ui.Btn("Close", primary = true) { d -> d.dismiss() }).show()
    }

    // ---------- import ----------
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
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "skill"
    } catch (_: Exception) { "skill" }

    private fun importZip(uri: Uri) {
        status.text = "Reading the ZIP…"
        val zipName = displayName(uri).substringBeforeLast('.')
        thread {
            val tmp = File(tmpDir(), "z${System.currentTimeMillis()}")
            try {
                contentResolver.openInputStream(uri)!!.use { ZipSafe.extract(it, tmp) }
                val found = discover(tmp, ZipSafe.safeName(zipName, "skill"))
                val msg = installAll(found)
                runOnUiThread { status.text = msg; refresh() }
            } catch (e: Exception) {
                runOnUiThread { status.text = "Import failed: ${e.message}" }
            } finally { tmp.deleteRecursively() }
        }
    }

    /** Every folder under [root] that contains a SKILL.md, paired with the name to install it under. */
    private fun discover(root: File, fallbackName: String, maxDepth: Int = 6): List<Pair<File, String>> {
        val out = ArrayList<Pair<File, String>>()
        fun walk(d: File, depth: Int) {
            if (depth > maxDepth) return
            if (File(d, "SKILL.md").isFile) {
                val n = if (d == root) (readSkill(d)?.name?.takeIf { it.isNotBlank() } ?: fallbackName) else d.name
                out += Pair(d, ZipSafe.safeName(n, fallbackName)); return   // a skill folder is not searched further
            }
            val kids = d.listFiles() ?: return
            for (k in kids) {
                if (!k.isDirectory || k.name == "node_modules" || k.name == ".git") continue
                if (java.nio.file.Files.isSymbolicLink(k.toPath())) continue
                walk(k, depth + 1)
            }
        }
        walk(root, 0)
        return out
    }

    private fun installAll(found: List<Pair<File, String>>): String {
        if (found.isEmpty()) return "No SKILL.md found. A skill folder must contain a file called SKILL.md."
        val dest = skillsRoot().apply { mkdirs() }
        var added = 0; val skipped = ArrayList<String>()
        for ((src, name) in found) {
            val target = File(dest, name)
            if (target.exists()) { skipped += name; continue }   // never overwrite
            ZipSafe.copyTree(src, target)
            added++
        }
        return buildString {
            append("Added $added skill${if (added == 1) "" else "s"}.")
            if (skipped.isNotEmpty()) append(" Already installed, kept as is: ${skipped.joinToString(", ")}.")
            if (added > 0) append(" Start a new Claude session to use them.")
        }
    }

    // ---------- scan ----------
    private fun scanProjects() {
        if (!Linux.extracted(this)) { Toast.makeText(this, "Install Linux first", Toast.LENGTH_LONG).show(); return }
        status.text = "Looking…"
        thread {
            val work = GuestExec.hostFile(this, Config.workDir(this))
            val skills = skillsRoot().canonicalPath
            val found = if (work.isDirectory) discover(work, "skill", maxDepth = 5).filter {
                !it.first.canonicalPath.startsWith(skills) && it.first != work
            } else emptyList()
            runOnUiThread {
                if (found.isEmpty()) { status.text = "No skills found in ${Config.workDir(this)}."; return@runOnUiThread }
                status.text = "Found ${found.size}."
                val body = Ui.text(this, found.joinToString("\n") { "• ${it.second}" }, 14f, Ui.TEXT)
                Ui.modal(this, "Skills in your projects", body,
                    Ui.Btn("Cancel") { d -> d.dismiss() },
                    Ui.Btn("Import all", primary = true) { d ->
                        d.dismiss()
                        thread { val msg = installAll(found); runOnUiThread { status.text = msg; refresh() } }
                    }).show()
            }
        }
    }
}
