package dev.claudelinux

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Settings that point Claude Code at a custom API endpoint. No Anthropic login is ever required. */
object Config {
    private fun p(c: Context) = c.getSharedPreferences("cfg", Context.MODE_PRIVATE)
    fun get(c: Context, k: String, d: String = ""): String = p(c).getString(k, d) ?: d
    fun put(c: Context, k: String, v: String) { p(c).edit().putString(k, v).apply() }
    fun getBool(c: Context, k: String, d: Boolean): Boolean = p(c).getBoolean(k, d)
    /** True when the user has chosen a value for this setting (used so the Settings screen can show "Select…" for unset ones). */
    fun has(c: Context, k: String): Boolean = p(c).contains(k)
    /** The stored choice, or null when nothing was chosen yet. */
    fun boolOrNull(c: Context, k: String): Boolean? = if (has(c, k)) getBool(c, k, false) else null
    fun putBool(c: Context, k: String, v: Boolean) { p(c).edit().putBoolean(k, v).apply() }

    /** Writes via a temp file and rename, so a crash or a killed app can never leave a half-written config behind. */
    fun writeAtomic(f: File, text: String) {
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) { f.writeText(text); tmp.delete() }
    }

    /** A config file that cannot be parsed is about to be replaced; keep the old bytes next to it as .broken so nothing is lost. */
    private fun backupBroken(f: File) { try { f.copyTo(File(f.parentFile, f.name + ".broken"), overwrite = true) } catch (_: Exception) {} }

    /** Folder Claude Code starts in (inside Linux). */
    fun workDir(c: Context): String {
        val d = get(c, "work_dir", "/root/work").trim().trimEnd('/')
        return if (d.startsWith("/") && d.length > 1 && !d.contains("'") && !d.contains("\n")) d else "/root/work"
    }

    /** Custom AI prompt: on only when the switch is on AND there is text. */
    fun promptOn(c: Context) = getBool(c, "prompt_on", false) && get(c, "prompt_text").isNotBlank()
    fun promptText(c: Context) = get(c, "prompt_text").trim()

    /** The prompt goes through a file so quotes and newlines can never break the shell command. */
    fun writePromptFile(c: Context, text: String = promptText(c)): Boolean = try {
        val f = File(Linux.rootfs(c), "root/.cc-prompt.txt")
        writeAtomic(f, text.trim()); true
    } catch (_: Exception) { false }

    /**
     * System prompt override: REPLACES Claude Code's built-in system prompt (--system-prompt).
     * Separate from the "AI prompt" above, which is only appended. Both can be used together.
     */
    /** "No system prompt at all": Claude Code is started with an empty system prompt and no appended prompt. */
    fun sysNone(c: Context) = getBool(c, "sys_none", false)
    fun sysOn(c: Context) = getBool(c, "sys_on", false) && get(c, "sys_text").isNotBlank()
    fun sysText(c: Context) = get(c, "sys_text").trim()

    fun writeSystemFile(c: Context, text: String = sysText(c)): Boolean = try {
        val f = File(Linux.rootfs(c), "root/.cc-system.txt")
        writeAtomic(f, text.trim()); true
    } catch (_: Exception) { false }

    /** Where the "Extract system prompt" command leaves Claude Code's real prompt (inside Linux). */
    fun defaultSystemFile(c: Context) = File(Linux.rootfs(c), "root/.cc-default-system.txt")
    fun readDefaultSystem(c: Context): String? = try {
        defaultSystemFile(c).takeIf { it.exists() }?.readText()?.trim()?.ifEmpty { null }
    } catch (_: Exception) { null }

    /**
     * Writes the capture helper into Linux. It starts a tiny local server, runs `claude -p` against it,
     * and saves the exact `system` field of the request Claude Code sends. Nothing leaves the phone:
     * the base URL is overridden to 127.0.0.1 so your real endpoint and key are never used.
     */
    fun writeExtractScripts(c: Context): Boolean = try {
        val dir = File(Linux.rootfs(c), "root"); dir.mkdirs()
        File(dir, ".cc-capture.js").writeText(CAPTURE_JS)
        File(dir, ".cc-extract.sh").writeText(EXTRACT_SH)
        true
    } catch (_: Exception) { false }

    private val CAPTURE_JS = """
const http = require('http'), fs = require('fs');
if (process.argv[2] === 'extract') {
  const dir = process.argv[3], out = process.argv[4];
  let best = null;
  for (const f of fs.readdirSync(dir)) {
    if (!f.startsWith('req-')) continue;
    let j; try { j = JSON.parse(fs.readFileSync(dir + '/' + f, 'utf8')); } catch (e) { continue; }
    const sys = Array.isArray(j.system) ? j.system.map(b => b.text || '') : (j.system ? [String(j.system)] : []);
    const parts = sys.filter(t => !t.startsWith('x-anthropic-billing-header')).map(t => t.trim()).filter(Boolean);
    const len = parts.join('').length;
    if (!best || len > best.len) best = { len, text: parts.join('\n\n') };
  }
  if (!best) process.exit(2);
  fs.writeFileSync(out, best.text + '\n');
  console.log('Saved ' + best.text.length + ' characters.');
  process.exit(0);
}
const dir = process.argv[2], port = Number(process.argv[3]);
fs.mkdirSync(dir, { recursive: true });
let n = 0;
http.createServer((req, res) => {
  let b = '';
  req.on('data', d => b += d);
  req.on('end', () => {
    if (req.method !== 'POST' || !req.url.includes('/v1/messages')) { res.writeHead(200, {'content-type':'application/json'}); return res.end('{}'); }
    let j = null; try { j = JSON.parse(b); } catch (e) {}
    if (j) fs.writeFileSync(dir + '/req-' + (++n) + '.json', JSON.stringify(j));
    const msg = { id:'msg_1', type:'message', role:'assistant', model:(j&&j.model)||'x', content:[{type:'text',text:'ok'}], stop_reason:'end_turn', stop_sequence:null, usage:{input_tokens:1,output_tokens:1} };
    if (j && j.stream) {
      res.writeHead(200, {'content-type':'text/event-stream'});
      const ev = (e, d) => res.write('event: ' + e + '\ndata: ' + JSON.stringify(d) + '\n\n');
      ev('message_start', {type:'message_start', message:Object.assign({}, msg, {content:[]})});
      ev('content_block_start', {type:'content_block_start', index:0, content_block:{type:'text', text:''}});
      ev('content_block_delta', {type:'content_block_delta', index:0, delta:{type:'text_delta', text:'ok'}});
      ev('content_block_stop', {type:'content_block_stop', index:0});
      ev('message_delta', {type:'message_delta', delta:{stop_reason:'end_turn', stop_sequence:null}, usage:{output_tokens:1}});
      ev('message_stop', {type:'message_stop'});
      res.end();
    } else { res.writeHead(200, {'content-type':'application/json'}); res.end(JSON.stringify(msg)); }
  });
}).listen(port, '127.0.0.1');
""".trimIndent() + "\n"

    private val EXTRACT_SH = """
#!/bin/bash
PORT=8799
CAP=/tmp/cc-cap
OUT=/root/.cc-default-system.txt
echo "Extracting Claude Code's system prompt (local only, your API is not used)..."
rm -rf ${'$'}CAP; rm -f ${'$'}OUT
export NO_PROXY=127.0.0.1,localhost no_proxy=127.0.0.1,localhost
node /root/.cc-capture.js ${'$'}CAP ${'$'}PORT &
SP=${'$'}!
sleep 1
cd /root/work 2>/dev/null || cd /root
unset ANTHROPIC_AUTH_TOKEN ANTHROPIC_MODEL ANTHROPIC_SMALL_FAST_MODEL
ANTHROPIC_BASE_URL=http://127.0.0.1:${'$'}PORT ANTHROPIC_API_KEY=sk-local-capture timeout 90 claude -p "hi" >/dev/null 2>&1
kill ${'$'}SP 2>/dev/null
if node /root/.cc-capture.js extract ${'$'}CAP ${'$'}OUT; then
  echo "Done. Open Settings > System prompt > Load Claude Code default."
else
  echo "Could not capture the prompt. Check that Claude Code is installed (run: claude --version)."
fi
rm -rf ${'$'}CAP
""".trimIndent() + "\n"

    // ---------- provider presets (URL + key + auth + models), saved as a list ----------
    class Preset(val name: String, val url: String, val key: String, val auth: String, val model: String, val fast: String, val format: String = "")

    fun presets(c: Context): List<Preset> = try {
        val a = JSONArray(get(c, "presets", "[]"))
        (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val n = o.optString("name").trim()
            if (n.isEmpty()) null else Preset(n, o.optString("url"), o.optString("key"), o.optString("auth", "key"), o.optString("model"), o.optString("fast"), o.optString("format"))
        }
    } catch (_: Exception) { emptyList() }

    fun savePresets(c: Context, list: List<Preset>) {
        val a = JSONArray()
        for (p in list) a.put(JSONObject().put("name", p.name).put("url", p.url).put("key", p.key)
            .put("auth", p.auth).put("model", p.model).put("fast", p.fast).put("format", p.format))
        put(c, "presets", a.toString())
    }

    /** Adds a preset, or replaces the one with the same name. */
    fun upsertPreset(c: Context, p: Preset) {
        val l = presets(c).toMutableList()
        val i = l.indexOfFirst { it.name.equals(p.name, ignoreCase = true) }
        if (i >= 0) l[i] = p else l.add(p)
        savePresets(c, l)
    }

    fun deletePreset(c: Context, name: String) = savePresets(c, presets(c).filterNot { it.name == name })

    /**
     * Bypass rules: pre-approved tool permissions, each one switchable on its own.
     * Written to Claude Code's permissions.allow, so everything not listed still asks.
     */
    class BypassRule(val key: String, val title: String, val sub: String, val patterns: List<String>)

    val bypassRules = listOf(
        BypassRule("bp_readonly", "Read-only shell commands", "ls, cat, grep, find, pwd, echo, head, tail",
            listOf("Bash(ls:*)", "Bash(cat:*)", "Bash(grep:*)", "Bash(find:*)", "Bash(pwd)", "Bash(echo:*)", "Bash(head:*)", "Bash(tail:*)")),
        BypassRule("bp_git", "Git commands", "Run any git command without asking.",
            listOf("Bash(git:*)")),
        BypassRule("bp_pkg", "Package installs", "npm, pip, apt, apk. Can download and run third-party code.",
            listOf("Bash(npm:*)", "Bash(npx:*)", "Bash(pip:*)", "Bash(pip3:*)", "Bash(apt:*)", "Bash(apt-get:*)", "Bash(apk:*)")),
        BypassRule("bp_edit", "File edits and writes", "Create and change files without asking.",
            listOf("Edit", "Write", "MultiEdit", "NotebookEdit")),
        BypassRule("bp_web", "Web fetch and search", "Open web pages and search the web without asking.",
            listOf("WebFetch", "WebSearch")),
        BypassRule("bp_shell", "All shell commands", "Any command, including rm. Most powerful rule.",
            listOf("Bash"))
    )
    fun bypassOn(c: Context, r: BypassRule) = getBool(c, r.key, false)

    fun configured(c: Context) = get(c, "base_url").isNotBlank() || get(c, "api_key").isNotBlank()

    /** Normalise a base URL: trim, drop trailing slash and a trailing /v1 (Claude Code appends /v1/messages itself). */
    fun cleanBase(raw: String): String {
        var u = raw.trim().trimEnd('/')
        if (u.endsWith("/v1")) u = u.removeSuffix("/v1")
        return u
    }

    fun envVars(c: Context): List<String> {
        val out = mutableListOf<String>()
        val url = cleanBase(get(c, "base_url"))
        if (url.isNotEmpty()) out += "ANTHROPIC_BASE_URL=$url"
        val key = get(c, "api_key").trim()
        when (get(c, "auth_mode", "key")) {
            "none" -> out += "ANTHROPIC_AUTH_TOKEN=${key.ifEmpty { "no-key-needed" }}"
            "token" -> if (key.isNotEmpty()) out += "ANTHROPIC_AUTH_TOKEN=$key"
            else -> if (key.isNotEmpty()) out += "ANTHROPIC_API_KEY=$key"
        }
        // A custom endpoint with nothing set would still trigger /login, so always provide a credential.
        if (url.isNotEmpty() && out.none { it.startsWith("ANTHROPIC_AUTH_TOKEN=") || it.startsWith("ANTHROPIC_API_KEY=") })
            out += "ANTHROPIC_AUTH_TOKEN=no-key-needed"
        val model = get(c, "model").trim()
        if (model.isNotEmpty()) {
            out += "ANTHROPIC_MODEL=$model"
            // Route every tier to the same model unless a separate small model is chosen,
            // so gateways that only serve one model never get a request for an unknown one.
            out += "ANTHROPIC_DEFAULT_SONNET_MODEL=$model"
            out += "ANTHROPIC_DEFAULT_OPUS_MODEL=$model"
        }
        val fast = get(c, "fast_model").trim().ifEmpty { model }
        if (fast.isNotEmpty()) {
            out += "ANTHROPIC_SMALL_FAST_MODEL=$fast"
            out += "ANTHROPIC_DEFAULT_HAIKU_MODEL=$fast"
        }
        // Claude Code assumes 200k for model ids it doesn't know and prints a warning.
        // Declaring the window explicitly silences it and makes auto-compact use the right size.
        val ctx = get(c, "context").trim().filter { it.isDigit() }
        val effectiveModel = model.lowercase()
        if (ctx.isNotEmpty()) out += "CLAUDE_CODE_MAX_CONTEXT_TOKENS=$ctx"
        else if (effectiveModel.isNotEmpty() && !effectiveModel.startsWith("claude") && !effectiveModel.contains("[1m]"))
            out += "CLAUDE_CODE_MAX_CONTEXT_TOKENS=200000"
        val maxOut = get(c, "max_output").trim().filter { it.isDigit() }
        if (maxOut.isNotEmpty()) out += "CLAUDE_CODE_MAX_OUTPUT_TOKENS=$maxOut"
        if (getBool(c, "lean", true)) out += "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1"
        // First start of an npx-based MCP server downloads the package; give it more than the default 30 s.
        if (Mcp.hasEnabledStdio(c) && !get(c, "extra_env").contains("MCP_TIMEOUT")) out += "MCP_TIMEOUT=90000"
        for (line in get(c, "extra_env").lines()) {
            val t = line.trim()
            if (t.isNotEmpty() && !t.startsWith("#") && t.contains("=")) out += t
        }
        return out
    }

    /** Pre-answer first-run onboarding and the "use this API key?" prompt so Claude Code starts straight into chat. */
    fun seedClaudeJson(c: Context) {
        val f = File(Linux.rootfs(c), "root/.claude.json")
        val o = try { if (f.exists()) JSONObject(f.readText()) else JSONObject() } catch (_: Exception) { backupBroken(f); JSONObject() }
        o.put("hasCompletedOnboarding", true)
        o.put("theme", o.optString("theme", "dark"))
        o.put("hasTrustDialogAccepted", true)
        val projects = o.optJSONObject("projects") ?: JSONObject()
        for (dir in setOf("/root/work", workDir(c))) {
            val work = projects.optJSONObject(dir) ?: JSONObject()
            work.put("hasTrustDialogAccepted", true)
            projects.put(dir, work)
        }
        o.put("projects", projects)
        Mcp.applyTo(c, o)
        val key = get(c, "api_key").trim()
        if (key.isNotEmpty() && get(c, "auth_mode", "key") == "key") {
            val r = o.optJSONObject("customApiKeyResponses") ?: JSONObject()
            val approved = r.optJSONArray("approved") ?: JSONArray()
            val tail = key.takeLast(20)
            if ((0 until approved.length()).none { approved.optString(it) == tail }) approved.put(tail)
            r.put("approved", approved)
            if (!r.has("rejected")) r.put("rejected", JSONArray())
            o.put("customApiKeyResponses", r)
        }
        if (getBool(c, "yolo", false)) o.put("bypassPermissionsModeAccepted", true)
        writeAtomic(f, o.toString())
        seedSettingsJson(c)
    }

    /** Writes the "never ask" skip flag and syncs the bypass rules (adds enabled ones, removes disabled ones). */
    private fun seedSettingsJson(c: Context) {
        val f = File(Linux.rootfs(c), "root/.claude/settings.json")
        val o = try { if (f.exists()) JSONObject(f.readText()) else JSONObject() } catch (_: Exception) { backupBroken(f); JSONObject() }
        if (getBool(c, "yolo", false)) o.put("skipDangerousModePermissionPrompt", true)
        val perms = o.optJSONObject("permissions") ?: JSONObject()
        val old = perms.optJSONArray("allow") ?: JSONArray()
        val managed = bypassRules.flatMap { it.patterns }.toSet()
        val allow = JSONArray()
        val seen = mutableSetOf<String>()
        // keep rules the user added by hand, drop every rule this app manages
        for (i in 0 until old.length()) { val v = old.optString(i); if (v !in managed && seen.add(v)) allow.put(v) }
        for (r in bypassRules) if (bypassOn(c, r)) for (pt in r.patterns) if (seen.add(pt)) allow.put(pt)
        if (allow.length() > 0) { perms.put("allow", allow); o.put("permissions", perms) }
        else if (perms.has("allow")) { perms.remove("allow"); if (perms.length() == 0) o.remove("permissions") else o.put("permissions", perms) }
        if (!f.exists() && o.length() == 0) return
        writeAtomic(f, o.toString())
    }
}
