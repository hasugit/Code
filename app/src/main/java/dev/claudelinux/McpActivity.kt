package dev.claudelinux

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

/** Manage the MCP servers that get written into Claude Code's config at every session start. */
class McpActivity : Activity() {
    private fun dp(v: Int) = Ui.dp(this, v)
    private lateinit var listBox: LinearLayout
    private lateinit var summary: TextView

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG) }
        val hdr = Ui.header(this, "MCP servers", "") { finish() }
        summary = hdr.second
        summary.visibility = View.VISIBLE
        root.addView(hdr.first, Ui.lp())
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(4), dp(16), dp(28)) }

        col.addView(Ui.text(this,
            "MCP servers give Claude extra tools, like docs lookup, memory, GitHub or file access. " +
                "Enabled servers are added to Claude Code when you open a new session. " +
                "Inside Claude, type /mcp to see their status.", 13f, Ui.DIM).apply { setLineSpacing(0f, 1.15f) },
            Ui.lp(top = 14, c = this))

        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(listBox, Ui.lp(top = 14, c = this))

        col.addView(Ui.primary(this, "＋  Add server") { editDialog(null) }, Ui.lp(top = 14, c = this))
        col.addView(Ui.ghost(this, "Browse presets") { presets() }, Ui.lp(top = 10, c = this))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Ui.ghost(this, "Import JSON") { importDialog() }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(5) })
        row.addView(Ui.ghost(this, "Copy as JSON") { exportJson() }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(5) })
        col.addView(row, Ui.lp(top = 10, c = this))

        col.addView(Ui.text(this,
            "Local (stdio) servers run inside Linux, usually with npx, so they need internet the first time. " +
                "If you use Custom network mode, allow registry.npmjs.org. Remote (http / sse) servers are reached directly by Claude Code. " +
                "Servers you add yourself with `claude mcp add` in the terminal are left alone.", 12f, Ui.DIM).apply { setLineSpacing(0f, 1.15f) },
            Ui.lp(top = 18, c = this))

        root.addView(ScrollView(this).apply {
            isFillViewport = true; isVerticalScrollBarEnabled = false
            addView(col, ViewGroup.LayoutParams(-1, -2))
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        refresh()
    }

    private fun refresh() {
        val all = Mcp.load(this)
        summary.text = when {
            all.isEmpty() -> "No servers yet"
            else -> "${all.count { it.enabled }} of ${all.size} enabled"
        }
        summary.setTextColor(if (all.any { it.enabled }) Ui.OK else Ui.DIM)
        listBox.removeAllViews()
        if (all.isEmpty()) {
            val empty = Ui.card(this).apply { gravity = Gravity.CENTER }
            empty.addView(Ui.text(this, "Nothing here yet", 15f, Ui.TEXT, true).apply { gravity = Gravity.CENTER })
            empty.addView(Ui.text(this, "Try a preset such as Context7 (live library docs) or Memory.", 13f, Ui.DIM).apply { gravity = Gravity.CENTER },
                Ui.lp(top = 4, c = this))
            listBox.addView(empty, Ui.lp())
            return
        }
        for (s in all) listBox.addView(serverCard(s, all), Ui.lp().apply { bottomMargin = dp(10) })
    }

    private fun serverCard(s: McpServer, all: MutableList<McpServer>): LinearLayout {
        val card = Ui.card(this)
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val nameRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val nameView = Ui.text(this, s.name, 15.5f, if (s.enabled) Ui.TEXT else Ui.DIM, true)
        nameRow.addView(nameView)
        nameRow.addView(Ui.badge(this, s.type, if (s.type == "stdio") Ui.OK else Ui.ACCENT),
            Ui.lp(-2, -2).apply { leftMargin = dp(8) })
        col.addView(nameRow)
        col.addView(Ui.text(this, s.summary(), 12f, Ui.DIM).apply {
            setTypeface(android.graphics.Typeface.MONOSPACE); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
        }, Ui.lp(top = 3, c = this))
        top.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        val sw = Ui.toggle(this, s.enabled) { on ->
            s.enabled = on; Mcp.save(this, all)
            if (on && Mcp.hasPlaceholder(s)) Toast.makeText(this, "Replace the YOUR_… placeholder first. This server is skipped until you do.", Toast.LENGTH_LONG).show()
            nameView.setTextColor(if (on) Ui.TEXT else Ui.DIM)
            summary.text = "${all.count { it.enabled }} of ${all.size} enabled"
            summary.setTextColor(if (all.any { it.enabled }) Ui.OK else Ui.DIM)
        }
        top.addView(sw, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(10) })
        card.addView(top, Ui.lp())
        card.isClickable = true
        card.setOnClickListener { Ui.tap(card); editDialog(s) }
        return card
    }

    // ---------- add / edit ----------
    private fun editDialog(existing: McpServer?) {
        val all = Mcp.load(this)
        val target = existing?.let { e -> all.firstOrNull { it.name == e.name } }
        var type: String? = target?.type

        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun label(t: String, top: Int = 12) = box.addView(Ui.text(this, t, 12f, Ui.DIM), Ui.lp(top = top, c = this))

        label("Name", 0)
        val name = Ui.input(this, target?.name ?: "", "e.g. memory", plain = true)
        box.addView(name, Ui.lp())

        label("Type")
        val stdioBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val remoteBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val typeDd = Ui.dropdown(this, "Server type", listOf(
            Ui.Opt("stdio", "Local (stdio)", "Runs a command inside Linux, e.g. npx"),
            Ui.Opt("http", "Remote (http)", "Streamable HTTP address"),
            Ui.Opt("sse", "Remote (sse)", "Server-sent events address")
        ), type, "Select server type…") {
            type = it; Ui.show(stdioBox, it == "stdio"); Ui.show(remoteBox, it != "stdio")
        }
        box.addView(typeDd, Ui.lp(top = 6, c = this))

        // stdio fields
        stdioBox.addView(Ui.text(this, "Command", 12f, Ui.DIM), Ui.lp(top = 12, c = this))
        val cmd = Ui.input(this, target?.command ?: "", "npx -y @modelcontextprotocol/server-memory")
        stdioBox.addView(cmd, Ui.lp())
        stdioBox.addView(Ui.text(this, "Environment variables (KEY=VALUE per line, optional)", 12f, Ui.DIM), Ui.lp(top = 12, c = this))
        val env = Ui.input(this, target?.env ?: "", "API_KEY=...", multiline = true)
        stdioBox.addView(env, Ui.lp())
        box.addView(stdioBox, Ui.lp())

        // remote fields
        remoteBox.addView(Ui.text(this, "URL", 12f, Ui.DIM), Ui.lp(top = 12, c = this))
        val url = Ui.input(this, target?.url ?: "", "https://example.com/mcp")
        remoteBox.addView(url, Ui.lp())
        remoteBox.addView(Ui.text(this, "Headers (Name: value per line, optional)", 12f, Ui.DIM), Ui.lp(top = 12, c = this))
        val headers = Ui.input(this, target?.headers ?: "", "Authorization: Bearer ...", multiline = true)
        headers.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        remoteBox.addView(headers, Ui.lp())
        val status = Ui.text(this, "", 12.5f, Ui.DIM)
        remoteBox.addView(Ui.ghost(this, "Test connection") {
            val probe = McpServer(name.text.toString().trim().ifEmpty { "test" }, type ?: "http", url = url.text.toString(), headers = headers.text.toString())
            if (!probe.url.trim().startsWith("http")) { status.text = "Enter a URL first"; status.setTextColor(Ui.ERR); return@ghost }
            status.text = "Testing…"; status.setTextColor(Ui.DIM)
            thread {
                val r = Mcp.test(probe)
                runOnUiThread { status.text = (if (r.first) "✓ " else "✗ ") + r.second; status.setTextColor(if (r.first) Ui.OK else Ui.ERR) }
            }
        }, Ui.lp(top = 12, c = this))
        remoteBox.addView(status, Ui.lp(top = 6, c = this))
        box.addView(remoteBox, Ui.lp())
        Ui.show(stdioBox, type == "stdio"); Ui.show(remoteBox, type != null && type != "stdio")

        val error = Ui.text(this, "", 12.5f, Ui.ERR)
        Ui.show(error, false)
        box.addView(error, Ui.lp(top = 10, c = this))

        val buttons = mutableListOf<Ui.Btn>()
        buttons += Ui.Btn("Cancel") { d -> d.dismiss() }
        if (target != null) buttons += Ui.Btn("Delete") { d ->
            d.dismiss()
            Ui.confirm(this, "Delete ${target.name}?", "It will be removed from Claude Code the next time you open a session.", "Delete", danger = true) {
                all.removeAll { it.name == target.name }; Mcp.save(this, all); refresh()
            }
        }
        buttons += Ui.Btn("Save", primary = true) { d ->
            val t = type
            if (t == null) { typeDd.flagMissing(true); error.text = "Choose a server type first."; Ui.show(error, true); return@Btn }
            val s = McpServer(
                name.text.toString().trim(), t, cmd.text.toString().trim(), url.text.toString().trim(),
                env.text.toString().trim(), headers.text.toString().trim(), target?.enabled ?: true
            )
            // A preset that needed a key is switched on as soon as the placeholder has been filled in.
            if (target != null && !target.enabled && Mcp.hasPlaceholder(target) && !Mcp.hasPlaceholder(s)) s.enabled = true
            val others = all.filter { it.name != target?.name }
            val msg = Mcp.validate(s, others)
            if (msg != null) { error.text = msg; Ui.show(error, true); return@Btn }
            val i = all.indexOfFirst { it.name == target?.name }
            if (i >= 0) all[i] = s else all += s
            Mcp.save(this, all); refresh(); d.dismiss()
            Toast.makeText(this, "Saved. Applies to new Claude sessions.", Toast.LENGTH_SHORT).show()
        }
        Ui.modal(this, if (target == null) "Add MCP server" else "Edit ${target.name}", box, *buttons.toTypedArray()).show()
    }

    // ---------- presets ----------
    private fun presets() {
        val have = Mcp.load(this).map { it.name }.toSet()
        Ui.sheet(this, "Presets") { box, close ->
            for (grp in listOf("Popular" to Mcp.PRESETS, "Built-in tools (from Taixu)" to Mcp.TAIXU_PRESETS)) {
            box.addView(Ui.groupLabel(this, grp.first), Ui.lp(top = 10, c = this))
            for (p in grp.second) {
                val added = p.server.name in have
                val sub = p.blurb + if (p.needs.isNotEmpty() && !added) "\n⚠ ${p.needs}" else ""
                box.addView(Ui.navRow(this, if (added) "✓" else "＋", p.label + if (added) "  (added)" else "", sub) {
                    if (added) { Toast.makeText(this, "Already added", Toast.LENGTH_SHORT).show(); return@navRow }
                    close()
                    val all = Mcp.load(this)
                    val copy = McpServer(p.server.name, p.server.type, p.server.command, p.server.url, p.server.env, p.server.headers, p.needs.isEmpty())
                    all += copy
                    Mcp.save(this, all); refresh()
                    if (p.needs.isNotEmpty()) {
                        Toast.makeText(this, p.needs, Toast.LENGTH_LONG).show()
                        editDialog(copy)
                    } else Toast.makeText(this, "${p.label} added", Toast.LENGTH_SHORT).show()
                }, Ui.lp())
            }
            }
        }.show()
    }

    // ---------- import / export ----------
    private fun importDialog() {
        val clip = try {
            getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
        } catch (_: Exception) { "" }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(Ui.text(this, "Paste the JSON from a server's README, in the usual {\"mcpServers\": {...}} format.", 13f, Ui.DIM))
        val et = Ui.input(this, if (clip.trimStart().startsWith("{")) clip else "", "{\"mcpServers\": {\"name\": {\"command\": \"npx\", \"args\": [...]}}}", multiline = true)
        et.minLines = 6
        box.addView(et, Ui.lp(top = 10, c = this))
        val error = Ui.text(this, "", 12.5f, Ui.ERR)
        Ui.show(error, false)
        box.addView(error, Ui.lp(top = 8, c = this))
        Ui.modal(this, "Import JSON", box,
            Ui.Btn("Cancel") { d -> d.dismiss() },
            Ui.Btn("Import", primary = true) { d ->
                try {
                    val found = Mcp.parseImport(et.text.toString())
                    if (found.isEmpty()) throw Exception("No servers found in that JSON.")
                    val all = Mcp.load(this)
                    var added = 0; var replaced = 0
                    for (s in found) {
                        if (Mcp.validate(s, emptyList()) != null) continue
                        val i = all.indexOfFirst { it.name.equals(s.name, ignoreCase = true) }
                        if (i >= 0) { all[i] = s; replaced++ } else { all += s; added++ }
                    }
                    if (added + replaced == 0) throw Exception("Those servers have missing or invalid fields.")
                    Mcp.save(this, all); refresh(); d.dismiss()
                    Toast.makeText(this, "Imported $added new, updated $replaced", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    error.text = "Could not import: ${e.message}"; Ui.show(error, true)
                }
            }
        ).show()
    }

    private fun exportJson() {
        if (Mcp.load(this).isEmpty()) { Toast.makeText(this, "Nothing to copy yet", Toast.LENGTH_SHORT).show(); return }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("mcp", Mcp.exportJson(this)))
        Toast.makeText(this, "Copied. Note: it contains any keys you entered.", Toast.LENGTH_LONG).show()
    }
}
