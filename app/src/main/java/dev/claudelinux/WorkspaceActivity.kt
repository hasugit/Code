package dev.claudelinux

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import kotlin.concurrent.thread

/**
 * Workspace home: phone storage and the Linux system as folders you can open and edit directly,
 * plus the projects under /root/work. Layout follows WanXiang's Workspace tab.
 */
class WorkspaceActivity : Activity() {
    private companion object { const val PROJECTS = "/root/work" }

    private lateinit var sub: TextView
    private lateinit var phoneSub: TextView
    private lateinit var linuxSub: TextView
    private lateinit var projectBox: LinearLayout

    private fun dp(v: Int) = Ui.dp(this, v)

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG) }

        // header: logo tile, title, count, menu
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), dp(14), dp(8), dp(8)) }
        head.addView(TextView(this).apply {
            text = "▣"; textSize = 20f; gravity = Gravity.CENTER; setTextColor(Ui.BG)
            setTypeface(typeface, Typeface.BOLD)
            background = Ui.round(Color.WHITE, 12, this@WorkspaceActivity)
        }, LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(14) })
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(Ui.text(this, "Workspace", 22f, Ui.TEXT, true))
        sub = Ui.text(this, "", 13f, Ui.DIM); titles.addView(sub)
        head.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(TextView(this).apply {
            text = "⋯"; textSize = 24f; setTextColor(Ui.ACCENT); gravity = Gravity.CENTER; isClickable = true
            background = Ui.ripple(Ui.round(Color.TRANSPARENT, 22, this@WorkspaceActivity))
            contentDescription = "Workspace menu"
            setOnClickListener { Ui.tap(this); menu() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        page.addView(head, Ui.lp())

        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(10), dp(16), dp(24)) }
        page.addView(ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(box) }, LinearLayout.LayoutParams(-1, 0, 1f))

        // phone storage card
        val phone = bigCard("▣", Color.parseColor("#8C1D1D"), "Phone storage (/sdcard)") { openFiles("phone", "/") }
        phoneSub = phone.second
        box.addView(phone.first, Ui.lp())

        // linux card with quick folders
        val linux = bigCard("⌘", Ui.ACCENT, "Linux system (/)") { openFiles("linux", "/") }
        linuxSub = linux.second
        box.addView(linux.first, Ui.lp(top = 12, c = this))
        val quick = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((label, p) in listOf("/root" to "/root", "~/.claude" to "/root/.claude", "/root/work" to PROJECTS, "/etc" to "/etc", "/tmp" to "/tmp", "/usr/local" to "/usr/local", "/opt" to "/opt"))
            quick.addView(Ui.chip(this, label, mono = true) { openFiles("linux", p) }, Ui.lp(-2, -2).apply { rightMargin = dp(8) })
        box.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(quick) }, Ui.lp(top = 10, c = this))

        // projects
        box.addView(Ui.text(this, "Isolated workspace projects", 20f, Ui.TEXT, true), Ui.lp(top = 24, c = this))
        box.addView(Ui.text(this, "Located under $PROJECTS in the Linux sandbox with real-time agent access", 13.5f, Ui.DIM).apply { setLineSpacing(0f, 1.15f) }, Ui.lp(top = 4, c = this))
        projectBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(projectBox, Ui.lp(top = 14, c = this))

        // bottom navigation, like WanXiang
        page.addView(Ui.divider(this), Ui.lp(h = 1))
        page.addView(navBar(), Ui.lp())
        setContentView(page)
    }

    override fun onResume() { super.onResume(); refresh() }

    private fun bigCard(glyph: String, tint: Int, title: String, onClick: () -> Unit): Pair<LinearLayout, TextView> {
        val card = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; isClickable = true
            background = Ui.ripple(Ui.round(Color.parseColor("#17161A"), 22, this@WorkspaceActivity, Color.parseColor("#4A3A3D")))
            setPadding(dp(16), dp(18), dp(14), dp(18))
            setOnClickListener { Ui.tap(this); onClick() }
        }
        card.addView(TextView(this).apply {
            text = glyph; textSize = 24f; gravity = Gravity.CENTER; setTextColor(Color.parseColor("#FFDAD6"))
            background = Ui.round(tint, 32, this@WorkspaceActivity)
        }, LinearLayout.LayoutParams(dp(60), dp(60)).apply { rightMargin = dp(16) })
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(Ui.text(this, title, 18f, Ui.TEXT, true))
        val s = Ui.text(this, "", 13.5f, Ui.DIM).apply { setLineSpacing(0f, 1.15f) }
        col.addView(s, Ui.lp(top = 4, c = this))
        card.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(Ui.text(this, "›", 26f, Ui.DIM), LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
        return Pair(card, s)
    }

    private fun navBar(): View {
        val bar = LinearLayout(this).apply { setBackgroundColor(Ui.SURFACE); setPadding(dp(8), dp(8), dp(8), dp(10)) }
        fun item(glyph: String, label: String, on: Boolean, act: () -> Unit) {
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; isClickable = true; setOnClickListener { Ui.tap(this); act() } }
            col.addView(TextView(this).apply {
                text = glyph; textSize = 20f; gravity = Gravity.CENTER; setTextColor(if (on) Ui.TEXT else Ui.DIM)
                background = if (on) Ui.round(Color.parseColor("#5A3A3C"), 18, this@WorkspaceActivity) else null
            }, LinearLayout.LayoutParams(dp(64), dp(34)))
            col.addView(Ui.text(this, label, 12.5f, if (on) Ui.TEXT else Ui.DIM, on), Ui.lp(-2, -2, top = 3, c = this))
            bar.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        }
        item("›_", "Console", false) { GuestExec.toMain(this) }
        item("▣", "Workspace", true) {}
        item("⚙", "Settings", false) { startActivity(Intent(this, SettingsActivity::class.java)) }
        return bar
    }

    private fun openFiles(rootId: String, path: String) {
        startActivity(Intent(this, FilesActivity::class.java).putExtra("root", rootId).putExtra("path", path))
    }

    // ---------- data ----------
    private fun branchOf(dir: File): String {
        val head = File(dir, ".git/HEAD")
        if (!head.isFile) return if (File(dir, ".git").exists()) "Git repository" else "Folder"
        val t = try { head.readText().trim() } catch (_: Exception) { "" }
        return if (t.startsWith("ref: refs/heads/")) "Git · " + t.removePrefix("ref: refs/heads/") else "Git · detached"
    }

    private fun refresh() {
        val extracted = Linux.extracted(this)
        phoneSub.text = if (Linux.storageGranted(this)) "Downloads, Documents and every shared folder. Open, edit, copy and delete directly."
            else "Tap to allow file access, then browse and edit your phone's shared folders."
        linuxSub.text = if (extracted) "${Distros.spec(Linux.installedDistro(this)).label} · every folder is open for browsing and editing, including /etc and /root"
            else "Not installed yet. Finish the setup on the Console screen."
        projectBox.removeAllViews()
        val dirs = if (!extracted) emptyList() else try { GuestFs.list(GuestFs.linux(this), PROJECTS).filter { it.isDir && !it.name.startsWith(".") } } catch (_: Exception) { emptyList() }
        sub.text = "${dirs.size} active project${if (dirs.size == 1) "" else "s"}"
        if (dirs.isEmpty()) { projectBox.addView(emptyCard(), Ui.lp()); return }
        val start = Config.workDir(this)
        for (d in dirs) {
            val guest = "$PROJECTS/${d.name}"
            val host = GuestExec.hostFile(this, guest)
            val line = branchOf(host) + if (guest == start) "  ·  starting folder" else ""
            projectBox.addView(Ui.navRow(this, "▣", d.name, line, chevron = true) { projectMenu(d.name, guest, host) }, Ui.lp())
        }
    }

    private fun emptyCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            background = Ui.round(Color.parseColor("#1A1A1D"), 26, this@WorkspaceActivity)
            setPadding(dp(24), dp(36), dp(24), dp(36))
        }
        card.addView(TextView(this).apply {
            text = "▣"; textSize = 26f; gravity = Gravity.CENTER; setTextColor(Ui.ACCENT)
            background = Ui.round(Color.parseColor("#33262A"), 18, this@WorkspaceActivity, Color.parseColor("#4A3A3D"))
        }, LinearLayout.LayoutParams(dp(66), dp(66)))
        card.addView(Ui.text(this, "No workspace projects yet", 20f, Ui.TEXT, true).apply { gravity = Gravity.CENTER }, Ui.lp(top = 16, c = this))
        card.addView(Ui.text(this, "Create a project with the ⋯ button at the top right, or import one from a local ZIP or GitHub", 14f, Ui.DIM)
            .apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.2f) }, Ui.lp(top = 8, c = this))
        return card
    }

    // ---------- menus ----------
    private fun projects(what: String?) {
        if (!Linux.extracted(this)) { Toast.makeText(this, "Install Linux first", Toast.LENGTH_LONG).show(); return }
        startActivity(Intent(this, ProjectsActivity::class.java).apply { if (what != null) putExtra("do", what) })
    }

    private fun menu() {
        Ui.sheet(this, "Workspace") { box, close ->
            fun row(g: String, t: String, s: String = "", act: () -> Unit) = box.addView(Ui.navRow(this, g, t, s) { close(); act() }, Ui.lp())
            row("＋", "New empty project", "Creates a folder in $PROJECTS with git init") { projects("new") }
            row("⎇", "Clone a Git repository", "Progress shows in a terminal tab") { projects("clone") }
            row("⤓", "Import a ZIP project", "Zip Slip safe, size limited") { projects("zip") }
            row("▦", "All project tools", "Open the Projects screen") { projects(null) }
            row("◐", "Linux systems and folders", "Switch distro, bind phone folders into Linux") { startActivity(Intent(this, DistroActivity::class.java)) }
            row("⇄", "Transfer files", "Copy phone folders to and from Linux") { startActivity(Intent(this, TransferActivity::class.java)) }
        }.show()
    }

    private fun projectMenu(name: String, guest: String, host: File) {
        Ui.sheet(this, name) { box, close ->
            fun row(g: String, t: String, s: String = "", danger: Boolean = false, act: () -> Unit) =
                box.addView(Ui.navRow(this, g, t, s, danger) { close(); act() }, Ui.lp())
            row("▤", "Browse and edit files", guest) { openFiles("linux", guest) }
            row("›_", "Start Claude Code here", "Makes this the starting folder") { Config.put(this, "work_dir", guest); Pending.claude = true; GuestExec.toMain(this) }
            row("$", "Open a shell here") { Pending.shell = Pair(name.take(18), "cd ${GuestExec.q(guest)} && exec bash -l"); GuestExec.toMain(this) }
            row("⎇", "Git", "Status, diff, commit, branches, log") { startActivity(Intent(this, GitActivity::class.java).putExtra("dir", guest)) }
            row("◎", "Use as starting folder", "For new Claude Code sessions") { Config.put(this, "work_dir", guest); refresh() }
            row("✕", "Delete project", danger = true) {
                Ui.confirm(this, "Delete $name?", "Deletes the whole folder and its files. This cannot be undone.", "Delete", danger = true) {
                    thread {
                        val err = try { GuestFs.deleteTree(host); null } catch (e: Exception) { e.message }
                        runOnUiThread { if (err != null) Toast.makeText(this, err, Toast.LENGTH_LONG).show(); refresh() }
                    }
                }
            }
        }.show()
    }
}
