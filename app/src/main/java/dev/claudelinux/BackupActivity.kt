package dev.claudelinux

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/** Backup / restore (settings, MCP servers, snippets, Claude config, chats) and model profile import / export. */
class BackupActivity : Activity() {
    private companion object {
        const val REQ_BACKUP = 201
        const val REQ_RESTORE = 202
        const val REQ_PROF_SAVE = 203
        const val REQ_PROF_OPEN = 204
    }

    private var settings = true
    private var mcp = true
    private var snippets = true
    private var claudeCfg = true
    private var chats = true
    private var secrets = false
    private var profKeys = false
    private var restoreUri: Uri? = null
    private var profileText: String? = null
    private lateinit var status: TextView

    private fun dp(v: Int) = Ui.dp(this, v)
    private fun toast(t: String) = runOnUiThread { Toast.makeText(this, t, Toast.LENGTH_LONG).show() }
    private fun stamp() = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG) }
        root.addView(Ui.header(this, "Backup and profiles", "Settings, MCP servers, chats, model profiles") { finish() }.first, Ui.lp())
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(6), dp(16), dp(28)) }
        root.addView(ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(box) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        // ----- backup -----
        box.addView(Ui.groupLabel(this, "Back up to a ZIP file"), Ui.lp(top = 8, c = this))
        val card = Ui.card(this)
        fun sw(title: String, sub: String, cur: Boolean, set: (Boolean) -> Unit) =
            card.addView(Ui.switchRow(this, title, sub, cur) { set(it) }.first, Ui.lp())
        sw("Settings and provider presets", "Endpoint, models, behaviour, network rules", settings) { settings = it }
        sw("MCP servers", "Your list; secret-looking values are replaced by YOUR_… placeholders", mcp) { mcp = it }
        sw("Snippets and recent messages", "From the command palette", snippets) { snippets = it }
        sw("Claude config", "CLAUDE.md, settings.json, commands, agents, skills", claudeCfg) { claudeCfg = it }
        sw("Chats", "Saved conversations so you can continue them later", chats) { chats = it }
        sw("Include API keys and tokens", "Written in plain text. Leave off unless you keep the file private", secrets) { secrets = it }
        box.addView(card, Ui.lp())
        box.addView(Ui.primary(this, "Create backup…") { startBackup() }, Ui.lp(top = 12, c = this))
        box.addView(Ui.text(this, "Not included: the Linux system itself and your project files. Copy those with Transfer files.", 12f, Ui.DIM), Ui.lp(top = 8, c = this))

        // ----- restore -----
        box.addView(Ui.groupLabel(this, "Restore from a backup"), Ui.lp(top = 22, c = this))
        box.addView(Ui.ghost(this, "Choose a backup file…") { pick(REQ_RESTORE, "application/zip") }, Ui.lp(top = 4, c = this))
        box.addView(Ui.text(this, "You see what would be added first. Existing chats and files are never replaced; settings you already have are kept unless you choose to overwrite them.", 12f, Ui.DIM), Ui.lp(top = 8, c = this))

        // ----- model profiles -----
        box.addView(Ui.groupLabel(this, "Model profiles (JSON)"), Ui.lp(top = 22, c = this))
        val pc = Ui.card(this)
        pc.addView(Ui.switchRow(this, "Include API keys", "Plain text in the file. Off by default", profKeys) { profKeys = it }.first, Ui.lp())
        box.addView(pc, Ui.lp())
        box.addView(Ui.ghost(this, "Export profiles…") { exportProfiles() }, Ui.lp(top = 10, c = this))
        box.addView(Ui.ghost(this, "Share profiles…") { shareProfiles() }, Ui.lp(top = 8, c = this))
        box.addView(Ui.ghost(this, "Import profiles…") { pick(REQ_PROF_OPEN, "*/*") }, Ui.lp(top = 8, c = this))
        box.addView(Ui.text(this, "Exports your current connection and every saved preset, so you can move a model setup to another phone.", 12f, Ui.DIM), Ui.lp(top = 8, c = this))

        status = Ui.text(this, "", 13f, Ui.DIM)
        box.addView(status, Ui.lp(top = 16, c = this))
    }

    private fun say(t: String) = runOnUiThread { status.text = t }

    private fun pick(req: Int, type: String) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); this.type = type }
        try { startActivityForResult(i, req) } catch (_: Exception) { toast("No file picker found on this phone") }
    }

    private fun create(req: Int, name: String, type: String) {
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); this.type = type; putExtra(Intent.EXTRA_TITLE, name) }
        try { startActivityForResult(i, req) } catch (_: Exception) { toast("No file picker found on this phone") }
    }

    private fun startBackup() {
        if (!Linux.extracted(this) && claudeCfg) { /* config simply has nothing to include */ }
        create(REQ_BACKUP, "claude-code-backup-${stamp()}.zip", "application/zip")
    }

    private fun exportProfiles() = create(REQ_PROF_SAVE, "claude-code-profiles-${stamp()}.json", "application/json")

    private fun shareProfiles() {
        val text = Backup.exportProfiles(this, profKeys)
        val i = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text); putExtra(Intent.EXTRA_SUBJECT, "Claude Code model profiles") }
        startActivity(Intent.createChooser(i, "Share profiles"))
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        when (requestCode) {
            REQ_BACKUP -> {
                val o = Backup.Options(settings, mcp, snippets, claudeCfg, chats, secrets)
                say("Creating backup…")
                thread {
                    try {
                        val r = contentResolver.openOutputStream(uri)?.use { Backup.create(this, it, o) } ?: throw Exception("Could not open the file")
                        say("Backup saved.\n\n" + r.summary())
                    } catch (e: Exception) { say("Backup failed: ${e.message}") }
                }
            }
            REQ_RESTORE -> {
                restoreUri = uri
                say("Reading backup…")
                thread {
                    try {
                        val r = Backup.run(this, { contentResolver.openInputStream(uri)!! }, overwrite = false, dry = true)
                        runOnUiThread { confirmRestore(uri, r) }
                    } catch (e: Exception) { say("Could not read the backup: ${e.message}") }
                }
            }
            REQ_PROF_SAVE -> {
                thread {
                    try {
                        contentResolver.openOutputStream(uri)?.use { it.write(Backup.exportProfiles(this, profKeys).toByteArray()) }
                        say("Profiles saved" + if (profKeys) " (with API keys in plain text)." else " (without API keys).")
                    } catch (e: Exception) { say("Export failed: ${e.message}") }
                }
            }
            REQ_PROF_OPEN -> {
                thread {
                    try {
                        val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: throw Exception("Could not open the file")
                        val r = Backup.importProfiles(this, text, update = false, dry = true)
                        profileText = text
                        runOnUiThread { confirmProfiles(r) }
                    } catch (e: Exception) { say("Could not read the profiles: ${e.message}") }
                }
            }
        }
    }

    private fun confirmRestore(uri: Uri, r: Backup.Report) {
        status.text = ""
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(Ui.text(this, "This backup would add:\n\n" + r.summary(), 13.5f, Ui.TEXT))
        val sw = Ui.switchRow(this, "Overwrite existing", "Replace presets, MCP servers and settings that already exist", false) { }
        body.addView(sw.first, Ui.lp(top = 10, c = this))
        Ui.modal(this, "Restore backup", body,
            Ui.Btn("Cancel") { d -> d.dismiss() },
            Ui.Btn("Restore", primary = true) { d ->
                d.dismiss()
                val over = sw.second.isChecked
                say("Restoring…")
                thread {
                    try {
                        val done = Backup.run(this, { contentResolver.openInputStream(uri)!! }, overwrite = over, dry = false)
                        say("Restored.\n\n" + done.summary() + "\n\nOpen a new Claude session to use the restored settings.")
                    } catch (e: Exception) { say("Restore failed: ${e.message}") }
                }
            }).show()
    }

    private fun confirmProfiles(r: Backup.ProfileReport) {
        val text = profileText ?: return
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(Ui.text(this, "New profiles: ${r.added}\nAlready present (same name): ${r.skipped}\n" +
            (if (r.hasKeys) "The file contains API keys." else "The file contains no API keys."), 13.5f, Ui.TEXT))
        val sw = Ui.switchRow(this, "Update same-name profiles", "Replace their URL, models and format", false) { }
        body.addView(sw.first, Ui.lp(top = 10, c = this))
        Ui.modal(this, "Import profiles", body,
            Ui.Btn("Cancel") { d -> d.dismiss() },
            Ui.Btn("Import", primary = true) { d ->
                d.dismiss()
                try {
                    val done = Backup.importProfiles(this, text, update = sw.second.isChecked, dry = false)
                    say("Imported ${done.added} new and updated ${done.updated}. Find them under Settings > Presets.")
                } catch (e: Exception) { say("Import failed: ${e.message}") }
            }).show()
    }
}
