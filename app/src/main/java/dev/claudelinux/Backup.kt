package dev.claudelinux

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Local ZIP backup / restore and model-profile JSON transfer, modelled on Taixu's behaviour:
 *  - restore is additive and previews what it would add; existing chats and files are preserved,
 *  - API keys and tokens are left out unless the person explicitly includes them,
 *  - the Linux system itself and your project files are NOT part of a backup.
 */
object Backup {
    const val FORMAT = "claude-code-android-backup"
    private const val PROFILE_FORMAT = "claude-code-android-model-profiles"

    class Options(
        val settings: Boolean = true,
        val mcp: Boolean = true,
        val snippets: Boolean = true,
        val claudeConfig: Boolean = true,
        val chats: Boolean = true,
        val secrets: Boolean = false
    )

    class Report {
        var settings = 0; var presets = 0; var mcp = 0; var snippets = 0
        var claudeFiles = 0; var chats = 0; var skipped = 0
        var hasSecrets = false; var created = ""; var valid = false
        fun summary(): String = buildString {
            append("Settings: $settings\n")
            append("Provider presets: $presets\n")
            append("MCP servers: $mcp\n")
            append("Snippets and recent messages: $snippets\n")
            append("Claude config files (CLAUDE.md, commands, agents, skills): $claudeFiles\n")
            append("Chats: $chats\n")
            if (skipped > 0) append("Already present, kept as they are: $skipped\n")
            if (created.isNotEmpty()) append("Backup made: $created\n")
            append(if (hasSecrets) "Contains API keys and tokens in plain text." else "Contains no API keys or tokens.")
        }
    }

    private val SKIP_KEYS = setOf("draft", "mcp_managed")
    private val LIST_KEYS = setOf("snippets", "history")
    private val SECRET_NAME = Regex("(?i)(key|token|secret|password|passwd|auth)")

    private fun prefs(c: Context) = c.getSharedPreferences("cfg", Context.MODE_PRIVATE)
    private fun claudeDir(c: Context) = File(Linux.rootfs(c), "root/.claude")

    // ---------- scrubbing ----------
    private fun scrubEnvLines(text: String): String = text.lines().joinToString("\n") { line ->
        val i = line.indexOf('=')
        if (i > 0 && SECRET_NAME.containsMatchIn(line.substring(0, i)) && line.substring(i + 1).isNotBlank() && !line.contains("YOUR_"))
            line.substring(0, i + 1) + "YOUR_" + line.substring(0, i).trim().uppercase().replace(Regex("[^A-Z0-9]"), "_")
        else line
    }

    private fun scrubHeaderLines(text: String): String = text.lines().joinToString("\n") { line ->
        val i = line.indexOf(':')
        if (i > 0 && SECRET_NAME.containsMatchIn(line.substring(0, i)) && line.substring(i + 1).isNotBlank() && !line.contains("YOUR_"))
            line.substring(0, i + 1) + " YOUR_" + line.substring(0, i).trim().uppercase().replace(Regex("[^A-Z0-9]"), "_")
        else line
    }

    private fun scrubMcp(json: String): String = try {
        val a = JSONArray(json)
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            o.put("env", scrubEnvLines(o.optString("env")))
            o.put("headers", scrubHeaderLines(o.optString("headers")))
        }
        a.toString()
    } catch (_: Exception) { json }

    private fun scrubPresets(json: String): String = try {
        val a = JSONArray(json)
        for (i in 0 until a.length()) a.getJSONObject(i).put("key", "")
        a.toString()
    } catch (_: Exception) { json }

    // ---------- create ----------
    fun create(c: Context, out: OutputStream, o: Options): Report {
        val r = Report(); r.valid = true; r.hasSecrets = o.secrets
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        ZipOutputStream(out.buffered()).use { zip ->
            fun put(name: String, bytes: ByteArray) { zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry() }
            put("manifest.json", JSONObject().put("format", FORMAT).put("version", 1).put("created", now)
                .put("secrets", o.secrets).put("distro", Linux.installedDistro(c)).toString(2).toByteArray())

            val p = JSONObject()
            for ((k, v) in prefs(c).all) {
                if (k in SKIP_KEYS || v == null) continue
                val isMcp = k == "mcp_servers"
                val isSnip = k in LIST_KEYS
                val isPreset = k == "presets"
                val include = when {
                    isMcp -> o.mcp
                    isSnip -> o.snippets
                    else -> o.settings
                }
                if (!include) continue
                if (k == "api_key" && !o.secrets) continue
                var value: Any = v
                if (!o.secrets && v is String) {
                    if (isMcp) value = scrubMcp(v)
                    else if (isPreset) value = scrubPresets(v)
                    else if (k == "extra_env") value = scrubEnvLines(v)
                }
                val type = when (value) { is Boolean -> "b"; is Int -> "i"; is Long -> "l"; is Float -> "f"; else -> "s" }
                p.put(k, JSONObject().put("t", type).put("v", value))
                when {
                    isMcp -> r.mcp = try { JSONArray(value as String).length() } catch (_: Exception) { 0 }
                    isPreset -> r.presets = try { JSONArray(value as String).length() } catch (_: Exception) { 0 }
                    isSnip -> r.snippets += try { JSONArray(value as String).length() } catch (_: Exception) { 0 }
                    else -> r.settings++
                }
            }
            put("prefs.json", p.toString().toByteArray())

            if (o.claudeConfig) {
                val base = claudeDir(c)
                val files = mutableListOf<File>()
                listOf("settings.json", "CLAUDE.md").forEach { n -> File(base, n).takeIf { it.isFile }?.let { files += it } }
                listOf("commands", "agents", "skills", "output-styles").forEach { d ->
                    File(base, d).takeIf { it.isDirectory }?.walkTopDown()?.filter { it.isFile && it.length() < 5_000_000 }?.forEach { files += it }
                }
                for (f in files) {
                    val rel = f.relativeTo(base).path.replace(File.separatorChar, '/')
                    if (rel == "settings.json" && !o.secrets) put("claude/$rel", scrubSettings(f.readText()).toByteArray())
                    else { zip.putNextEntry(ZipEntry("claude/$rel")); f.inputStream().use { it.copyTo(zip) }; zip.closeEntry() }
                    r.claudeFiles++
                }
            }
            if (o.chats) {
                val base = File(claudeDir(c), "projects")
                base.takeIf { it.isDirectory }?.walkTopDown()?.filter { it.isFile && it.name.endsWith(".jsonl") }?.forEach { f ->
                    val rel = f.relativeTo(base).path.replace(File.separatorChar, '/')
                    zip.putNextEntry(ZipEntry("chats/$rel")); f.inputStream().use { it.copyTo(zip) }; zip.closeEntry()
                    r.chats++
                }
            }
        }
        r.created = now
        return r
    }

    /** Claude Code's settings.json can hold an env block with keys; drop secret-looking values. */
    private fun scrubSettings(text: String): String = try {
        val o = JSONObject(text)
        o.optJSONObject("env")?.let { e ->
            val names = e.keys().asSequence().toList()
            for (k in names) if (SECRET_NAME.containsMatchIn(k)) e.put(k, "YOUR_" + k.uppercase())
        }
        o.toString(2)
    } catch (_: Exception) { text }

    // ---------- preview / restore (same code path, dry flag) ----------
    private fun safeTarget(base: File, rel: String): File? {
        if (rel.isEmpty() || rel.startsWith("/") || rel.contains("..")) return null
        val f = File(base, rel)
        return if (f.toPath().normalize().startsWith(base.toPath().normalize())) f else null
    }

    fun run(c: Context, open: () -> InputStream, overwrite: Boolean, dry: Boolean): Report {
        val r = Report()
        val sp = prefs(c)
        val ed = sp.edit()
        ZipInputStream(open().buffered()).use { zin ->
            var e = zin.nextEntry
            while (e != null) {
                val name = e.name
                when {
                    name == "manifest.json" -> {
                        val m = JSONObject(zin.readBytes().toString(Charsets.UTF_8))
                        if (m.optString("format") != FORMAT) throw IllegalArgumentException("This is not a Claude Code backup file.")
                        r.valid = true; r.created = m.optString("created"); r.hasSecrets = m.optBoolean("secrets", false)
                    }
                    name == "prefs.json" -> {
                        if (!r.valid) throw IllegalArgumentException("This is not a Claude Code backup file.")
                        val p = JSONObject(zin.readBytes().toString(Charsets.UTF_8))
                        for (k in p.keys()) {
                            if (k in SKIP_KEYS) continue
                            val o = p.optJSONObject(k) ?: continue
                            val v = o.opt("v") ?: continue
                            when (k) {
                                "snippets", "history" -> {
                                    val have = try { JSONArray(sp.getString(k, "[]")) } catch (_: Exception) { JSONArray() }
                                    val seen = (0 until have.length()).map { have.optString(it) }.toMutableSet()
                                    val merged = JSONArray(); for (i in 0 until have.length()) merged.put(have.optString(i))
                                    val inc = JSONArray(v.toString())
                                    var added = 0
                                    for (i in 0 until inc.length()) if (seen.add(inc.optString(i))) { merged.put(inc.optString(i)); added++ }
                                    r.snippets += added
                                    if (!dry && added > 0) ed.putString(k, merged.toString())
                                }
                                "presets" -> {
                                    val have = Config.presets(c).toMutableList()
                                    val inc = JSONArray(v.toString())
                                    var added = 0
                                    for (i in 0 until inc.length()) {
                                        val q = inc.getJSONObject(i)
                                        val pr = Config.Preset(q.optString("name"), q.optString("url"), q.optString("key"), q.optString("auth", "key"),
                                            q.optString("model"), q.optString("fast"), q.optString("format"))
                                        if (pr.name.isBlank()) continue
                                        val idx = have.indexOfFirst { it.name.equals(pr.name, true) }
                                        if (idx < 0) { have += pr; added++ }
                                        else if (overwrite) {
                                            // keep the existing key when the backup carries none
                                            have[idx] = Config.Preset(pr.name, pr.url, pr.key.ifEmpty { have[idx].key }, pr.auth, pr.model, pr.fast, pr.format); added++
                                        } else r.skipped++
                                    }
                                    r.presets += added
                                    if (!dry && added > 0) Config.savePresets(c, have)
                                }
                                "mcp_servers" -> {
                                    val have = Mcp.load(c)
                                    val inc = JSONArray(v.toString())
                                    var added = 0
                                    for (i in 0 until inc.length()) {
                                        val s = McpServer.fromJson(inc.getJSONObject(i))
                                        val idx = have.indexOfFirst { it.name.equals(s.name, true) }
                                        if (idx < 0) { have += s; added++ }
                                        else if (overwrite) { have[idx] = s; added++ } else r.skipped++
                                    }
                                    r.mcp += added
                                    if (!dry && added > 0) Mcp.save(c, have)
                                }
                                "api_key" -> if (overwrite || !sp.contains(k)) { r.settings++; if (!dry) ed.putString(k, v.toString()) } else r.skipped++
                                else -> {
                                    if (!overwrite && sp.contains(k)) { r.skipped++ }
                                    else {
                                        r.settings++
                                        if (!dry) when (o.optString("t")) {
                                            "b" -> ed.putBoolean(k, v as Boolean)
                                            "i" -> ed.putInt(k, (v as Number).toInt())
                                            "l" -> ed.putLong(k, (v as Number).toLong())
                                            "f" -> ed.putFloat(k, (v as Number).toFloat())
                                            else -> ed.putString(k, v.toString())
                                        }
                                    }
                                }
                            }
                        }
                    }
                    name.startsWith("claude/") || name.startsWith("chats/") -> {
                        val isChat = name.startsWith("chats/")
                        val base = if (isChat) File(claudeDir(c), "projects") else claudeDir(c)
                        val rel = name.removePrefix(if (isChat) "chats/" else "claude/")
                        val target = if (e.isDirectory) null else safeTarget(base, rel)
                        if (target != null) {
                            if (target.exists() && !(overwrite && !isChat)) r.skipped++
                            else {
                                if (isChat) r.chats++ else r.claudeFiles++
                                if (!dry) { target.parentFile?.mkdirs(); target.outputStream().use { zin.copyTo(it) } }
                            }
                        }
                    }
                }
                e = zin.nextEntry
            }
        }
        if (!r.valid) throw IllegalArgumentException("This is not a Claude Code backup file.")
        if (!dry) ed.apply()
        return r
    }

    // ---------- model profiles ----------
    class ProfileReport(val added: Int, val updated: Int, val skipped: Int, val hasKeys: Boolean)

    fun exportProfiles(c: Context, includeKeys: Boolean): String {
        val arr = JSONArray()
        fun put(name: String, url: String, key: String, auth: String, model: String, fast: String, format: String) {
            arr.put(JSONObject().put("name", name).put("url", url).put("auth", auth).put("model", model).put("fast", fast).put("format", format)
                .also { if (includeKeys && key.isNotBlank()) it.put("key", key) })
        }
        if (Config.get(c, "base_url").isNotBlank() || Config.get(c, "model").isNotBlank())
            put("Current", Config.get(c, "base_url"), Config.get(c, "api_key"), Config.get(c, "auth_mode", "key"),
                Config.get(c, "model"), Config.get(c, "fast_model"), Config.get(c, "api_format"))
        for (p in Config.presets(c)) put(p.name, p.url, p.key, p.auth, p.model, p.fast, p.format)
        return JSONObject().put("format", PROFILE_FORMAT).put("version", 1).put("keysIncluded", includeKeys).put("profiles", arr).toString(2)
    }

    /** Dry run or apply. Existing presets with the same name are updated only when [update] is true. */
    fun importProfiles(c: Context, text: String, update: Boolean, dry: Boolean): ProfileReport {
        val root = JSONObject(text.trim())
        if (root.optString("format") != PROFILE_FORMAT) throw IllegalArgumentException("This is not a model profile file.")
        val arr = root.optJSONArray("profiles") ?: throw IllegalArgumentException("The file has no profiles.")
        val have = Config.presets(c).toMutableList()
        var added = 0; var updated = 0; var skipped = 0; var keys = false
        for (i in 0 until arr.length()) {
            val q = arr.getJSONObject(i)
            val name = q.optString("name").trim()
            if (name.isEmpty()) continue
            val key = q.optString("key")
            if (key.isNotEmpty()) keys = true
            val idx = have.indexOfFirst { it.name.equals(name, true) }
            val np = Config.Preset(name, q.optString("url"), key, q.optString("auth", "key"), q.optString("model"), q.optString("fast"), q.optString("format"))
            if (idx < 0) { have += np; added++ }
            else if (update) { have[idx] = Config.Preset(name, np.url, key.ifEmpty { have[idx].key }, np.auth, np.model, np.fast, np.format); updated++ }
            else skipped++
        }
        if (!dry) Config.savePresets(c, have)
        return ProfileReport(added, updated, skipped, keys)
    }
}
