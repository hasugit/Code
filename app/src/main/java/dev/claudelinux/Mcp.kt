package dev.claudelinux

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** One MCP server the app manages for Claude Code. */
class McpServer(
    var name: String,
    var type: String = "stdio",   // "stdio" | "http" | "sse"
    var command: String = "",     // stdio: full command line, e.g.  npx -y @modelcontextprotocol/server-memory
    var url: String = "",         // http / sse
    var env: String = "",         // stdio: KEY=VALUE per line
    var headers: String = "",     // http / sse: "Name: value" per line
    var enabled: Boolean = true
) {
    fun summary(): String = if (type == "stdio") command else url

    fun toJson() = JSONObject().apply {
        put("name", name); put("type", type); put("command", command); put("url", url)
        put("env", env); put("headers", headers); put("enabled", enabled)
    }

    companion object {
        fun fromJson(o: JSONObject) = McpServer(
            o.optString("name"), o.optString("type", "stdio"), o.optString("command"), o.optString("url"),
            o.optString("env"), o.optString("headers"), o.optBoolean("enabled", true)
        )
    }
}

/** A ready-made server the user can add with one tap. */
class McpPreset(val label: String, val blurb: String, val server: McpServer, val needs: String = "")

/**
 * MCP support. Servers are kept in app preferences and written into Claude Code's user-level config
 * (/root/.claude.json -> mcpServers) every time a Claude session starts. Servers the user added by hand
 * with `claude mcp add` inside the terminal are never touched.
 */
object Mcp {
    private const val KEY = "mcp_servers"
    private const val MANAGED = "mcp_managed"

    // ---------- storage ----------
    fun load(c: Context): MutableList<McpServer> {
        val out = mutableListOf<McpServer>()
        try {
            val a = JSONArray(Config.get(c, KEY, "[]"))
            for (i in 0 until a.length()) out += McpServer.fromJson(a.getJSONObject(i))
        } catch (_: Exception) {}
        return out
    }

    fun save(c: Context, list: List<McpServer>) {
        val a = JSONArray()
        list.forEach { a.put(it.toJson()) }
        Config.put(c, KEY, a.toString())
    }

    fun enabledCount(c: Context) = load(c).count { it.enabled }
    fun hasEnabledStdio(c: Context) = load(c).any { it.enabled && it.type == "stdio" }

    // ---------- parsing helpers ----------
    /** Split a command line into arguments. Understands '...' and "..." quoting and backslash escapes. */
    fun tokenize(line: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var quote = 0.toChar()
        var has = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                quote != 0.toChar() -> when {
                    ch == quote -> quote = 0.toChar()
                    ch == '\\' && quote == '"' && i + 1 < line.length -> { i++; cur.append(line[i]) }
                    else -> cur.append(ch)
                }
                ch == '\'' || ch == '"' -> { quote = ch; has = true }
                ch == '\\' && i + 1 < line.length -> { i++; cur.append(line[i]); has = true }
                ch.isWhitespace() -> { if (has || cur.isNotEmpty()) { out += cur.toString(); cur.setLength(0); has = false } }
                else -> { cur.append(ch); has = true }
            }
            i++
        }
        if (has || cur.isNotEmpty()) out += cur.toString()
        return out
    }

    fun joinArgs(parts: List<String>): String = parts.joinToString(" ") {
        if (it.isEmpty() || it.any { ch -> ch.isWhitespace() || ch == '"' || ch == '\'' || ch == '\\' }) "\"" + it.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" else it
    }

    fun envMap(text: String): LinkedHashMap<String, String> {
        val m = LinkedHashMap<String, String>()
        for (line in text.lines()) {
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) continue
            val i = t.indexOf('=')
            if (i > 0) m[t.substring(0, i).trim()] = t.substring(i + 1).trim()
        }
        return m
    }

    fun headerMap(text: String): LinkedHashMap<String, String> {
        val m = LinkedHashMap<String, String>()
        for (line in text.lines()) {
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) continue
            val i = t.indexOf(':')
            if (i > 0) m[t.substring(0, i).trim()] = t.substring(i + 1).trim()
        }
        return m
    }

    /** True while a preset's YOUR_... placeholder is still in the fields. */
    fun hasPlaceholder(s: McpServer) = (s.command + s.env + s.headers + s.url).contains("YOUR_")

    /** null when fine, otherwise a message for the user. */
    fun validate(s: McpServer, others: List<McpServer>): String? {
        if (!Regex("[A-Za-z0-9_-]{1,40}").matches(s.name)) return "Name: use letters, numbers, - and _ only (max 40)."
        if (others.any { it !== s && it.name.equals(s.name, ignoreCase = true) }) return "A server called \"${s.name}\" already exists."
        if (s.type == "stdio") {
            if (tokenize(s.command).isEmpty()) return "Enter the command to run, e.g.  npx -y @modelcontextprotocol/server-memory"
        } else {
            val u = s.url.trim()
            if (!u.startsWith("http://") && !u.startsWith("https://")) return "URL must start with http:// or https://"
        }
        return null
    }

    // ---------- Claude Code config ----------
    fun entry(s: McpServer): JSONObject {
        val o = JSONObject()
        if (s.type == "stdio") {
            val t = tokenize(s.command)
            o.put("type", "stdio")
            o.put("command", t.firstOrNull() ?: "")
            o.put("args", JSONArray(t.drop(1)))
            val env = envMap(s.env)
            if (env.isNotEmpty()) o.put("env", JSONObject(env))
        } else {
            o.put("type", s.type)
            o.put("url", s.url.trim())
            val h = headerMap(s.headers)
            if (h.isNotEmpty()) o.put("headers", JSONObject(h))
        }
        return o
    }

    /** Write the enabled servers into the parsed ~/.claude.json, removing ones this app wrote earlier but no longer wants. */
    fun applyTo(c: Context, root: JSONObject) {
        val servers = root.optJSONObject("mcpServers") ?: JSONObject()
        val previous = try { JSONArray(Config.get(c, MANAGED, "[]")) } catch (_: Exception) { JSONArray() }
        for (i in 0 until previous.length()) servers.remove(previous.optString(i))
        val written = JSONArray()
        for (s in load(c)) {
            if (!s.enabled || hasPlaceholder(s) || validate(s, emptyList()) != null) continue
            servers.put(s.name, entry(s))
            written.put(s.name)
        }
        root.put("mcpServers", servers)
        Config.put(c, MANAGED, written.toString())
    }

    // ---------- import / export ----------
    /** Accepts {"mcpServers":{...}}, a bare {"name":{...}} map, or a single server object (named "server"). */
    fun parseImport(text: String): List<McpServer> {
        val t = text.trim()
        val root = JSONObject(t)
        val map = root.optJSONObject("mcpServers") ?: root.optJSONObject("servers")
            ?: if (root.has("command") || root.has("url")) JSONObject().put("server", root) else root
        val out = mutableListOf<McpServer>()
        val keys = map.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val o = map.optJSONObject(k) ?: continue
            val s = McpServer(k.replace(Regex("[^A-Za-z0-9_-]"), "-").take(40))
            if (o.has("url")) {
                val ty = o.optString("type", "http").lowercase()
                s.type = if (ty == "sse") "sse" else "http"
                s.url = o.optString("url")
                o.optJSONObject("headers")?.let { h ->
                    s.headers = h.keys().asSequence().joinToString("\n") { key -> "$key: ${h.optString(key)}" }
                }
            } else if (o.has("command")) {
                s.type = "stdio"
                val args = o.optJSONArray("args")
                val parts = mutableListOf(o.optString("command"))
                if (args != null) for (i in 0 until args.length()) parts += args.optString(i)
                s.command = joinArgs(parts)
                o.optJSONObject("env")?.let { e ->
                    s.env = e.keys().asSequence().joinToString("\n") { key -> "$key=${e.optString(key)}" }
                }
            } else continue
            s.enabled = !o.optBoolean("disabled", false)
            out += s
        }
        return out
    }

    fun exportJson(c: Context): String {
        val m = JSONObject()
        for (s in load(c)) m.put(s.name, entry(s).also { if (!s.enabled) it.put("disabled", true) })
        return JSONObject().put("mcpServers", m).toString(2)
    }

    // ---------- presets ----------
    val PRESETS: List<McpPreset> = listOf(
        McpPreset("Context7", "Up-to-date library docs for any prompt (remote, no key needed)",
            McpServer("context7", "http", url = "https://mcp.context7.com/mcp")),
        McpPreset("DeepWiki", "Ask questions about any public GitHub repo (remote, no key)",
            McpServer("deepwiki", "http", url = "https://mcp.deepwiki.com/mcp")),
        McpPreset("GitHub", "Issues, PRs and code search through GitHub's hosted server",
            McpServer("github", "http", url = "https://api.githubcopilot.com/mcp/", headers = "Authorization: Bearer YOUR_GITHUB_TOKEN"),
            needs = "Replace YOUR_GITHUB_TOKEN with a personal access token."),
        McpPreset("Memory", "A small knowledge graph so Claude remembers things between sessions",
            McpServer("memory", "stdio", command = "npx -y @modelcontextprotocol/server-memory")),
        McpPreset("Filesystem", "Read and write files in a folder you choose",
            McpServer("filesystem", "stdio", command = "npx -y @modelcontextprotocol/server-filesystem /root/work"),
            needs = "Edit the folder path at the end of the command if needed."),
        McpPreset("Sequential Thinking", "Step-by-step reasoning helper for hard problems",
            McpServer("sequential-thinking", "stdio", command = "npx -y @modelcontextprotocol/server-sequential-thinking")),
        McpPreset("Brave Search", "Web search from inside Claude Code",
            McpServer("brave-search", "stdio", command = "npx -y @modelcontextprotocol/server-brave-search", env = "BRAVE_API_KEY=YOUR_KEY"),
            needs = "Needs a Brave Search API key in the environment field.")
    )

    /**
     * Servers ported from Taixu. The Python ones are bundled with the app (no install, standard library only)
     * and live in Linux at /opt/cc/scripts; the npm ones download on first use (Node is installed with Linux).
     */
    val TAIXU_PRESETS: List<McpPreset> = listOf(
        McpPreset("SQLite", "Query and edit a SQLite database (read_query, write_query, list_tables, describe_table)",
            McpServer("sqlite", "stdio", command = "python3 /opt/cc/scripts/sqlite_mcp_server.py --db-path /root/work/app.db"),
            needs = "Change the database path at the end of the command if needed."),
        McpPreset("Git", "status, diff, log, commit and branches for the repo in /root/work",
            McpServer("git", "stdio", command = "python3 /opt/cc/scripts/git_mcp_server.py --repository /root/work"),
            needs = "Point --repository at your project folder."),
        McpPreset("CodeGraph", "Symbol search, call chains and impact analysis over your code (bundled, no install)",
            McpServer("codegraph", "stdio", command = "python3 /opt/cc/scripts/codegraph_mcp_server.py --repository /root/work"),
            needs = "Point --repository at your project folder."),
        McpPreset("CodeGraph (tree-sitter)", "Upstream CodeGraph with tree-sitter parsing and a SQLite index (npm)",
            McpServer("codegraph-ts", "stdio", command = "npx -y @colbymchenry/codegraph@1.6.2 serve --mcp")),
        McpPreset("Web search", "Multi-engine web search and page fetch with no API key (bundled)",
            McpServer("websearch", "stdio", command = "python3 /opt/cc/scripts/websearch_mcp_server.py", env = "DEFAULT_SEARCH_ENGINE=duckduckgo")),
        McpPreset("Open-WebSearch", "Keyless multi-engine search plus article fetch (npm)",
            McpServer("open-websearch", "stdio", command = "npx -y open-websearch@2.2.0", env = "MODE=stdio\nDEFAULT_SEARCH_ENGINE=duckduckgo")),
        McpPreset("APK audit", "Decode and inspect APKs with apktool and jadx (bundled; run Developer tools > JADX first)",
            McpServer("apktool", "stdio", command = "python3 /opt/cc/scripts/apktool_mcp_server.py"),
            needs = "Needs a JDK. Install the Android toolchain and JADX from Developer tools."),
        McpPreset("Android emulator (play-test)", "Claude plays games and apps on an emulator or device: screenshots, taps, swipes, logcat, crash scan, bug reports (bundled). Run Developer tools > Android emulator first",
            McpServer("android-emu", "stdio", command = "python3 /opt/cc/scripts/android_emu_mcp_server.py")),
        McpPreset("Context7 (npm)", "Library docs through the local package instead of the hosted server",
            McpServer("context7-local", "stdio", command = "npx -y @upstash/context7-mcp@4.3.0"))
    )

    // ---------- connection test (remote servers only) ----------
    /** Blocking. Returns (ok, message). Call off the UI thread. */
    fun test(s: McpServer): Pair<Boolean, String> {
        if (s.type == "stdio")
            return Pair(true, "Local servers start inside Linux when a Claude session opens. In Claude, type /mcp to see their status.")
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(s.url.trim()).openConnection() as HttpURLConnection
            conn.connectTimeout = 10000; conn.readTimeout = 10000
            for ((k, v) in headerMap(s.headers)) conn.setRequestProperty(k, v)
            if (s.type == "sse") {
                conn.setRequestProperty("Accept", "text/event-stream")
                val code = conn.responseCode
                verdict(code, "")
            } else {
                conn.requestMethod = "POST"; conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("Accept", "application/json, text/event-stream")
                val body = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"claude-code-android","version":"1.0"}}}"""
                conn.outputStream.use { it.write(body.toByteArray()) }
                val code = conn.responseCode
                val text = try { (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: "" } catch (_: Exception) { "" }
                verdict(code, text)
            }
        } catch (e: Exception) {
            Pair(false, e.message ?: e.toString())
        } finally { try { conn?.disconnect() } catch (_: Exception) {} }
    }

    private fun verdict(code: Int, body: String): Pair<Boolean, String> {
        val server = Regex("\"serverInfo\"\\s*:\\s*\\{[^}]*?\"name\"\\s*:\\s*\"([^\"]+)\"").find(body)?.groupValues?.get(1)
        return when {
            code in 200..299 -> Pair(true, if (server != null) "Reachable. Server says: $server" else "Reachable (HTTP $code)")
            code == 401 || code == 403 -> Pair(false, "Server wants authentication (HTTP $code). Add a header such as  Authorization: Bearer <token>")
            code == 404 || code == 405 -> Pair(false, "HTTP $code. Check the URL, or try the other type (http vs sse).")
            else -> Pair(false, "HTTP $code ${body.take(120)}")
        }
    }
}
