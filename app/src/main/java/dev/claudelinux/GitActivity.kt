package dev.claudelinux

import android.app.Activity
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.net.URLEncoder
import kotlin.concurrent.thread

/**
 * Git screen for one project (idea from WanXiang's Git workbench): branch and changes, line diffs,
 * stage / unstage / discard, commit, branches, history with commit details, author identity and a
 * saved sign-in token. Pull, push and fetch run in a terminal tab so you see progress and prompts.
 * Everything shells out to the real `git` inside Linux.
 */
class GitActivity : Activity() {
    private companion object {
        const val SPLIT = "@@CCSPLIT@@"
        val BRANCH_OK = Regex("^[A-Za-z0-9._/-]+$")
        val HOST_OK = Regex("^[A-Za-z0-9.-]+$")
        val HASH = Regex("\\b[0-9a-f]{7,40}\\b")
        // Defined once so every call tolerates files owned by another uid and prints paths as they are.
        const val PRE = "g() { git -c core.quotepath=off -c 'safe.directory=*' \"\$@\"; }\n"
    }

    private class Change(val x: Char, val y: Char, val path: String) {
        val untracked: Boolean get() = x == '?' && y == '?'
        val staged: Boolean get() = !untracked && x != ' '
        val unstaged: Boolean get() = untracked || y != ' '
    }

    private lateinit var dir: String
    private lateinit var subtitle: TextView
    private lateinit var changesBox: LinearLayout
    private lateinit var logBox: LinearLayout
    private lateinit var status: TextView
    private var head = ""
    private var changes: List<Change> = emptyList()

    private fun dp(v: Int) = Ui.dp(this, v)
    private fun q(s: String) = GuestExec.q(s)

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        dir = intent.getStringExtra("dir") ?: "/root/work"
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG) }
        val hdr = Ui.header(this, dir.substringAfterLast('/'), "Loading…") { finish() }
        subtitle = hdr.second
        root.addView(hdr.first, Ui.lp())
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(4), dp(16), dp(28)) }
        root.addView(ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(box) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        box.addView(bar(
            "Stage all" to { simple("g add -A") },
            "Unstage all" to { simple("g reset -q") },
            "Commit…" to { commitDialog() },
            "Branches" to { branchesSheet() }
        ), Ui.lp(top = 4, c = this))
        box.addView(bar(
            "Pull" to { terminal("Pull", "git pull") },
            "Push" to { push() },
            "Fetch" to { terminal("Fetch", "git fetch --all --prune") },
            "Identity" to { identityDialog() },
            "Sign in" to { signInDialog() }
        ), Ui.lp(top = 8, c = this))

        status = Ui.text(this, "", 13f, Ui.DIM)
        box.addView(status, Ui.lp(top = 8, c = this))
        box.addView(Ui.groupLabel(this, "Changes"), Ui.lp(top = 12, c = this))
        changesBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(changesBox, Ui.lp())
        box.addView(Ui.groupLabel(this, "History"), Ui.lp(top = 16, c = this))
        logBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(logBox) }, Ui.lp())
    }

    override fun onResume() { super.onResume(); refresh() }

    private fun bar(vararg items: Pair<String, () -> Unit>): HorizontalScrollView {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((t, a) in items) row.addView(Ui.chip(this, t) { a() }, Ui.lp(-2, -2).apply { rightMargin = dp(8) })
        return HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(row) }
    }

    // ---------- running git ----------
    private fun script(cmd: String) = "cd ${q(dir)} || exit 3\n$PRE$cmd"

    private fun runGit(cmd: String, timeoutSec: Long = 40, done: (GuestExec.Result) -> Unit) {
        thread {
            val r = GuestExec.run(this, script(cmd), timeoutSec)
            runOnUiThread { done(r) }
        }
    }

    /** Run, then reload; show git's own message only when it failed. */
    private fun simple(cmd: String, ok: String? = null) {
        status.text = "Working…"
        runGit(cmd) { r ->
            status.text = if (r.ok) (ok ?: "") else ""
            if (!r.ok) showText("Git said", r.out.trim().ifEmpty { "Failed (exit ${r.code})" })
            refresh()
        }
    }

    private fun terminal(title: String, gitCmd: String) {
        if (!Linux.ready(this)) { Toast.makeText(this, "Finish installing Linux first", Toast.LENGTH_LONG).show(); return }
        Pending.shell = Pair(title, "cd ${q(dir)} && git -c 'safe.directory=*' $gitCmd; rc=\$?; echo; echo \"[\$rc] finished\"; read -r -p 'Press Enter to close ' _")
        GuestExec.toMain(this)
    }

    private fun push() = terminal("Push", if (head.contains("...")) "push" else "push -u origin HEAD")

    // ---------- loading ----------
    private fun refresh() {
        if (!Linux.extracted(this)) { subtitle.text = "Install Linux first"; return }
        val cmd = "g rev-parse --is-inside-work-tree >/dev/null 2>&1 || { echo '@@NOREPO'; exit 0; }\n" +
            "g status --porcelain=v1 -b -z\n" +
            "printf '\\n$SPLIT\\n'\n" +
            "g log --graph --oneline --decorate --all -n 60 --color=never 2>&1"
        runGit(cmd) { r -> render(r.out) }
    }

    private fun render(out: String) {
        changesBox.removeAllViews(); logBox.removeAllViews()
        if (out.contains("@@NOREPO")) {
            subtitle.text = "Not a Git repository"
            changesBox.addView(Ui.text(this, "This folder is not a Git repository yet.", 13.5f, Ui.DIM), Ui.lp())
            changesBox.addView(Ui.primary(this, "Run git init") { simple("g init -q", "Repository created.") }, Ui.lp(top = 8, c = this))
            return
        }
        val cut = out.indexOf(SPLIT)
        val st = if (cut >= 0) out.substring(0, cut) else out
        val log = if (cut >= 0) out.substring(cut + SPLIT.length).trim('\n', '\r') else ""
        val parts = st.split('\u0000')
        val list = ArrayList<Change>()
        var i = 0
        head = ""
        while (i < parts.size) {
            val e = parts[i]; i++
            if (e.startsWith("## ")) { head = e.substring(3); continue }
            if (e.length < 4 || e[2] != ' ') continue
            list += Change(e[0], e[1], e.substring(3))
            if (e[0] == 'R' || e[0] == 'C' || e[1] == 'R' || e[1] == 'C') i++   // next entry is the old name
        }
        changes = list
        subtitle.text = head.ifEmpty { "Git" }

        if (list.isEmpty()) changesBox.addView(Ui.text(this, "Working tree clean.", 13.5f, Ui.DIM), Ui.lp(top = 2, c = this))
        for (c in list) {
            val glyph = if (c.untracked) "?" else (if (c.y != ' ') c.y else c.x).toString()
            val sub = when {
                c.untracked -> "untracked"
                c.staged && c.y != ' ' -> "staged, changed again since"
                c.staged -> "staged"
                else -> "not staged"
            }
            changesBox.addView(Ui.navRow(this, glyph, c.path, sub) { changeMenu(c) }, Ui.lp())
        }

        val lines = log.lines().filter { it.isNotBlank() }
        if (lines.isEmpty() || lines.first().startsWith("fatal:")) {
            logBox.addView(Ui.text(this, "No commits yet.", 13.5f, Ui.DIM), Ui.lp(top = 2, c = this))
        } else for (l in lines) logBox.addView(logLine(l))
    }

    private fun logLine(l: String): TextView {
        val sp = SpannableStringBuilder(l)
        val s = l.indexOf('('); val e = l.indexOf(')', s + 1)
        if (s >= 0 && e > s) sp.setSpan(ForegroundColorSpan(Ui.ACCENT), s, e + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val hash = HASH.find(l)?.value
        return TextView(this).apply {
            text = sp; textSize = 11.5f; setTextColor(Ui.TEXT); typeface = Typeface.MONOSPACE
            setPadding(dp(6), dp(6), dp(12), dp(6)); minHeight = dp(34); setSingleLine(true)
            if (hash != null) { isClickable = true; setOnClickListener { Ui.tap(this); commitDetails(hash) } }
        }
    }

    // ---------- file actions ----------
    private fun changeMenu(c: Change) {
        Ui.sheet(this, c.path) { box, close ->
            box.addView(Ui.navRow(this, "≡", "View changes") { close(); showDiff(c) }, Ui.lp())
            if (c.unstaged) box.addView(Ui.navRow(this, "＋", "Stage") { close(); simple("g add -- ${q(c.path)}") }, Ui.lp())
            if (c.staged) box.addView(Ui.navRow(this, "−", "Unstage") { close(); simple("g reset -q -- ${q(c.path)}") }, Ui.lp())
            if (c.unstaged) box.addView(Ui.navRow(this, "↺", if (c.untracked) "Delete this new file" else "Discard changes", "Cannot be undone", danger = true) {
                close()
                Ui.confirm(this, "Discard changes?", if (c.untracked) "Deletes ${c.path}." else "Your edits to ${c.path} are lost.", "Discard", danger = true) {
                    simple(if (c.untracked) "g clean -fq -- ${q(c.path)}" else "g checkout -- ${q(c.path)}")
                }
            }, Ui.lp())
        }.show()
    }

    private fun showDiff(c: Change) {
        status.text = "Loading…"
        val p = q(c.path)
        val cmd = if (c.untracked) "g diff --no-index --no-color -- /dev/null $p | head -c 30000"
                  else "{ g diff HEAD --no-color -- $p 2>/dev/null || g diff --cached --no-color -- $p; } | head -c 30000"
        runGit(cmd) { r ->
            status.text = ""
            val t = r.out.ifBlank { "No textual changes (binary file or mode change)." }
            showText(c.path, t, diff = true)
        }
    }

    private fun commitDetails(hash: String) {
        status.text = "Loading…"
        runGit("g show --stat --patch --no-color -n 1 $hash | head -c 30000") { r ->
            status.text = ""
            showText(hash, r.out.ifBlank { "Nothing to show." }, diff = true)
        }
    }

    private fun showText(title: String, text: String, diff: Boolean = false) {
        val body: CharSequence = if (diff) colorDiff(text) else text
        val tv = TextView(this).apply {
            this.text = body; textSize = 11.5f; setTextColor(Ui.TEXT); typeface = Typeface.MONOSPACE; setTextIsSelectable(true)
        }
        Ui.modal(this, title, tv, Ui.Btn("Close", primary = true) { d -> d.dismiss() }).show()
    }

    private fun colorDiff(t: String): CharSequence {
        val sb = SpannableStringBuilder()
        for (line in t.lines()) {
            val start = sb.length
            sb.append(line).append('\n')
            val col = when {
                line.startsWith("+++") || line.startsWith("---") || line.startsWith("diff ") || line.startsWith("index ") -> Ui.DIM
                line.startsWith("+") -> Ui.OK
                line.startsWith("-") -> Ui.ERR
                line.startsWith("@@") -> Ui.ACCENT
                else -> null
            }
            if (col != null) sb.setSpan(ForegroundColorSpan(col), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sb
    }

    // ---------- commit ----------
    private fun commitDialog() {
        var stageAll = true
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val msg = Ui.input(this, "", "Commit message", multiline = true, plain = true)
        col.addView(msg, Ui.lp())
        col.addView(Ui.switchRow(this, "Stage all changes first", "Same as Stage all, then commit", stageAll) { stageAll = it }.first, Ui.lp(top = 8, c = this))
        Ui.modal(this, "Commit", col,
            Ui.Btn("Cancel") { d -> d.dismiss() },
            Ui.Btn("Commit", primary = true) ok@{ d ->
                val m = msg.text.toString().trim()
                if (m.isEmpty()) { Toast.makeText(this, "Write a message", Toast.LENGTH_SHORT).show(); return@ok }
                d.dismiss()
                val f = GuestExec.hostFile(this, "/tmp/cc-commit-msg.txt")
                try { f.parentFile?.mkdirs(); f.writeText(m + "\n") } catch (e: Exception) { Toast.makeText(this, "Could not write the message: ${e.message}", Toast.LENGTH_LONG).show(); return@ok }
                status.text = "Committing…"
                runGit((if (stageAll) "g add -A\n" else "") + "g commit -F /tmp/cc-commit-msg.txt 2>&1; rc=\$?; rm -f /tmp/cc-commit-msg.txt; exit \$rc") { r ->
                    status.text = ""
                    if (r.ok) { status.text = "Committed."; refresh() }
                    else {
                        showText("Git said", r.out.trim().ifEmpty { "Commit failed (exit ${r.code})" })
                        if (r.out.contains("who you are") || r.out.contains("empty ident") || r.out.contains("user.email")) identityDialog()
                        refresh()
                    }
                }
            }).show()
    }

    // ---------- branches ----------
    private fun branchesSheet() {
        status.text = "Loading…"
        runGit("g for-each-ref --format='%(HEAD)%(refname)' refs/heads refs/remotes") { r ->
            status.text = ""
            val locals = ArrayList<Pair<String, Boolean>>(); val remotes = ArrayList<String>()
            for (raw in r.out.lines()) {
                if (raw.length < 2) continue
                val cur = raw[0] == '*'
                val ref = raw.substring(1).trim()
                when {
                    ref.startsWith("refs/heads/") -> locals += Pair(ref.removePrefix("refs/heads/"), cur)
                    ref.startsWith("refs/remotes/") && !ref.endsWith("/HEAD") && remotes.size < 80 -> remotes += ref.removePrefix("refs/remotes/")
                }
            }
            Ui.sheet(this, "Branches") { box, close ->
                box.addView(Ui.navRow(this, "＋", "New branch…", "From the current commit") { close(); newBranchDialog() }, Ui.lp())
                for ((n, cur) in locals) box.addView(Ui.navRow(this, if (cur) "✓" else "⎇", n, if (cur) "current" else "") {
                    close(); if (!cur) simple("g checkout ${q(n)}", "Switched to $n.")
                }, Ui.lp())
                val localNames = locals.map { it.first }.toSet()
                val remoteOnly = remotes.filter { it.substringAfter('/') !in localNames }
                if (remoteOnly.isNotEmpty()) {
                    box.addView(Ui.groupLabel(this, "On the remote"), Ui.lp(top = 10, c = this))
                    for (n in remoteOnly) box.addView(Ui.navRow(this, "☁", n, "Creates a local branch") {
                        close(); simple("g checkout --track ${q(n)}", "Switched to ${n.substringAfter('/')}.")
                    }, Ui.lp())
                }
            }.show()
        }
    }

    private fun newBranchDialog() {
        val et = Ui.input(this, "", "feature/my-change", plain = true)
        Ui.modal(this, "New branch", et,
            Ui.Btn("Cancel") { d -> d.dismiss() },
            Ui.Btn("Create", primary = true) ok@{ d ->
                val n = et.text.toString().trim()
                if (!BRANCH_OK.matches(n) || n.startsWith("-")) { Toast.makeText(this, "Use letters, digits, . _ - /", Toast.LENGTH_LONG).show(); return@ok }
                d.dismiss(); simple("g checkout -b ${q(n)}", "Created $n.")
            }).show()
    }

    // ---------- identity and sign-in ----------
    private fun identityDialog() {
        runGit("g config --global user.name; echo $SPLIT; g config --global user.email") { r ->
            val name = r.out.substringBefore(SPLIT).trim()
            val mail = r.out.substringAfter(SPLIT, "").trim()
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val n = Ui.input(this, name, "Your name", plain = true)
            val e = Ui.input(this, mail, "you@example.com", plain = true)
            col.addView(Ui.text(this, "Shown as the author of your commits.", 12f, Ui.DIM), Ui.lp())
            col.addView(n, Ui.lp(top = 8, c = this)); col.addView(e, Ui.lp(top = 8, c = this))
            Ui.modal(this, "Author identity", col,
                Ui.Btn("Cancel") { d -> d.dismiss() },
                Ui.Btn("Save", primary = true) ok@{ d ->
                    val nn = n.text.toString().trim(); val ee = e.text.toString().trim()
                    if (nn.isEmpty() || ee.isEmpty()) { Toast.makeText(this, "Fill in both fields", Toast.LENGTH_SHORT).show(); return@ok }
                    d.dismiss(); simple("g config --global user.name ${q(nn)} && g config --global user.email ${q(ee)}", "Identity saved.")
                }).show()
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun signInDialog() {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val host = Ui.input(this, "github.com", "github.com", plain = true)
        val user = Ui.input(this, "", "Username", plain = true)
        val token = Ui.input(this, "", "Personal access token", secret = true)
        col.addView(Ui.text(this, "Saves a token so push, pull and clone work on private repositories. It is kept as plain text in this app's private storage, like your API key.", 12f, Ui.DIM), Ui.lp())
        col.addView(host, Ui.lp(top = 8, c = this)); col.addView(user, Ui.lp(top = 8, c = this)); col.addView(token, Ui.lp(top = 8, c = this))
        fun hostOk(): String? { val h = host.text.toString().trim(); return if (HOST_OK.matches(h)) h else { Toast.makeText(this, "Enter a host like github.com", Toast.LENGTH_SHORT).show(); null } }
        Ui.modal(this, "Sign in for push and clone", col,
            Ui.Btn("Cancel") { d -> d.dismiss() },
            Ui.Btn("Remove") rm@{ d -> val h = hostOk() ?: return@rm; d.dismiss(); storeToken(h, null, null) },
            Ui.Btn("Save", primary = true) ok@{ d ->
                val h = hostOk() ?: return@ok
                val u = user.text.toString().trim(); val t = token.text.toString().trim()
                if (u.isEmpty() || t.isEmpty()) { Toast.makeText(this, "Enter username and token", Toast.LENGTH_SHORT).show(); return@ok }
                d.dismiss(); storeToken(h, u, t)
            }).show()
    }

    private fun storeToken(host: String, user: String?, token: String?) {
        thread {
            val msg = try {
                val f = GuestExec.hostFile(this, "/root/.git-credentials")
                val keep = if (f.isFile) f.readLines().filter { it.isNotBlank() && !it.trimEnd().endsWith("@$host") } else emptyList()
                val all = if (user != null && token != null) keep + "https://${enc(user)}:${enc(token)}@$host" else keep
                f.parentFile?.mkdirs()
                f.writeText(if (all.isEmpty()) "" else all.joinToString("\n") + "\n")
                if (user != null) GuestExec.run(this, "git config --global credential.helper store")
                if (user != null) "Saved for $host." else "Removed the saved sign-in for $host."
            } catch (e: Exception) { "Could not save: ${e.message}" }
            runOnUiThread { status.text = msg }
        }
    }
}
