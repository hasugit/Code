package dev.claudelinux

import android.content.Context
import android.app.Activity
import android.widget.LinearLayout
import org.json.JSONObject
import kotlin.concurrent.thread
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL

/**
 * Optional token-saving proxy (response cache, duplicate-request merging, prompt trimming).
 * It runs INSIDE Linux, one instance per Claude session on a free loopback port, and dies with the session.
 * If it cannot start, the session silently uses the direct API, so switching it on can never block Claude.
 */
object ProxyMgr {
    private val FILES = listOf(
        "app/__init__.py", "app/cache.py", "app/coalesce.py", "app/compress.py", "app/config.py",
        "app/main.py", "app/tokens.py", "app/upstream.py", "app/usage.py"
    )

    /** Loopback port of the proxy of each running Claude session. */
    val ports = java.util.concurrent.ConcurrentHashMap<Any, Int>()

    fun on(c: Context) = Config.getBool(c, "proxy_on", false)
    fun ttl(c: Context) = Config.get(c, "proxy_ttl", "3600").filter { it.isDigit() }.ifEmpty { "3600" }
    fun maxHistory(c: Context) = Config.get(c, "proxy_hist", "60000").filter { it.isDigit() }.ifEmpty { "0" }
    private fun dir(c: Context) = File(Linux.rootfs(c), "root/.cc-proxy")

    /** Copies the proxy sources and start script into Linux. Safe to call before every session. */
    fun install(c: Context): Boolean = try {
        val d = dir(c); File(d, "app").mkdirs()
        for (f in FILES) c.assets.open("ccproxy/$f").use { i -> File(d, f).outputStream().use { o -> i.copyTo(o) } }
        c.assets.open("ccproxy/start.sh").use { i -> File(d, "start.sh").outputStream().use { o -> i.copyTo(o) } }
        true
    } catch (_: Exception) { false }

    // ---------- OpenAI-format bridge ----------
    /** True when the endpoint speaks the OpenAI chat API, so Claude Code's requests must be translated. */
    fun bridgeOn(c: Context) = Config.get(c, "base_url").isNotBlank() &&
        (Config.get(c, "api_format", "anthropic") == "openai" || Config.get(c, "base_url").contains("generativelanguage.googleapis.com", ignoreCase = true))

    /** Copies the bridge script and its start script into Linux. */
    fun installBridge(c: Context): Boolean = try {
        val d = dir(c); d.mkdirs()
        for (f in listOf("openai_bridge.py", "start-bridge.sh"))
            c.assets.open("ccproxy/$f").use { i -> File(d, f).outputStream().use { o -> i.copyTo(o) } }
        true
    } catch (_: Exception) { false }

    private fun sq(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /** Shell snippet run before `claude`: starts the bridge and points Claude Code at it only if it came up. */
    fun bridgePrefix(c: Context, port: Int): String =
        "OPENAI_BASE=${sq(Config.get(c, "base_url").trim().trimEnd('/'))} bash /root/.cc-proxy/start-bridge.sh $port " +
            "&& export ANTHROPIC_BASE_URL=http://127.0.0.1:$port; "

    fun freePort(): Int = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }

    /** Shell snippet run before `claude`: starts the proxy and points Claude Code at it only if it came up. */
    fun shellPrefix(c: Context, port: Int): String =
        "PROXY_UPSTREAM=\"\$ANTHROPIC_BASE_URL\" CACHE_TTL=${ttl(c)} MAX_HISTORY_TOKENS=${maxHistory(c)} " +
            "bash /root/.cc-proxy/start.sh $port && export ANTHROPIC_BASE_URL=http://127.0.0.1:$port; "

    /** Live counters from the proxy of a running session (call off the main thread). */
    fun stats(port: Int): JSONObject? = try {
        val cn = URL("http://127.0.0.1:$port/stats").openConnection() as HttpURLConnection
        try {
            cn.connectTimeout = 1500; cn.readTimeout = 2500
            cn.inputStream.bufferedReader().use { JSONObject(it.readText()) }
        } finally { cn.disconnect() }
    } catch (_: Exception) { null }

    fun logTail(c: Context, port: Int, lines: Int = 12): String = try {
        File(dir(c), "proxy-$port.log").readLines().filter { "cache=" in it }.takeLast(lines).joinToString("\n") {
            it.substringAfter("INFO ").replace(Regex("^\\[\\w+\\] /v1/messages model=\\S+ "), "")
                .replace(Regex(" cache_read=\\d+ cache_write=\\d+"), "").replace(Regex(" status=\\d+"), "")
        }
    } catch (_: Exception) { "" }

    /** Human-readable status for the stats dialog. */
    fun describe(s: JSONObject): String {
        val hits = s.optInt("hits"); val co = s.optInt("coalesced"); val miss = s.optInt("misses")
        val total = hits + co + miss
        return "Requests: $total   (cache hits $hits · merged $co · sent to API $miss)\n" +
            "Tokens billed by the API: ${s.optLong("upstream_input_tokens")} in / ${s.optLong("upstream_output_tokens")} out\n" +
            "Saved by cache: ${s.optLong("saved_by_cache")} tokens\n" +
            "Saved by trimming (estimate): ${s.optLong("saved_by_trim")} tokens\n" +
            "Total saved: ${s.optLong("total_saved_tokens")} tokens"
    }

    /** Dialog with live proof that the proxy is running: request counts, cache hits, tokens saved, recent requests. */
    fun showStats(a: Activity) {
        val port = Sessions.current?.let { ports[it] } ?: ports.values.firstOrNull()
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val body = Ui.text(a, "Loading…", 13.5f, Ui.TEXT).apply { setLineSpacing(0f, 1.2f) }
        val log = Ui.text(a, "", 11f, Ui.DIM).apply { setTypeface(android.graphics.Typeface.MONOSPACE) }
        box.addView(body); box.addView(log, Ui.lp(top = 12, c = a))
        fun load() {
            if (!on(a)) { body.text = "The proxy is off.\nTurn it on in Settings → Token-saving proxy, Save, then start a new Claude session."; return }
            if (port == null) {
                body.text = "No open Claude session is using the proxy.\nStart a new session: its tab shows ◈ when the proxy is active. " +
                    "If the terminal printed \"did not start\", that session used the direct API."
                return
            }
            thread {
                val s = stats(port)
                val tail = logTail(a, port)
                a.runOnUiThread {
                    if (s == null) body.text = "Proxy on port $port is not answering. It stops when its session closes."
                    else {
                        body.text = "● Proxy running on 127.0.0.1:$port\n\n" + describe(s) +
                            "\n\nSaved answers in cache: ${s.optJSONObject("cache")?.optInt("entries") ?: 0}"
                        log.text = if (tail.isEmpty()) "No requests yet. Send a message in Claude." else "Recent requests:\n$tail"
                    }
                }
            }
        }
        load()
        Ui.modal(a, "Token-saving proxy", box,
            Ui.Btn("Refresh") { _ -> load() },
            Ui.Btn("Close", primary = true) { d -> d.dismiss() }).show()
    }
}
