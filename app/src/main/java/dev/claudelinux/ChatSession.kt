package dev.claudelinux

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.Executors
import dev.claudelinux.ChatSession.Att
import dev.claudelinux.ChatSession.Item
import dev.claudelinux.ChatSession.USER
import dev.claudelinux.ChatSession.AI
import dev.claudelinux.ChatSession.TOOL
import dev.claudelinux.ChatSession.NOTE
import dev.claudelinux.ChatSession.FILE

/**
 * One chat with Claude Code, shown in [ChatActivity]. Claude Code runs headless inside Linux
 * (`claude -p --input-format stream-json --output-format stream-json`): we write user messages to its stdin
 * and turn the JSON events it prints into [Item]s. The object outlives the screen, so leaving the chat or
 * rotating the phone never loses the conversation. Everything here runs on the main thread except the IO executor.
 */

/**
 * All open Claude Code chats (tabs). Each tab is a [Chat] with its own Claude Code process. The properties below
 * forward to the selected tab, so screens that only care about "the chat on screen" keep working unchanged.
 */
object ChatSession {
    const val USER = 0
    const val AI = 1
    const val TOOL = 2
    const val NOTE = 3
    const val FILE = 4
    const val MAX_TABS = 8

    class Item(val kind: Int, var text: String = "") {
        var toolId = ""
        var toolName = ""
        var result: String? = null
        var isError = false
        var streaming = false
        var files: List<String> = emptyList()      // USER: guest paths of attachments
        var images: List<File> = emptyList()       // USER: image attachments to show as thumbnails
    }

    class Att(val guest: String, val host: File) { val name: String get() = host.name }

    val tabs = ArrayList<ChatTab>().also { it.add(ChatTab(1)) }
    private var counter = 1
    var current: ChatTab = tabs[0]
        private set

    /** Called on the main thread. null = the list changed shape; an Item = only that item changed. Only for the selected tab. */
    var onChange: ((Item?) -> Unit)? = null
    /** The tab list, a tab's busy/unread state or the selection changed. */
    var onTabs: (() -> Unit)? = null
    private var appCtx: Context? = null

    /** Starts Claude Code in the background for the selected tab so the first message gets an instant reply. */
    fun prewarm(c: Context? = null) {
        (c?.applicationContext ?: appCtx)?.let { appCtx = it; current.prewarm(it) }
    }

    private fun key(mode: String, id: String?, prompt: String?) = "$mode|${id ?: ""}|${prompt ?: ""}"

    /** Removes the "Claude Code is warm" marker so the start-up shell waits for the process that is about to start. */
    fun clearWarm(c: Context) { try { File(Linux.rootfs(c), "root/.cc-warm").delete() } catch (_: Exception) {} }

    /**
     * Boots Claude Code for the chat that is about to open. Called while the start-up shell is on screen, so the
     * chat window opens with Claude Code already running and the first message gets an instant reply.
     */
    fun warmUp(c: Context, mode: String, resumeId: String?, prompt: String?) {
        val app = c.applicationContext
        appCtx = app
        val k = key(mode, resumeId, prompt)
        if (current.warmKey == k) return
        if (current.hasChat && current.warmKey == null) {   // an existing chat: just make sure its process is running
            current.prewarm(app)
            if (current.warm) current.publishWarm()
            return
        }
        current.begin(c, mode, resumeId, prompt)
        current.warmKey = k
    }

    val items: ArrayList<Item> get() = current.items
    val sessionId: String? get() = current.sessionId
    val model: String get() = current.model
    val busy: Boolean get() = current.busy
    val usage: TokenStats get() = current.usage
    val alive: Boolean get() = current.alive
    val hasChat: Boolean get() = tabs.any { it.hasChat }

    fun begin(c: Context, mode: String, resumeId: String?, prompt: String?) { appCtx = c.applicationContext; current.begin(c, mode, resumeId, prompt) }
    fun stop() = current.stop()
    fun send(c: Context, text: String, atts: List<Att>) = current.send(c, text, atts)

    /** Light-weight: only the token counters changed (no list rebuild, no scrolling). */
    var onUsage: (() -> Unit)? = null
    internal fun usageChanged(chat: ChatTab) { if (chat === current) onUsage?.invoke() }

    internal fun dispatch(chat: ChatTab, item: Item?) {
        if (chat === current) onChange?.invoke(item) else chat.unread = true
        if (item == null || chat !== current) onTabs?.invoke()
    }

    /** Opens a new empty tab and selects it. Returns false when the limit is reached. */
    fun newTab(): Boolean {
        if (tabs.size >= MAX_TABS) return false
        val t = ChatTab(++counter)
        tabs.add(t); current = t
        onTabs?.invoke(); onChange?.invoke(null)
        prewarm()
        return true
    }

    fun select(t: ChatTab) {
        if (!tabs.contains(t)) return
        current = t; t.unread = false
        onTabs?.invoke(); onChange?.invoke(null)
        prewarm()
    }

    fun close(t: ChatTab) {
        val i = tabs.indexOf(t); if (i < 0) return
        t.shutdown()
        tabs.removeAt(i)
        if (tabs.isEmpty()) tabs.add(ChatTab(++counter))
        if (current === t) { current = tabs[(i - 1).coerceAtLeast(0)]; current.unread = false }
        onTabs?.invoke(); onChange?.invoke(null)
    }

    /** Start / resume / continue a chat: reuse the selected tab when it is empty, otherwise open a new tab. */
    fun openFor(c: Context, mode: String, resumeId: String?, prompt: String?) {
        // Already booted during start-up for exactly this chat: keep that running process.
        if (current.warmKey == key(mode, resumeId, prompt)) { current.warmKey = null; onTabs?.invoke(); return }
        val stale = current.warmKey != null   // booted for something else: reuse the tab, restart it
        current.warmKey = null
        if (!stale && current.hasChat && tabs.size < MAX_TABS) { val t = ChatTab(++counter); tabs.add(t); current = t }
        current.begin(c, mode, resumeId, prompt)
        onTabs?.invoke()
    }
}

/** Token counters for one chat, filled from the usage Claude Code reports on every API call. t* = the current reply, the rest = whole chat. */
class TokenStats {
    var calls = 0; var inTok = 0L; var outTok = 0L; var cacheRead = 0L; var cacheWrite = 0L
    var tCalls = 0; var tIn = 0L; var tOut = 0L; var tCacheRead = 0L; var tCacheWrite = 0L
    var lastCtx = 0L        // prompt size of the latest API call (what is in the context window now)
    var estExtra = 0L       // estimated output of the call that is still streaming (not yet reported by the API)
    var costUsd = 0.0       // cumulative, as reported by Claude Code
    var turnStartCost = 0.0
    var turnStartMs = 0L
    val total: Long get() = inTok + outTok + cacheRead + cacheWrite
    val tTotal: Long get() = tIn + tOut + tCacheRead + tCacheWrite
    fun reset() { calls = 0; inTok = 0; outTok = 0; cacheRead = 0; cacheWrite = 0; lastCtx = 0; estExtra = 0; costUsd = 0.0; newTurn() }
    fun newTurn() { tCalls = 0; tIn = 0; tOut = 0; tCacheRead = 0; tCacheWrite = 0; estExtra = 0; turnStartCost = costUsd; turnStartMs = System.currentTimeMillis() }

    /** "12.3k" style. */
    fun k(n: Long): String = if (n < 1000) "$n" else if (n < 100_000) String.format("%.1fk", n / 1000.0) else "${n / 1000}k"

    /** Progress line in the status bar while Claude works (this reply only). */
    fun live(): String = if (tCalls == 0) "" else
        "call $tCalls · context ${k(lastCtx)} · out ${if (estExtra > 0) "~" else ""}${k(tOut + estExtra)} · this reply ${k(tTotal + estExtra)}"

    /** Final line added to the chat after a reply. */
    fun final(): String {
        val c = costUsd - turnStartCost
        val secs = (System.currentTimeMillis() - turnStartMs) / 1000.0
        return "Tokens · $tCalls API call${if (tCalls == 1) "" else "s"} · in ${k(tIn)} · out ${k(tOut)} · cache ${k(tCacheRead)} read / ${k(tCacheWrite)} written" +
            "\nThis reply ${k(tTotal)} · chat total ${k(total)} · context ${k(lastCtx)}" +
            (if (c > 0) String.format(" · $%.4f", c) else "") + String.format(" · %.1fs", secs)
    }
}

/** One chat tab with Claude Code. */
class ChatTab(val num: Int) {
    val items = ArrayList<Item>()
    var sessionId: String? = null
    var model: String = ""
    var busy = false
    val usage = TokenStats()
    private var callOut = 0L                       // output tokens already counted for the running API call
    private var estChars = 0                       // characters streamed in the running call, for a live output estimate
    private var lastShown = 0L
    private val countedMsgs = HashSet<String>()    // message ids counted from stream events
    var unread = false
    val title: String get() = items.firstOrNull { it.kind == USER && it.text.isNotBlank() }
        ?.text?.trim()?.replace('\n', ' ')?.take(18) ?: "Chat $num"

    private val ui = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var proc: Process? = null
    private var live: Item? = null
    private var userStopped = false
    private var startResume: String? = null
    private var startContinue = false
    private var startPrompt: String? = null
    private var appCtx: Context? = null
    @Volatile private var gotInput = false
    /** Set when this tab was started during app start-up for a specific chat (see [ChatSession.warmUp]). */
    var warmKey: String? = null
    /** True once the Claude Code process has finished loading and waits for the first message. */
    @Volatile var warm = false

    /** Marks Claude Code as ready and tells the start-up shell (it waits for this file) to open the chat. */
    fun publishWarm() {
        warm = true
        val c = appCtx ?: return
        try { File(Linux.rootfs(c), "root/.cc-warm").writeText("1") } catch (_: Exception) {}
    }

    val alive: Boolean get() = proc?.isAlive == true
    val hasChat: Boolean get() = items.isNotEmpty() || alive

    private fun changed(i: Item? = null) { ChatSession.dispatch(this, i) }

    /** Closes this tab: stops Claude Code without leaving a note. */
    fun shutdown() { userStopped = true; killProc(); busy = false; live = null }

    /** Prepares a new, resumed or continued chat. Claude Code itself starts with the first message. */
    fun begin(c: Context, mode: String, resumeId: String?, prompt: String?) {
        appCtx = c.applicationContext
        killProc()
        items.clear(); live = null; busy = false; model = ""; sessionId = null; usage.reset(); callOut = 0; estChars = 0; countedMsgs.clear()
        startResume = null; startContinue = false; startPrompt = prompt
        when (mode) {
            "resume" -> {
                val id = resumeId?.takeIf { Regex("[A-Za-z0-9-]{8,64}").matches(it) }
                startResume = id; sessionId = id
                if (id != null) loadHistory(c.applicationContext, id)
            }
            "continue" -> startContinue = true
        }
        changed()
        prewarm(c.applicationContext)
    }

    /** Spawns Claude Code now (idle, waiting on stdin) so the first message does not pay the startup cost. */
    fun prewarm(c: Context) {
        appCtx = c.applicationContext
        if (proc?.isAlive == true || !Linux.extracted(c)) return
        val app = c.applicationContext
        io.execute { try { if (proc?.isAlive != true) spawn(app) } catch (_: Throwable) { ui.post { publishWarm() } } }   // a failure here is retried by send()
    }

    fun stop() {
        if (!alive && !busy) return
        userStopped = true
        killProc()
        busy = false; live?.streaming = false; live = null
        note("Stopped. Your next message continues this chat.", false)
    }

    private fun killProc() {
        val p = proc ?: return
        proc = null
        warm = false; appCtx?.let { ChatSession.clearWarm(it) }
        try { p.destroy() } catch (_: Exception) {}
        Thread { try { Thread.sleep(1500); if (p.isAlive) p.destroyForcibly() } catch (_: Exception) {} }.start()
    }

    private fun note(t: String, err: Boolean) {
        items.add(Item(NOTE, t).also { it.isError = err })
        changed()
    }

    /** Sends a message (and attachments) to Claude. Starts Claude Code first if it is not running. */
    fun send(c: Context, text: String, atts: List<Att>) {
        appCtx = c.applicationContext
        val app = c.applicationContext
        val it = Item(USER, text)
        it.files = atts.map { a -> a.guest }
        it.images = atts.filter { a -> Outbox.isImage(a.name) }.map { a -> a.host }
        items.add(it)
        usage.newTurn()
        busy = true
        changed()
        io.execute {
            try {
                if (proc?.isAlive != true) spawn(app)
                val line = buildMessage(text, atts)
                val p = proc ?: throw IllegalStateException("Claude Code did not start")
                gotInput = true
                p.outputStream.write((line + "\n").toByteArray(Charsets.UTF_8))
                p.outputStream.flush()
            } catch (e: Throwable) {
                ui.post { busy = false; note("Could not send: " + (e.message ?: e.javaClass.simpleName), true) }
            }
        }
    }

    private fun mediaType(name: String): String? = when (name.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"; "jpg", "jpeg" -> "image/jpeg"; "gif" -> "image/gif"; "webp" -> "image/webp"; else -> null
    }

    private fun buildMessage(text: String, atts: List<Att>): String {
        val content = JSONArray()
        for (a in atts) {
            val mt = mediaType(a.name) ?: continue
            if (!a.host.isFile || a.host.length() > 3_500_000L) continue   // bigger images are read from disk by Claude instead
            val b64 = Base64.encodeToString(a.host.readBytes(), Base64.NO_WRAP)
            content.put(JSONObject().put("type", "image").put("source",
                JSONObject().put("type", "base64").put("media_type", mt).put("data", b64)))
        }
        var t = text.trim()
        if (atts.isNotEmpty()) {
            if (t.isEmpty()) t = "Please look at the attached file(s)."
            t += "\n\n[Attached files on disk: " + atts.joinToString(", ") { a -> a.guest } + "]"
        }
        content.put(JSONObject().put("type", "text").put("text", t))
        return JSONObject().put("type", "user").put("message", JSONObject().put("role", "user").put("content", content)).toString()
    }

    // ---------- process ----------
    private fun spawn(c: Context) {
        if (Sessions.startup == null) Linux.prepare(c, false)   // the start-up shell has just prepared everything; do not rewrite files it is reading
        Config.seedClaudeJson(c)
        val dir = Config.workDir(c)
        val none = Config.sysNone(c)
        val usePrompt = !startPrompt.isNullOrBlank() && Config.writePromptFile(c, startPrompt!!)
        val useSys = !none && Config.sysOn(c) && Config.writeSystemFile(c)
        val sflag = if (none) " --system-prompt \" \"" else if (useSys) " --system-prompt \"\$(cat /root/.cc-system.txt)\"" else ""
        val useHint = !none && Outbox.writeHint(c)
        val extra = listOfNotNull(if (useHint) "/root/.cc-files.txt" else null, if (usePrompt) "/root/.cc-prompt.txt" else null)
        val pflag = sflag + if (extra.isNotEmpty()) " --append-system-prompt \"\$(cat ${extra.joinToString(" ")})\"" else ""
        // Resume the same conversation when Claude Code had to be restarted (after Stop, or if it was killed).
        val rid = sessionId ?: startResume
        val flag = when { rid != null -> " --resume $rid"; startContinue -> " --continue"; else -> "" }
        startContinue = false
        // Without "Never ask", Claude Code cannot show a Yes/No prompt here, so edits and commands are refused.
        val perm = if (Config.getBool(c, "yolo", false)) " --dangerously-skip-permissions" else ""
        val proxyPort = if (ProxyMgr.on(c) && ProxyMgr.install(c)) ProxyMgr.freePort() else null
        val bridgePort = if (ProxyMgr.bridgeOn(c) && ProxyMgr.installBridge(c)) ProxyMgr.freePort() else null
        val prefix = (bridgePort?.let { ProxyMgr.bridgePrefix(c, it) } ?: "") + (proxyPort?.let { ProxyMgr.shellPrefix(c, it) } ?: "")
        val script = "mkdir -p '$dir' /root/inbox /root/outbox; cd '$dir' 2>/dev/null; bash /root/cc-ensure.sh >&2; " + prefix +
            "/root/.local/bin/claude -p --input-format stream-json --output-format stream-json --verbose --include-partial-messages" +
            "$flag$perm --add-dir /root/inbox$pflag"

        val argv = Linux.argv(c, listOf("/bin/bash", "-lc", script))
        val cmd = ArrayList<String>()
        cmd.add(Linux.prootPath(c)); cmd.addAll(argv.drop(1))
        val pb = ProcessBuilder(cmd).directory(c.filesDir)
        val env = pb.environment()
        env.clear()
        for (kv in Linux.env(c)) { val k = kv.indexOf('='); if (k > 0) env[kv.substring(0, k)] = kv.substring(k + 1) }
        val p = pb.start()
        proc = p
        userStopped = false
        gotInput = false
        warm = false
        // Fallback: Node has loaded and waits for the first message even if Claude Code prints nothing before it.
        ui.postDelayed({ if (proc === p && !warm) publishWarm() }, 6000)
        try { c.startForegroundService(Intent(c, KeepAliveService::class.java)) } catch (_: Exception) {}

        val err = StringBuilder()
        Thread {
            try {
                p.errorStream.bufferedReader().use { r ->
                    val buf = CharArray(2048)
                    while (true) {
                        val n = r.read(buf); if (n < 0) break
                        synchronized(err) { err.append(buf, 0, n); if (err.length > 4000) err.delete(0, err.length - 4000) }
                    }
                }
            } catch (_: Exception) {}
        }.start()
        Thread {
            try {
                BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8)).use { r ->
                    while (true) {
                        val line = r.readLine() ?: break
                        if (!line.startsWith("{")) continue
                        if (!warm) ui.post { if (proc === p && !warm) publishWarm() }
                        val o = try { JSONObject(line) } catch (_: Exception) { continue }
                        ui.post { if (proc === p || proc == null) handle(o) }
                    }
                }
            } catch (_: Exception) {}
            val code = try { p.waitFor() } catch (_: Exception) { -1 }
            val tail = synchronized(err) { err.toString().trim() }
            ui.post { onExit(p, code, tail) }
        }.start()
    }

    private fun onExit(p: Process, code: Int, stderr: String) {
        if (proc === p) proc = null else if (proc != null) return   // an older process, already replaced
        warm = false; appCtx?.let { ChatSession.clearWarm(it) }
        if (Sessions.startup != null) { publishWarm(); warm = false }   // do not leave the start-up shell waiting; the error shows when you send
        val wasBusy = busy
        busy = false
        live?.streaming = false; live = null
        if (!userStopped && (wasBusy || (code != 0 && gotInput))) {
            val why = stderr.lines().filter { it.isNotBlank() }.takeLast(6).joinToString("\n").take(700)
            note("Claude Code stopped (exit $code)." + (if (why.isNotEmpty()) "\n$why" else "") + "\nSend a message to start it again.", true)
        } else changed()
        userStopped = false
        if (Sessions.list.isEmpty() && ChatSession.tabs.none { it.alive } && appCtx != null) try { appCtx!!.stopService(Intent(appCtx, KeepAliveService::class.java)) } catch (_: Exception) {}
    }

    // ---------- events ----------
    /** Adds the usage of one API call. [start] = the call just began (message_start carries the prompt side). */
    private fun addUsage(u: JSONObject?, msgId: String, start: Boolean) {
        if (u == null) return
        val st = usage
        if (start) {
            st.calls++; st.tCalls++
            callOut = 0; estChars = 0; lastShown = 0
            val fresh = u.optLong("input_tokens"); val cr = u.optLong("cache_read_input_tokens"); val cw = u.optLong("cache_creation_input_tokens")
            st.inTok += fresh; st.cacheRead += cr; st.cacheWrite += cw
            st.tIn += fresh; st.tCacheRead += cr; st.tCacheWrite += cw
            st.lastCtx = fresh + cr + cw
            if (msgId.isNotEmpty()) countedMsgs.add(msgId)
        }
        val out = u.optLong("output_tokens")
        if (out > callOut) { st.outTok += out - callOut; st.tOut += out - callOut; callOut = out }
        st.estExtra = 0
    }

    private fun handle(o: JSONObject) {
        // Token usage: every API call reports it (message_start = prompt side, message_delta = running output count).
        if (o.optString("type") == "stream_event") {
            val ev = o.optJSONObject("event")
            when (ev?.optString("type")) {
                "message_start" -> { val m = ev.optJSONObject("message"); addUsage(m?.optJSONObject("usage"), m?.optString("id") ?: "", true); ChatSession.usageChanged(this) }
                "message_delta" -> { addUsage(ev.optJSONObject("usage"), "", false); ChatSession.usageChanged(this) }
                "content_block_delta" -> {
                    // message_delta only arrives when the call ends, so estimate the running output (~4 chars per token).
                    val d = ev.optJSONObject("delta")
                    estChars += (d?.optString("text") ?: "").length + (d?.optString("partial_json") ?: "").length + (d?.optString("thinking") ?: "").length
                    val est = (estChars / 4).toLong()
                    if (est > callOut && est - lastShown >= 8) { usage.estExtra = est - callOut; lastShown = est; ChatSession.usageChanged(this) }
                }
            }
        } else if (o.optString("type") == "assistant") {
            // Fallback when no stream events arrive: count each message once, by id.
            val m = o.optJSONObject("message"); val id = m?.optString("id") ?: ""
            if (id.isNotEmpty() && id !in countedMsgs) { addUsage(m?.optJSONObject("usage"), id, true); ChatSession.usageChanged(this) }
        }
        val parent = o.opt("parent_tool_use_id")
        if (parent != null && parent != JSONObject.NULL && parent.toString().isNotEmpty()) return   // sub-agent chatter
        when (o.optString("type")) {
            "system" -> if (o.optString("subtype") == "init") {
                o.optString("session_id").takeIf { it.isNotEmpty() }?.let { sessionId = it }
                o.optString("model").takeIf { it.isNotEmpty() }?.let { model = it }
                changed()
            }
            "stream_event" -> {
                val ev = o.optJSONObject("event") ?: return
                when (ev.optString("type")) {
                    "content_block_start" -> if (ev.optJSONObject("content_block")?.optString("type") == "text") startLive()
                    "content_block_delta" -> {
                        val d = ev.optJSONObject("delta") ?: return
                        if (d.optString("type") == "text_delta") {
                            val l = live ?: startLive()
                            l.text += d.optString("text")
                            changed(l)
                        }
                    }
                }
            }
            "assistant" -> {
                val blocks = o.optJSONObject("message")?.optJSONArray("content") ?: return
                for (k in 0 until blocks.length()) {
                    val b = blocks.optJSONObject(k) ?: continue
                    when (b.optString("type")) {
                        "text" -> {
                            val t = b.optString("text")
                            val l = live
                            if (l != null) { l.text = t; l.streaming = false; live = null; changed(l) }
                            else if (t.isNotBlank()) { items.add(Item(AI, t)); changed() }
                        }
                        "tool_use" -> {
                            live?.let { it.streaming = false; live = null; changed(it) }
                            val it = Item(TOOL, summary(b.optString("name"), b.optJSONObject("input")))
                            it.toolId = b.optString("id"); it.toolName = b.optString("name")
                            items.add(it); changed()
                        }
                    }
                }
            }
            "user" -> {
                val blocks = o.optJSONObject("message")?.optJSONArray("content") ?: return
                for (k in 0 until blocks.length()) {
                    val b = blocks.optJSONObject(k) ?: continue
                    if (b.optString("type") != "tool_result") continue
                    val id = b.optString("tool_use_id")
                    val text = flatten(b.opt("content"))
                    val tool = items.lastOrNull { it.kind == TOOL && it.toolId == id }
                    if (tool != null) { tool.result = text; tool.isError = b.optBoolean("is_error"); changed(tool) }
                    // cc-send prints "Sent to phone Outbox: <name> (<n> bytes)": show each file in the chat.
                    for (m in Regex("Sent to phone Outbox: (\\S+) \\(").findAll(text)) {
                        val name = m.groupValues[1]
                        if (items.none { it.kind == FILE && it.text == name && it.toolId == id }) {
                            items.add(Item(FILE, name).also { it.toolId = id }); changed()
                        }
                    }
                }
            }
            "result" -> {
                if (o.has("total_cost_usd")) usage.costUsd = o.optDouble("total_cost_usd", usage.costUsd)
                if (usage.tCalls > 0) { usage.estExtra = 0; items.add(Item(NOTE, usage.final())); usage.newTurn(); usage.tCalls = 0 }
                o.optString("session_id").takeIf { it.isNotEmpty() }?.let { sessionId = it }
                live?.let { it.streaming = false; live = null; changed(it) }
                busy = false
                if (o.optBoolean("is_error")) {
                    val r = o.optString("result").ifBlank { o.optString("subtype") }
                    note("Error: " + r.take(600), true)
                } else changed()
            }
        }
    }

    private fun startLive(): Item {
        val l = Item(AI, "").also { it.streaming = true }
        live = l; items.add(l); changed()
        return l
    }

    private fun flatten(v: Any?): String = when (v) {
        is String -> v
        is JSONArray -> (0 until v.length()).joinToString("\n") { i -> v.optJSONObject(i)?.optString("text") ?: "" }
        else -> ""
    }

    private fun summary(name: String, input: JSONObject?): String {
        if (input == null) return ""
        val s = when (name) {
            "Bash" -> input.optString("command")
            "Read", "Write", "Edit", "MultiEdit", "NotebookEdit" -> input.optString("file_path")
            "Grep", "Glob" -> input.optString("pattern")
            "WebFetch" -> input.optString("url")
            "WebSearch" -> input.optString("query")
            "Task" -> input.optString("description")
            else -> input.toString()
        }
        return s.replace('\n', ' ').take(200)
    }

    // ---------- history of a resumed chat ----------
    private fun loadHistory(c: Context, id: String) {
        io.execute {
            val loaded = ArrayList<Item>()
            try {
                val root = File(Linux.rootfs(c), "root/.claude/projects")
                val f = root.listFiles()?.map { File(it, "$id.jsonl") }?.firstOrNull { it.isFile }
                f?.forEachLine { line ->
                    val o = try { JSONObject(line) } catch (_: Exception) { return@forEachLine }
                    if (o.optBoolean("isSidechain") || o.optBoolean("isMeta")) return@forEachLine
                    val msg = o.optJSONObject("message") ?: return@forEachLine
                    val content = msg.opt("content")
                    when (o.optString("type")) {
                        "user" -> {
                            if (content is String) { if (!content.startsWith("<")) loaded.add(Item(USER, content)) }
                            else if (content is JSONArray) for (k in 0 until content.length()) {
                                val b = content.optJSONObject(k) ?: continue
                                when (b.optString("type")) {
                                    "text" -> if (!b.optString("text").startsWith("<")) loaded.add(Item(USER, b.optString("text")))
                                    "tool_result" -> loaded.lastOrNull { it.kind == TOOL && it.toolId == b.optString("tool_use_id") }?.let {
                                        it.result = flatten(b.opt("content")); it.isError = b.optBoolean("is_error")
                                    }
                                }
                            }
                        }
                        "assistant" -> if (content is JSONArray) for (k in 0 until content.length()) {
                            val b = content.optJSONObject(k) ?: continue
                            when (b.optString("type")) {
                                "text" -> if (b.optString("text").isNotBlank()) loaded.add(Item(AI, b.optString("text")))
                                "tool_use" -> loaded.add(Item(TOOL, summary(b.optString("name"), b.optJSONObject("input"))).also {
                                    it.toolId = b.optString("id"); it.toolName = b.optString("name")
                                })
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
            val keep = if (loaded.size > 300) loaded.subList(loaded.size - 300, loaded.size).toList() else loaded
            ui.post { if (sessionId == id) { items.addAll(0, keep); changed() } }
        }
    }
}
