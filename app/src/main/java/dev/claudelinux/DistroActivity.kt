package dev.claudelinux

import android.app.Activity
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import kotlin.concurrent.thread

/**
 * Manage several Linux systems (install another next to the active one, switch, delete) and bind extra
 * phone folders into Linux. Ported from Taixu's distro management and persistent directory bindings.
 */
class DistroActivity : Activity() {
    private lateinit var list: LinearLayout
    private lateinit var folders: LinearLayout
    private lateinit var status: TextView
    private lateinit var bar: ProgressBar
    @Volatile private var busy = false

    private fun dp(v: Int) = Ui.dp(this, v)
    private fun toast(t: String) = runOnUiThread { Toast.makeText(this, t, Toast.LENGTH_LONG).show() }
    private fun mb(b: Long) = if (b >= 1_073_741_824L) "%.1f GB".format(b / 1_073_741_824.0) else "${b / 1_048_576} MB"

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG) }
        root.addView(Ui.header(this, "Linux systems and folders", "Switch distro, bind phone folders") { onBackPressed() }.first, Ui.lp())
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(6), dp(16), dp(28)) }
        root.addView(ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(box) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        status = Ui.text(this, "", 13f, Ui.DIM)
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { visibility = android.view.View.GONE; max = 100 }

        box.addView(Ui.groupLabel(this, "Installed systems"), Ui.lp(top = 8, c = this))
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(list, Ui.lp())
        box.addView(Ui.ghost(this, "Install another Linux…") { installMenu() }, Ui.lp(top = 10, c = this))
        box.addView(status, Ui.lp(top = 8, c = this))
        box.addView(bar, Ui.lp(top = 4, c = this))
        box.addView(Ui.text(this, "Only one system is active at a time. Others are stored next to it and swapped in when you switch. Chats and /root files belong to each system, so back them up before deleting one.", 12f, Ui.DIM), Ui.lp(top = 8, c = this))

        box.addView(Ui.groupLabel(this, "Folder bindings"), Ui.lp(top = 22, c = this))
        folders = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(folders, Ui.lp())
        box.addView(Ui.ghost(this, "Bind a folder…") { addFolder() }, Ui.lp(top = 10, c = this))
        box.addView(Ui.text(this, "Makes a phone folder appear inside Linux, for example /storage/emulated/0/Documents as /docs. Needs file access (Settings > Phone storage). Applies to new sessions.", 12f, Ui.DIM), Ui.lp(top = 8, c = this))

        refresh()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (busy) { toast("An install is running. Wait for it to finish."); return }
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    private fun refresh() {
        list.removeAllViews(); folders.removeAllViews()
        thread {
            val items = Linux.installedAll(this)
            runOnUiThread {
                if (items.isEmpty()) list.addView(Ui.text(this, "Nothing installed yet.", 13f, Ui.DIM))
                for (i in items) {
                    val s = Distros.spec(i.id)
                    val row = Ui.navRow(this, if (i.active) "●" else "○", s.label + if (i.active) "  (active)" else "", "${s.pm} · ${mb(i.bytes)}") { manage(i) }
                    list.addView(row, Ui.lp())
                }
                val ms = Linux.mounts(this)
                if (ms.isEmpty()) folders.addView(Ui.text(this, "No folders bound.", 13f, Ui.DIM))
                for (m in ms) {
                    val ok = File(m.host).exists()
                    folders.addView(Ui.navRow(this, "⌂", m.guest, m.host + if (ok) "" else "  (missing)") {
                        Ui.confirm(this, "Remove binding?", "${m.host} will no longer appear as ${m.guest}.", "Remove", danger = true) {
                            Linux.saveMounts(this, Linux.mounts(this).filterNot { it.host == m.host && it.guest == m.guest }); refresh()
                        }
                    }, Ui.lp())
                }
            }
        }
    }

    // ---------- systems ----------
    private fun manage(i: Linux.Installed) {
        if (busy) return
        val s = Distros.spec(i.id)
        Ui.sheet(this, s.label) { box, close ->
            box.addView(Ui.text(this, s.info, 12.5f, Ui.DIM), Ui.lp(c = this).apply { bottomMargin = dp(8) })
            if (!i.active) box.addView(Ui.navRow(this, "⇄", "Make active", "Closes open sessions and runs setup if needed") { close(); activate(i.id) }, Ui.lp())
            if (!i.active) box.addView(Ui.navRow(this, "✕", "Delete", "Removes this system and everything in it", danger = true) {
                close()
                Ui.confirm(this, "Delete ${s.label}?", "Everything installed in it, including its chats, is erased.", "Delete", danger = true) {
                    thread { Linux.removeParked(this, i.id); runOnUiThread { refresh() } }
                }
            }, Ui.lp())
            if (i.active) box.addView(Ui.text(this, "This is the active system. Switch to another one to delete it.", 12.5f, Ui.DIM), Ui.lp())
        }.show()
    }

    private fun activate(id: String) {
        Ui.confirm(this, "Switch to ${Distros.spec(id).label}?", "Open terminal tabs are closed. A system that has not been set up yet runs its one-time setup (Node and Claude Code).", "Switch") {
            busy = true; status.text = "Switching…"
            Sessions.list.toList().forEach { s -> s.finishIfRunning() }
            Sessions.list.clear(); Sessions.current = null
            thread {
                try {
                    Linux.switchTo(this, id)
                    Pending.reroute = true
                    runOnUiThread { busy = false; status.text = "Now using ${Distros.spec(id).label}."; refresh() }
                } catch (e: Exception) { runOnUiThread { busy = false; status.text = "Switch failed: ${e.message}" } }
            }
        }
    }

    private fun installMenu() {
        if (busy) return
        val have = Linux.installedAll(this).map { it.id }.toSet()
        Ui.sheet(this, "Install another Linux") { box, close ->
            for (d in Distros.ALL) {
                if (d.id in have) continue
                box.addView(Ui.navRow(this, "＋", "${d.label} ${d.version}", "${d.pm} · about ${d.approxMb} MB") { close(); install(d.id) }, Ui.lp())
            }
            if (Distros.ALL.all { it.id in have }) box.addView(Ui.text(this, "Every system in the catalog is installed.", 13f, Ui.DIM), Ui.lp())
        }.show()
    }

    private fun install(id: String) {
        val s = Distros.spec(id)
        busy = true; bar.visibility = android.view.View.VISIBLE; bar.isIndeterminate = true
        status.text = "Installing ${s.label}…"
        thread {
            try {
                Linux.install(this, id = id, parkedOnly = true) { msg, pct -> runOnUiThread { status.text = msg; bar.isIndeterminate = pct < 0; if (pct >= 0) bar.progress = pct } }
                runOnUiThread { busy = false; bar.visibility = android.view.View.GONE; status.text = "${s.label} installed. Tap it to make it active."; refresh() }
            } catch (e: Exception) {
                runOnUiThread { busy = false; bar.visibility = android.view.View.GONE; status.text = "Install failed: ${e.message}" }
            }
        }
    }

    // ---------- folder bindings ----------
    private fun addFolder() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(Ui.text(this, "Phone folder (full path)", 12.5f, Ui.DIM))
        val host = Ui.input(this, "/storage/emulated/0/Documents", "/storage/emulated/0/…", plain = true)
        box.addView(host, Ui.lp(top = 4, c = this))
        box.addView(Ui.text(this, "Path inside Linux", 12.5f, Ui.DIM), Ui.lp(top = 12, c = this))
        val guest = Ui.input(this, "/docs", "/docs", plain = true)
        box.addView(guest, Ui.lp(top = 4, c = this))
        val err = Ui.text(this, "", 12.5f, Ui.ERR)
        box.addView(err, Ui.lp(top = 8, c = this))
        Ui.modal(this, "Bind a folder", box,
            Ui.Btn("Cancel") { d -> d.dismiss() },
            Ui.Btn("Add", primary = true) { d ->
                val h = host.text.toString().trim().trimEnd('/'); val g = guest.text.toString().trim().trimEnd('/')
                val reserved = listOf("/", "/proc", "/sys", "/dev", "/bin", "/usr", "/etc", "/lib", "/sbin", "/root", "/tmp", "/opt", "/var", "/run")
                when {
                    !h.startsWith("/") || !File(h).isDirectory -> err.text = "That phone folder does not exist or cannot be read."
                    !g.startsWith("/") || g.length < 2 || g.contains(' ') || g.contains("'") || reserved.any { g == it } -> err.text = "Pick a free path such as /docs or /mnt/phone."
                    Linux.mounts(this).any { it.guest == g } -> err.text = "That Linux path is already used."
                    else -> { Linux.saveMounts(this, Linux.mounts(this) + Linux.Mount(h, g)); d.dismiss(); refresh() }
                }
            }).show()
    }
}
