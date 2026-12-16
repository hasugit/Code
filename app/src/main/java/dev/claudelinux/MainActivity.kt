package dev.claudelinux

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.*
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import org.json.JSONArray
import kotlin.concurrent.thread

object Sessions {
    val list = mutableListOf<TerminalSession>()
    val names = HashMap<TerminalSession, String>()
    var current: TerminalSession? = null
    var setup: TerminalSession? = null
    /** The visible start-up shell that runs before the chat window opens (once per app start). */
    var startup: TerminalSession? = null
    var startupDone = false
    var startupReady = false
    var afterStartup: (() -> Unit)? = null
    /** Set once the crash logger is installed, so recreating the Activity never stacks another handler on top. */
    @Volatile var crashHooked = false
}

/** One shared client so sessions survive the Activity being recreated. */
object SessionClient : TerminalSessionClient {
    var view: TerminalView? = null
    var ctx: Context? = null
    var onFinished: ((TerminalSession) -> Unit)? = null

    override fun onTextChanged(changedSession: TerminalSession) { view?.onScreenUpdated() }
    override fun onTitleChanged(changedSession: TerminalSession) {}
    override fun onSessionFinished(finishedSession: TerminalSession) { onFinished?.invoke(finishedSession) }
    override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {
        val c = ctx ?: return
        c.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("terminal", text ?: ""))
    }
    override fun onPasteTextFromClipboard(session: TerminalSession?) {
        val c = ctx ?: return
        val t = c.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(c)?.toString() ?: return
        (session ?: view?.currentSession)?.emulator?.paste(t)
    }
    override fun onBell(session: TerminalSession) {}
    override fun onColorsChanged(session: TerminalSession) {}
    override fun onTerminalCursorStateChange(state: Boolean) {}
    override fun getTerminalCursorStyle(): Int? = null
    override fun logError(tag: String?, message: String?) {}
    override fun logWarn(tag: String?, message: String?) {}
    override fun logInfo(tag: String?, message: String?) {}
    override fun logDebug(tag: String?, message: String?) {}
    override fun logVerbose(tag: String?, message: String?) {}
    override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {}
    override fun logStackTrace(tag: String?, e: Exception?) {}
}

class MainActivity : Activity() {
    private companion object { @Volatile var autoOpened = false }

    private lateinit var terminal: TerminalView
    private lateinit var titleView: TextView
    private lateinit var subView: TextView
    private lateinit var chromeLabel: TextView
    private lateinit var panel: ScrollView
    private lateinit var panelBox: LinearLayout
    private lateinit var panelTitle: TextView
    private lateinit var panelText: TextView
    private lateinit var panelBar: ProgressBar
    private lateinit var panelBtns: LinearLayout
    private lateinit var panelSteps: LinearLayout
    private lateinit var ctrlBtn: Button
    private lateinit var altBtn: Button
    private lateinit var composer: LinearLayout
    private lateinit var msgBox: EditText
    private lateinit var sendBtn: TextView
    private lateinit var outboxChip: TextView
    private lateinit var quickRow: LinearLayout
    private var outboxCount = -1
    private var ctrlOn = false
    private var altOn = false
    private var shiftOn = false
    private var fontSp = 14f
    /** true = text-input mode (message box visible). false = raw keys (message box hidden). */
    private var charBased = true
    private val ui = Handler(Looper.getMainLooper())

    private fun dp(v: Int) = Ui.dp(this, v)
    private fun px(sp: Float) = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics).toInt()
    private fun ime() = getSystemService(InputMethodManager::class.java)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashLogger()
        // Ask once, and only while it is still missing (not on every rotation or restart).
        if (savedInstanceState == null && Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        // Sessions that ended while the screen was closed are dropped here, so tabs never point at dead terminals.
        val dead = Sessions.list.filter { !it.isRunning }
        if (dead.isNotEmpty()) {
            dead.forEach { Sessions.names.remove(it); ProxyMgr.ports.remove(it) }
            Sessions.list.removeAll(dead.toSet())
            if (Sessions.current in dead) Sessions.current = null
            if (Sessions.setup in dead) Sessions.setup = null
            if (Sessions.list.isEmpty()) stopService(Intent(this, KeepAliveService::class.java))
        }

        charBased = false // message box removed: type straight into the terminal
        fontSp = Config.get(this, "font_sp", "14").toFloatOrNull()?.coerceIn(8f, 32f) ?: 14f

        // Terminal background matches the console window. Applies to sessions started from now on.
        try {
            val colors = java.util.Properties().apply { setProperty("background", "#101116") }
            com.termux.terminal.TerminalColors.COLOR_SCHEME.updateWith(colors)
        } catch (_: Throwable) {}

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG) }
        root.addView(buildTopBar(), Ui.lp())

        // The terminal sits in a rounded "window" with its own title bar, like WanXiang.
        val window = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.round(Ui.TERM_BG, 16, this@MainActivity, Ui.TERM_BORDER)
            clipToOutline = true
        }
        window.addView(buildChrome(), Ui.lp())
        val stack = FrameLayout(this).apply { setPadding(dp(8), dp(6), dp(8), dp(6)) }
        terminal = TerminalView(this, null).apply {
            setTerminalViewClient(VC())
            setTextSize(px(fontSp))
            isFocusable = true; isFocusableInTouchMode = true
            keepScreenOn = true
        }
        stack.addView(terminal, FrameLayout.LayoutParams(-1, -1))
        stack.addView(buildPanel(), FrameLayout.LayoutParams(-1, -1))
        window.addView(stack, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(window, LinearLayout.LayoutParams(-1, 0, 1f).apply { setMargins(dp(10), dp(4), dp(10), dp(8)) })
        // Bottom bar removed: no quick chips, no message box, no key grid. Views are still built (other code references them) but never attached.
        composer = buildComposer()
        buildKeyGrid()
        setContentView(root)

        SessionClient.view = terminal
        SessionClient.ctx = applicationContext
        SessionClient.onFinished = { s -> handleFinished(s) }

        applyMode(announce = false)

        val cur = Sessions.current
        if (cur != null && Sessions.list.contains(cur)) attach(cur) else route()
        handleShare(intent)
        autoOpenChat(savedInstanceState)
    }

    /**
     * Opening the app goes straight to the chat screen (with the + attach button) instead of the terminal.
     * Runs once per app start, so Back from the chat returns to the terminal home without reopening it.
     */
    private fun autoOpenChat(saved: Bundle?) {
        // One-time: older builds could have the chat screen switched off; turn it on again.
        if (!Config.getBool(this, "chat_ui_v48", false)) {
            Config.putBool(this, "chat_ui_v48", true)
            Config.putBool(this, "chat_ui", true)
        }
        if (saved != null || autoOpened) return
        if (intent?.action == Intent.ACTION_SEND || intent?.action == Intent.ACTION_SEND_MULTIPLE) return   // share already opens the chat
        if (Sessions.list.isNotEmpty()) return                                  // a terminal session is already running
        if (!Config.getBool(this, "chat_ui", true)) return
        if (!Linux.ready(this) || !Config.configured(this)) return
        autoOpened = true
        if (ChatSession.hasChat) {
            val open = { startActivity(Intent(this, ChatActivity::class.java)); Unit }
            if (ChatSession.alive || Sessions.startupDone) { ChatSession.prewarm(this); open() }
            else { ChatSession.clearWarm(this); runStartup(open); ChatSession.warmUp(this, "new", null, null) }
        }
        else startClaude(false, null, if (Config.promptOn(this)) Config.promptText(this) else null)
    }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); setIntent(i); handleShare(i) }

    private var resumed = false

    override fun onResume() {
        super.onResume()
        resumed = true
        ui.post(outboxPoll)
        // Keyboard mode may have been changed in Settings.
        val wantChar = false
        if (wantChar != charBased) { charBased = wantChar; applyMode(announce = false) }
        // Coming back from Settings while the "add your API" screen is showing.
        if (Sessions.current == null && panel.visibility == View.VISIBLE && Linux.ready(this) && Config.configured(this)) route()
        else if (Sessions.current == null && panel.visibility == View.VISIBLE && !Linux.extracted(this)) showSetup()
        // Linux was switched in Linux systems: decide again what to show (setup, idle or a session).
        if (Pending.reroute) { Pending.reroute = false; route() }
        // A developer tool was chosen in Developer tools: run it in a new terminal tab.
        Pending.shell?.let { (title, cmd) ->
            Pending.shell = null
            if (Linux.ready(this)) newSession(title, listOf("/bin/bash", "-lc", cmd)) else toastNotReady()
        }
        // A project was chosen in Projects: start Claude Code in it.
        if (Pending.claude) {
            Pending.claude = false
            if (Linux.ready(this) && Config.configured(this)) newClaude() else toastNotReady()
        }
        // A chat was chosen in Chats: open it with claude --resume.
        Pending.resumeId?.let { id ->
            Pending.resumeId = null
            if (Linux.ready(this) && Config.configured(this)) newClaude(resumeId = id) else toastNotReady()
        }
        // The chat's + button: boot a new tab's Claude Code in the shell, then open the tab.
        if (Pending.newTab) {
            Pending.newTab = false
            if (Linux.ready(this) && Config.configured(this)) startNewTab() else toastNotReady()
        }
        openChatIfReady()
    }

    /** Creates the new chat tab (its Claude Code process starts right away) and shows the shell until that process is ready. */
    private fun startNewTab() {
        if (Sessions.startup != null) return   // a start-up shell is already running; it opens the chat when done
        ChatSession.clearWarm(this)
        if (!ChatSession.newTab()) { Toast.makeText(this, "Up to ${ChatSession.MAX_TABS} tabs", Toast.LENGTH_SHORT).show(); return }
        ChatSession.prewarm(this)
        runStartup({ startActivity(Intent(this, ChatActivity::class.java)); Unit }, newTab = true)
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        ui.removeCallbacksAndMessages(null)   // stop any held-key repeat
        // Keep an unsent message if the app is closed or switched away.
        if (::msgBox.isInitialized) Config.put(this, "draft", msgBox.text.toString())
    }

    override fun onDestroy() {
        super.onDestroy()
        ui.removeCallbacksAndMessages(null)
        SessionClient.view = null
        SessionClient.onFinished = null
    }

    private fun installCrashLogger() {
        val f = java.io.File(filesDir, "crash.txt")
        if (f.exists()) {
            val t = try { f.readText() } catch (_: Exception) { "" }
            f.delete()
            if (t.isNotBlank()) AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert).setTitle("Last crash").setMessage(t.take(3000))
                .setPositiveButton("OK", null).show()
        }
        if (Sessions.crashHooked) return
        Sessions.crashHooked = true
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { th, e ->
            try { f.writeText(android.util.Log.getStackTraceString(e)) } catch (_: Throwable) {}
            old?.uncaughtException(th, e)
        }
    }

    // ---------- keyboard mode ----------
    /** Raw mode hides the message box (and the Type… button) so keys go straight to the terminal. */
    private fun applyMode(announce: Boolean) {
        Ui.show(composer, true) // keep quick-action chips; input row is hidden in buildComposer
        ime().restartInput(terminal)
        if (charBased) {
            ime().hideSoftInputFromWindow(terminal.windowToken, 0)
        } else {
            msgBox.clearFocus()
            terminal.requestFocus()
            // keyboard no longer pops up automatically; tap the terminal to type
        }
        if (announce) Toast.makeText(this, if (charBased) "Text input mode" else "Raw key mode — message box hidden", Toast.LENGTH_SHORT).show()
    }

    private fun setRaw(raw: Boolean) {
        Config.putBool(this, "raw_keys", raw)
        charBased = !raw
        applyMode(announce = true)
    }

    // ---------- UI pieces ----------
    private fun buildTopBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(6), dp(6))
        }
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleView = Ui.text(this, "Claude Code", 20f, Ui.TEXT, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        subView = Ui.text(this, "", 12.5f, Ui.TERM_DIM).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        titles.addView(titleView); titles.addView(subView)
        bar.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(iconBtn("▣", "Workspace") { openWorkspace() })
        bar.addView(iconBtn("＋", "New session") { newMenu() })
        bar.addView(iconBtn("≡", "Sessions") { sessionsSheet() })
        bar.addView(iconBtn("⋮", "Menu") { mainMenu() })
        refreshTabs()
        return bar
    }

    private fun iconBtn(label: String, desc: String, onClick: (View) -> Unit) = TextView(this).apply {
        text = label; textSize = 20f; setTextColor(Ui.TERM_ACCENT); gravity = Gravity.CENTER
        minWidth = dp(42); minHeight = dp(40); contentDescription = desc
        background = Ui.ripple(Ui.round(android.graphics.Color.TRANSPARENT, 20, this@MainActivity))
        isClickable = true
        setOnClickListener { Ui.tap(this); onClick(this) }
    }

    /** The window's title bar: three dots, what this terminal is running on, Copy and Paste. */
    private fun buildChrome(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Ui.TERM_BAR); setPadding(dp(12), dp(4), dp(4), dp(4))
        }
        val dots = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (c in listOf("#FF3366", "#FFB200", "#00E676"))
            dots.addView(View(this).apply { background = Ui.round(android.graphics.Color.parseColor(c), 4, this@MainActivity) },
                LinearLayout.LayoutParams(dp(8), dp(8)).apply { rightMargin = dp(6) })
        bar.addView(dots)
        chromeLabel = TextView(this).apply {
            textSize = 11.5f; setTextColor(Ui.TERM_ACCENT); gravity = Gravity.CENTER; maxLines = 1; letterSpacing = 0.1f
            setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
        }
        bar.addView(chromeLabel, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(8); rightMargin = dp(8) })
        fun action(label: String, act: () -> Unit) = bar.addView(TextView(this).apply {
            text = label; textSize = 12.5f; setTextColor(Ui.TERM_DIM); gravity = Gravity.CENTER
            minHeight = dp(40); setPadding(dp(8), 0, dp(8), 0); isClickable = true
            background = Ui.ripple(Ui.round(android.graphics.Color.TRANSPARENT, 6, this@MainActivity))
            setOnClickListener { Ui.tap(this); act() }
        })
        action("Copy") { Sessions.current?.let { copyScreen(it) } ?: Toast.makeText(this, "Nothing to copy", Toast.LENGTH_SHORT).show() }
        action("Paste") { Sessions.current?.let { SessionClient.onPasteTextFromClipboard(it) } }
        refreshTabs()
        return bar
    }

    /** Updates the header and the window title bar for the current session. */
    private fun refreshTabs() {
        if (!::subView.isInitialized) return
        val s = Sessions.current
        val distro = if (Linux.extracted(this)) Distros.spec(Linux.installedDistro(this)).label else "Linux"
        val name = s?.let { Sessions.names[it] }
        val n = Sessions.list.size
        subView.text = listOfNotNull(name, distro, "PRoot runtime", if (n > 1) "$n sessions" else null).joinToString(" · ")
        if (::chromeLabel.isInitialized)
            chromeLabel.text = "PTY ${distro.uppercase()} ${Build.SUPPORTED_ABIS.firstOrNull()?.uppercase() ?: "ARM64"}"
    }

    private fun openWorkspace() = startActivity(Intent(this, WorkspaceActivity::class.java))

    /** Open sessions: tap to switch. The current one can be renamed, copied or closed. */
    private fun sessionsSheet() {
        Ui.sheet(this, "Sessions") { box, close ->
            if (Sessions.list.isEmpty()) box.addView(Ui.text(this, "No open sessions.", 14f, Ui.DIM).apply { setPadding(dp(6), dp(4), 0, dp(8)) }, Ui.lp())
            for (s in Sessions.list) {
                val sel = s === Sessions.current
                val state = when { !s.isRunning -> "Ended"; sel -> "Current" else -> "Running" }
                val row = Ui.navRow(this, if (sel) "●" else "○", Sessions.names[s] ?: "Session", state) { close(); attach(s) }
                row.setOnLongClickListener { close(); sessionMenu(s); true }
                box.addView(row, Ui.lp())
            }
            box.addView(Ui.navRow(this, "＋", "New session…") { close(); newMenu() }, Ui.lp())
            Sessions.current?.let { cur ->
                box.addView(Ui.groupLabel(this, "Current session"), Ui.lp(top = 10, c = this).apply { bottomMargin = dp(2) })
                box.addView(Ui.navRow(this, "✎", "Rename") { close(); renameDialog(cur) }, Ui.lp())
                box.addView(Ui.navRow(this, "⧉", "Copy screen text") { close(); copyScreen(cur) }, Ui.lp())
                box.addView(Ui.navRow(this, "✕", "Close session", danger = true) { close(); closeSession(cur) }, Ui.lp())
            }
        }.show()
    }

    /** Ends a running session, or removes a tab whose session already ended (for example a failed Setup). */
    private fun closeSession(s: TerminalSession) {
        if (s.isRunning) s.finishIfRunning() else handleFinished(s)
    }

    private fun sessionMenu(s: TerminalSession) {
        Ui.sheet(this, Sessions.names[s] ?: "Session") { box, close ->
            box.addView(Ui.navRow(this, "✎", "Rename") { close(); renameDialog(s) }, Ui.lp())
            box.addView(Ui.navRow(this, "⧉", "Copy screen text") { close(); copyScreen(s) }, Ui.lp())
            box.addView(Ui.navRow(this, "✕", "Close session", danger = true) { close(); closeSession(s) }, Ui.lp())
        }.show()
    }

    private fun renameDialog(s: TerminalSession) {
        val et = Ui.input(this, Sessions.names[s] ?: "", "Session name")
        et.inputType = InputType.TYPE_CLASS_TEXT
        Ui.modal(this, "Rename session", et,
            Ui.Btn("Cancel") { d -> d.dismiss() },
            Ui.Btn("Save", primary = true) { d ->
                val n = et.text.toString().trim()
                if (n.isNotEmpty()) { Sessions.names[s] = n.take(24); refreshTabs() }
                d.dismiss()
            }).show()
    }

    private fun copyScreen(s: TerminalSession) {
        val txt = try { s.emulator?.screen?.transcriptText ?: "" } catch (_: Throwable) { "" }
        if (txt.isBlank()) { Toast.makeText(this, "Nothing to copy", Toast.LENGTH_SHORT).show(); return }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("terminal", txt.trimEnd()))
        Toast.makeText(this, "Screen text copied", Toast.LENGTH_SHORT).show()
    }

    private fun buildPanel(): View {
        panelBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(dp(28), dp(24), dp(28), dp(24))
        }
        panel = ScrollView(this).apply {
            setBackgroundColor(Ui.TERM_BG); isFillViewport = true; isClickable = true
            isVerticalScrollBarEnabled = false
            addView(panelBox, ViewGroup.LayoutParams(-1, -2))
        }
        val logo = TextView(this).apply {
            text = "›_"; textSize = 34f; setTextColor(android.graphics.Color.WHITE); gravity = Gravity.CENTER
            setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
            background = Ui.round(Ui.ACCENT, 26, this@MainActivity)
        }
        panelBox.addView(logo, LinearLayout.LayoutParams(dp(80), dp(80)))
        panelTitle = Ui.text(this, "", 22f, Ui.TEXT, true).apply { gravity = Gravity.CENTER }
        panelBox.addView(panelTitle, Ui.lp(top = 20, c = this))
        panelText = Ui.text(this, "", 14f, Ui.DIM).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.2f) }
        panelBox.addView(panelText, Ui.lp(top = 8, c = this))
        panelSteps = Ui.card(this).apply { visibility = View.GONE }
        panelBox.addView(panelSteps, Ui.lp(top = 18, c = this))
        panelBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; visibility = View.GONE
            progressDrawable.setColorFilter(Ui.ACCENT, android.graphics.PorterDuff.Mode.SRC_IN)
            indeterminateDrawable.setColorFilter(Ui.ACCENT, android.graphics.PorterDuff.Mode.SRC_IN)
        }
        panelBox.addView(panelBar, Ui.lp(top = 18, c = this))
        panelBtns = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panelBox.addView(panelBtns, Ui.lp(top = 24, c = this))
        return panel
    }

    private fun showPanel(
        title: String, text: String,
        primary: Pair<String, () -> Unit>?, secondary: Pair<String, () -> Unit>? = null,
        steps: List<Pair<Boolean, String>>? = null, tertiary: Pair<String, () -> Unit>? = null
    ) {
        panel.visibility = View.VISIBLE
        terminal.keepScreenOn = false   // no live terminal behind this panel, so let the screen sleep
        panelTitle.text = title; panelText.text = text
        panelBar.visibility = View.GONE
        panelSteps.removeAllViews()
        if (steps != null) {
            panelSteps.visibility = View.VISIBLE
            steps.forEachIndexed { i, (done, label) ->
                val row = Ui.text(this, (if (done) "✓   " else "○   ") + label, 14f, if (done) Ui.OK else Ui.DIM)
                panelSteps.addView(row, Ui.lp(top = if (i == 0) 0 else 10, c = this))
            }
        } else panelSteps.visibility = View.GONE
        panelBtns.removeAllViews()
        primary?.let { (l, f) -> panelBtns.addView(Ui.primary(this, l, f), Ui.lp()) }
        secondary?.let { (l, f) -> panelBtns.addView(Ui.ghost(this, l, f), Ui.lp(top = 10, c = this)) }
        tertiary?.let { (l, f) -> panelBtns.addView(Ui.ghost(this, l, f), Ui.lp(top = 10, c = this)) }
    }

    // ---------- flow ----------
    private fun route() {
        refreshTabs()
        when {
            !Linux.extracted(this) -> showSetup()
            !Linux.ready(this) -> startBootstrap()
            Sessions.list.isEmpty() -> showIdle()
            else -> attach(Sessions.list.last())
        }
    }

    private fun openSettings() = startActivity(Intent(this, SettingsActivity::class.java))

    private fun showSetup() {
        val sel = Linux.selectedDistro(this)
        showPanel(
            "Claude Code, on your phone",
            "A small Linux system and Claude Code, running inside this app.\nNo Anthropic account or login required.",
            "Install  (a few hundred MB)" to { runInstall() },
            "Settings" to { openSettings() },
            steps = listOf(
                Config.configured(this) to "Add your API endpoint",
                false to "Install Linux + Claude Code",
                false to "Start coding"
            )
        )
        // Which Linux to install.
        panelText.text = panelText.text.toString() + "\n\n" + Linux.DISTROS.first { it.id == sel }.info
        // 10 systems: wrap onto as many lines as the screen needs, chips never get squeezed.
        val wrap = FlowLayout(this).apply { hGap = dp(8); vGap = dp(8) }
        for (d in Linux.DISTROS) wrap.addView(
            Ui.chip(this, d.label, selected = d.id == sel) { Config.put(this, "distro", d.id); showSetup() }
        )
        panelBtns.addView(wrap, 0, Ui.lp(c = this).apply { bottomMargin = dp(10) })
    }

    private fun showIdle() {
        val n = Mcp.enabledCount(this)
        val extra = if (n > 0) "\n$n MCP server${if (n == 1) "" else "s"} enabled." else ""
        showPanel(
            "No open sessions", "Start a new Claude Code session, or open a plain Linux shell.$extra",
            "Open Claude Code" to { newClaude() },
            "Continue last conversation" to { newClaude(continueLast = true) },
            tertiary = "MCP servers" to { openMcp() }
        )
    }

    private fun runInstall() {
        showPanel("Installing…", "Downloading ${Linux.DISTROS.first { it.id == Linux.selectedDistro(this) }.label}", null)
        panelBar.visibility = View.VISIBLE
        thread {
            try {
                Linux.install(this) { msg, pct ->
                    runOnUiThread {
                        panelText.text = msg
                        panelBar.isIndeterminate = pct < 0
                        if (pct >= 0) panelBar.progress = pct
                    }
                }
                runOnUiThread { route() }
            } catch (e: Exception) {
                runOnUiThread { showPanel("Install failed", e.message ?: "Unknown error", "Retry" to { runInstall() }) }
            }
        }
    }

    private fun startBootstrap() {
        Sessions.setup?.let { Sessions.list.remove(it); it.finishIfRunning() }
        // A Setup tab left over from a failed run is replaced by the new one.
        Sessions.list.removeAll { Sessions.names[it] == "Setup" && !it.isRunning }
        newSession("Setup", listOf("/bin/sh", "/root/bootstrap.sh"), isSetup = true)
    }

    private fun newClaude(continueLast: Boolean = false, resumeId: String? = null) {
        if (!Config.configured(this)) {
            showPanel("Add your API first",
                "Enter your endpoint URL (and key, if it needs one) so Claude Code can connect. No login needed.",
                "Open settings" to { openSettings() },
                steps = listOf(false to "Add your API endpoint", true to "Linux + Claude Code installed", false to "Start coding"))
            return
        }
        if (Config.promptOn(this) && Config.getBool(this, "prompt_ask", true)) {
            askPrompt { text -> startClaude(continueLast, resumeId, text) }
        } else startClaude(continueLast, resumeId, if (Config.promptOn(this)) Config.promptText(this) else null)
    }

    /**
     * Per-session prompt: the text can be edited here and is used for this session only.
     * The prompt saved in Settings is never changed. Callback gets the text to use, or null for "no prompt".
     */
    private fun askPrompt(done: (String?) -> Unit) {
        val saved = Config.promptText(this)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(Ui.text(this, "Edit the prompt for this session only. Your saved prompt in Settings stays unchanged.", 14f, Ui.DIM).apply { setLineSpacing(0f, 1.15f) })
        val field = Ui.input(this, saved, "Prompt for this session", multiline = true).apply { minLines = 6; maxLines = 14 }
        box.addView(field, Ui.lp(top = 12, c = this))
        box.addView(Ui.text(this, "Reset puts back your saved prompt. Edit the saved one in Settings → AI prompt.", 11.5f, Ui.DIM), Ui.lp(top = 10, c = this))
        Ui.modal(this, "Session prompt", box,
            Ui.Btn("Reset") { _ -> field.setText(saved); field.setSelection(field.text.length) },
            Ui.Btn("No prompt") { d -> d.dismiss(); done(null) },
            Ui.Btn("Use", primary = true) { d -> d.dismiss(); done(field.text.toString().trim().ifEmpty { null }) }
        ).show()
    }

    /** Runs the start-up checks in a visible shell tab. When it finishes cleanly the chat window opens. */
    private fun runStartup(open: () -> Unit, newTab: Boolean = false) {
        Sessions.afterStartup = open
        Sessions.startup?.let { attach(it); return }
        val dir = Config.workDir(this)
        if (newTab) {
            // Linux and Claude Code are already set up; just boot this tab's Claude Code and wait for it (max 40 s).
            val quick = "cd '$dir' 2>/dev/null; mkdir -p /root/inbox /root/outbox; " +
                "echo; echo '  ✦  Claude Code · new tab'; echo; " +
                "echo '  ✓ Folder: $dir'; " +
                "echo '  ▸ Starting Claude Code…'; i=0; while [ ! -f /root/.cc-warm ] && [ \$i -lt 80 ]; do sleep 0.5; i=\$((i+1)); done; " +
                "echo '  ✓ Ready · opening the tab…'; sleep 0.5"
            newSession("New tab", listOf("/bin/bash", "-lc", quick))
            Sessions.startup = Sessions.current
            return
        }
        val script = "cd '$dir' 2>/dev/null; mkdir -p /root/inbox /root/outbox; " +
            "echo; echo '  ✦  Claude Code · starting up'; echo; " +
            "echo '  ▸ Checking Claude Code…'; " +
            "bash /root/cc-ensure.sh || { echo; echo '  ✗ Start-up failed. Read the messages above, then ⋮ > Re-run setup.'; exit 1; }; " +
            "echo '  ✓ Claude Code installed'; echo '  ✓ Folder: $dir'; " +
            // The chat process boots in parallel (ChatSession.warmUp); wait here (max 40 s) until it is ready, so the chat opens ready to talk.
            "echo '  ▸ Starting Claude Code…'; i=0; while [ ! -f /root/.cc-warm ] && [ \$i -lt 80 ]; do sleep 0.5; i=\$((i+1)); done; " +
            "echo '  ✓ Ready · opening the chat…'; sleep 0.5"
        newSession("Starting Claude Code", listOf("/bin/bash", "-lc", script))
        Sessions.startup = Sessions.current
    }

    private fun openChatIfReady() {
        if (!Sessions.startupReady) return
        Sessions.startupReady = false
        val go = Sessions.afterStartup; Sessions.afterStartup = null
        go?.invoke()
    }

    private fun startClaude(continueLast: Boolean, resumeId: String?, sessionPrompt: String?) {
        Config.seedClaudeJson(this)
        val dir = Config.workDir(this)
        val rid = resumeId?.takeIf { Regex("[A-Za-z0-9-]{8,64}").matches(it) }
        // Chat screen by default; the terminal is used when asked for (Pending.terminal) or switched off in the menu.
        val wantTerminal = Pending.terminal
        Pending.terminal = false
        if (!wantTerminal && Config.getBool(this, "chat_ui", true)) {
            val mode = if (rid != null) "resume" else if (continueLast) "continue" else "new"
            val open = {
                startActivity(Intent(this, ChatActivity::class.java)
                    .putExtra("mode", mode)
                    .putExtra("resume", rid).putExtra("prompt", sessionPrompt))
                Unit
            }
            // First start after opening the app: boot Claude Code in the shell (you see it working), then the chat opens.
            if (Sessions.startupDone || !Linux.ready(this)) open() else {
                if (Sessions.startup == null) ChatSession.clearWarm(this)
                runStartup(open)
                ChatSession.warmUp(this, mode, rid, sessionPrompt)   // boot the real Claude Code process now, while the shell is showing
            }
            return
        }
        val flag = when { rid != null -> " --resume $rid"; continueLast -> " --continue"; else -> "" }
        val none = Config.sysNone(this)
        val usePrompt = !sessionPrompt.isNullOrBlank() && Config.writePromptFile(this, sessionPrompt)
        val useSys = !none && Config.sysOn(this) && Config.writeSystemFile(this)
        // A single space replaces Claude Code's whole built-in system prompt with nothing (an empty string is treated as "not set").
        val sflag = if (none) " --system-prompt \" \"" else if (useSys) " --system-prompt \"\$(cat /root/.cc-system.txt)\"" else ""
        // Tell Claude about attachments (/root/inbox) and about cc-send. Skipped in "no system prompt" mode.
        val useHint = !none && writeFilesHint()
        val appendFiles = listOfNotNull(if (useHint) "/root/.cc-files.txt" else null, if (usePrompt) "/root/.cc-prompt.txt" else null)
        val pflag = sflag + if (appendFiles.isNotEmpty()) " --append-system-prompt \"\$(cat ${appendFiles.joinToString(" ")})\"" else ""
        // Token-saving proxy (Settings → Token-saving proxy). If it fails to start the session uses the direct API.
        val proxyPort = if (ProxyMgr.on(this) && ProxyMgr.install(this)) ProxyMgr.freePort() else null
        // OpenAI-format endpoints: translate Claude Code's requests (runs first, so the token proxy sits on top of it).
        val bridgePort = if (ProxyMgr.bridgeOn(this) && ProxyMgr.installBridge(this)) ProxyMgr.freePort() else null
        val bridgeCmd = bridgePort?.let { ProxyMgr.bridgePrefix(this, it) } ?: ""
        val proxyCmd = bridgeCmd + (proxyPort?.let { ProxyMgr.shellPrefix(this, it) } ?: "")
        val name = when { rid != null -> "Claude (chat)"; continueLast -> "Claude (resumed)"; else -> "Claude Code" } + (if (none) " ∅" else "") + (if (useSys) " ⚙" else "") + (if (usePrompt) " ✦" else "") + (if (proxyPort != null) " ◈" else "") + (if (bridgePort != null) " ⇆" else "")
        newSession(
            name,
            listOf("/bin/bash", "-lc",
                "mkdir -p '$dir'; cd '$dir' 2>/dev/null; mkdir -p /tmp/cc-msg /root/inbox /root/outbox && chmod 700 /tmp/cc-msg; bash /root/cc-ensure.sh; " + proxyCmd +
                "claude$flag$pflag --messaging-socket-path /tmp/cc-msg/\$\$.sock; " +
                "echo; echo '[claude exited. Type claude to restart]'; exec bash -l"),
            proxyPort = proxyPort
        )
    }

    /** Runs the capture helper in Linux; the result is read by Settings → System prompt → Load Claude Code default. */
    private fun extractSystemPrompt() {
        if (!Linux.ready(this)) { toastNotReady(); return }
        if (!Config.writeExtractScripts(this)) { Toast.makeText(this, "Could not write the helper script", Toast.LENGTH_LONG).show(); return }
        newSession("Extract prompt", listOf("/bin/bash", "-lc",
            "bash /root/.cc-extract.sh; echo; read -r -p 'Press Enter to close ' _"))
    }

    /**
     * Claude Code 2.1.248+ refuses its background-session daemon on Android (empty /proc/self/uid_map).
     * 2.1.247 is the last version without that check, so this installs it over the current one.
     */
    private fun fixBackgroundSessions() {
        if (!Linux.ready(this)) { toastNotReady(); return }
        val script = try { assets.open("cc-update.sh").bufferedReader().use { it.readText() } } catch (_: Exception) { null }
        if (script == null) { Toast.makeText(this, "Update script missing", Toast.LENGTH_LONG).show(); return }
        newSession("Fix background", listOf("/bin/bash", "-lc", "CC_TARGET=2.1.247; " + script))
    }

    /** Shows the installed and latest Claude Code versions and lets the user update, or pick the version that keeps background sessions working. */
    private fun checkForUpdates() {
        if (!Linux.ready(this)) { toastNotReady(); return }
        val script = try { assets.open("cc-update.sh").bufferedReader().use { it.readText() } } catch (_: Exception) { null }
        if (script == null) { Toast.makeText(this, "Update script missing", Toast.LENGTH_LONG).show(); return }
        newSession("Update", listOf("/bin/bash", "-lc", script))
    }

    private fun newShell() = newSession("Shell", listOf("/bin/bash", "-l"))

    private fun newSession(title: String, guest: List<String>, isSetup: Boolean = false, proxyPort: Int? = null) {
        Linux.prepare(this, isSetup)
        val argv = Linux.argv(this, guest)
        val s = TerminalSession(Linux.prootPath(this), filesDir.absolutePath, argv, Linux.env(this, isSetup), 4000, SessionClient)
        Sessions.list.add(s); Sessions.names[s] = title
        if (proxyPort != null) ProxyMgr.ports[s] = proxyPort
        if (isSetup) Sessions.setup = s
        attach(s)
        // Android refuses this from the background on some versions; the session still runs, it is just easier for the system to stop.
        try { startForegroundService(Intent(this, KeepAliveService::class.java)) } catch (_: Exception) {}
    }

    private fun attach(s: TerminalSession) {
        Sessions.current = s
        panel.visibility = View.GONE
        terminal.keepScreenOn = true
        terminal.attachSession(s)
        terminal.onScreenUpdated()
        terminal.requestFocus()
        refreshTabs()
    }

    private fun handleFinished(s: TerminalSession) {
        if (s === Sessions.startup) {
            Sessions.startup = null
            ProxyMgr.ports.remove(s); Sessions.names.remove(s)
            if (s.exitStatus == 0) {
                Sessions.list.remove(s)
                if (Sessions.current === s) Sessions.current = null
                Sessions.startupDone = true; Sessions.startupReady = true
                val next = Sessions.list.lastOrNull()
                if (next != null) attach(next) else { refreshTabs(); route() }
                if (resumed) openChatIfReady()   // otherwise it opens as soon as the app is back on screen
            } else {
                Sessions.afterStartup = null
                Toast.makeText(this, "Start-up didn't finish. Read the log, then ⋮ > Re-run setup.", Toast.LENGTH_LONG).show()
                refreshTabs()
            }
            return
        }
        ProxyMgr.ports.remove(s)
        if (s !== Sessions.setup) Sessions.names.remove(s)
        if (s === Sessions.setup) {
            Sessions.setup = null
            if (Linux.ready(this)) {
                Sessions.list.remove(s)
                Toast.makeText(this, "Setup complete", Toast.LENGTH_SHORT).show()
                Sessions.current = null
                newClaude()
            } else {
                Toast.makeText(this, "Setup didn't finish. Read the log, then ⋮ > Re-run setup.", Toast.LENGTH_LONG).show()
            }
            refreshTabs()
            return
        }
        Sessions.list.remove(s)
        if (Sessions.current === s) Sessions.current = null
        val next = Sessions.list.lastOrNull()
        if (next != null) attach(next)
        else { stopService(Intent(this, KeepAliveService::class.java)); route() }
    }

    // ---------- menus ----------
    private fun newMenu() {
        Ui.sheet(this, "New session") { box, close ->
            fun row(g: String, t: String, sub: String, act: () -> Unit) =
                box.addView(Ui.navRow(this, g, t, sub) { close(); if (!Linux.ready(this)) toastNotReady() else act() }, Ui.lp())
            val n = Mcp.enabledCount(this)
            row("›_", "New Claude Code session", if (n > 0) "$n MCP server${if (n == 1) "" else "s"} enabled" else "Starts in ${Config.workDir(this)}") { newClaude() }
            row("↺", "Continue last conversation", "Runs claude --continue") { newClaude(continueLast = true) }
            row("⇅", "Saved chats", "Continue, export or import a chat") { openChats() }
            row("$", "New Linux shell", "A plain bash prompt") { newShell() }
        }.show()
    }

    private fun mainMenu() {
        Ui.sheet(this, "Menu") { box, close ->
            fun row(g: String, t: String, sub: String = "", danger: Boolean = false, act: () -> Unit) =
                box.addView(Ui.navRow(this, g, t, sub, danger) { close(); act() }, Ui.lp())
            fun group(t: String) = box.addView(Ui.groupLabel(this, t), Ui.lp(top = 10, c = this).apply { bottomMargin = dp(2) })

            group("Claude")
            if (ChatSession.hasChat) row("◧", "Open chat", "Return to your conversation with Claude") { startActivity(Intent(this, ChatActivity::class.java)) }
            row("⌨", if (Config.getBool(this, "chat_ui", true)) "Use terminal for Claude Code" else "Use chat screen for Claude Code",
                if (Config.getBool(this, "chat_ui", true)) "Currently: chat screen" else "Currently: terminal") {
                Config.putBool(this, "chat_ui", !Config.getBool(this, "chat_ui", true))
                Toast.makeText(this, if (Config.getBool(this, "chat_ui", true)) "Claude Code will open in the chat screen" else "Claude Code will open in the terminal", Toast.LENGTH_SHORT).show()
            }
            row("▣", "Workspace", "Browse and edit Linux and phone files, projects") { openWorkspace() }
            row("⌘", "Command palette", "Slash commands, snippets, recent messages") { palette() }
            row("⇅", "Chats", "Export / import to continue later") { openChats() }
            row("⚡", "MCP servers", "${Mcp.enabledCount(this)} enabled") { openMcp() }
            row("⚙", "Settings", "Endpoint, models, permissions, network") { openSettings() }
            row("▣", "Projects", "Clone, import a ZIP, Git, start Claude in a project") { openScreen(ProjectsActivity::class.java) }
            row("✦", "Skills", "Import, read and remove Claude Code skills") { openScreen(SkillsActivity::class.java) }
            row("▦", "Developer tools", "Android, Flutter, Rust, ADB, SSH server, mirrors") { openDevTools() }
            row("◐", "Linux systems and folders", "Switch distro, install another, bind folders") { startActivity(Intent(this, DistroActivity::class.java)) }
            row("⤒", "Backup and profiles", "Back up or restore settings, chats, model profiles") { startActivity(Intent(this, BackupActivity::class.java)) }
            row("◈", "Token-saving proxy", if (ProxyMgr.on(this)) "On · tap to see what it saved" else "Off · turn on in Settings") { ProxyMgr.showStats(this) }
            row("≡", "Extract Claude Code's system prompt", "Saves the real default prompt so you can edit it") { extractSystemPrompt() }
            row("⟳", "Check for updates", "Compare your Claude Code version with the latest") { checkForUpdates() }
            row("⤓", "Fix background sessions", "Installs Claude Code 2.1.247 (newer versions break them on Android)") { fixBackgroundSessions() }

            group("Terminal")
            row("＋", "Attach files for Claude", "Images, videos, ZIPs, any file. Also: Share → Claude from other apps") { pickAttachments() }
            row("↓", "Outbox", "Files Claude sent to your phone") { openOutbox() }
            row("⇄", "Transfer files", "Phone ⇄ Linux") { openTransfer() }
            row("⧉", "Copy screen text") { Sessions.current?.let { s -> copyScreen(s) } }
            if (charBased) row("✎", "Type to terminal…", "Dictate or paste a longer text") { typeDialog() }
            val sz = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(10), dp(8), dp(10), dp(8)) }
            sz.addView(Ui.text(this, "Text size", 14.5f, Ui.TEXT), LinearLayout.LayoutParams(0, -2, 1f))
            sz.addView(Ui.chip(this, "A−") { changeFont(-1f) }, Ui.lp(-2, -2).apply { rightMargin = dp(8) })
            sz.addView(Ui.chip(this, "A+") { changeFont(+1f) }, Ui.lp(-2, -2))
            box.addView(sz, Ui.lp())

            group("Session")
            row("✕", "Close this session", danger = true) { Sessions.current?.let { s -> closeSession(s) } }
            row("↻", "Re-run setup") { if (Linux.extracted(this)) startBootstrap() else toastNotReady() }
            row("⚠", "Reset / change Linux", "Deletes everything in Linux", danger = true) {
                Ui.confirm(this, "Delete the Linux system?",
                    "Everything under /root and every installed package is erased. You can then choose a Linux again. Other installed systems are kept.",
                    "Delete", danger = true) {
                    Sessions.list.toList().forEach { s -> s.finishIfRunning() }
                    Sessions.list.clear(); Sessions.current = null
                    thread { Linux.rootfs(this).deleteRecursively(); runOnUiThread { route() } }
                }
            }
        }.show()
    }

    private fun openMcp() = startActivity(Intent(this, McpActivity::class.java))

    private fun <T : android.app.Activity> openScreen(cls: Class<T>) {
        if (!Linux.extracted(this)) toastNotReady() else startActivity(Intent(this, cls))
    }

    private fun openDevTools() {
        if (!Linux.extracted(this)) toastNotReady() else startActivity(Intent(this, DevToolsActivity::class.java))
    }

    private fun openChats() {
        if (!Linux.extracted(this)) toastNotReady() else startActivity(Intent(this, ChatsActivity::class.java))
    }

    // ---------- command palette, snippets, history ----------
    private class Cmd(val cmd: String, val desc: String, val arg: Boolean = false)
    private val commands = listOf(
        Cmd("/mcp", "Manage MCP servers and see their status"),
        Cmd("/init", "Create a CLAUDE.md for this project"),
        Cmd("/clear", "Start a fresh conversation"),
        Cmd("/compact", "Summarise the chat to free up context"),
        Cmd("/model", "Switch model"),
        Cmd("/resume", "Pick up a past conversation"),
        Cmd("/context", "See what is filling the context window"),
        Cmd("/cost", "Token usage and cost"),
        Cmd("/status", "Version, model and tool status"),
        Cmd("/memory", "Edit CLAUDE.md memory files"),
        Cmd("/permissions", "View and change tool permissions"),
        Cmd("/review", "Review a pull request"),
        Cmd("/agents", "Manage subagents"),
        Cmd("/config", "Open Claude Code settings"),
        Cmd("/doctor", "Check the installation"),
        Cmd("/add-dir", "Add another working folder", arg = true),
        Cmd("/export", "Export the conversation"),
        Cmd("/rewind", "Go back to an earlier point"),
        Cmd("/help", "List every command")
    )

    private fun readList(key: String): MutableList<String> {
        val out = mutableListOf<String>()
        try { val a = JSONArray(Config.get(this, key, "[]")); for (i in 0 until a.length()) out += a.optString(i) } catch (_: Exception) {}
        return out
    }

    private fun writeList(key: String, l: List<String>) {
        val a = JSONArray(); l.forEach { a.put(it) }
        Config.put(this, key, a.toString())
    }

    private fun addHistory(t: String) {
        val h = readList("history")
        h.remove(t); h.add(0, t)
        writeList("history", h.take(30))
    }

    /** Put text in the message box (text mode) or type it straight into the terminal (raw mode). */
    private fun fillOrType(t: String) {
        if (charBased) {
            msgBox.setText(t); msgBox.setSelection(msgBox.text.length); msgBox.requestFocus()
            ime().showSoftInput(msgBox, InputMethodManager.SHOW_IMPLICIT)
        } else send(t)
    }

    private fun palette() {
        Ui.sheet(this, "Command palette") { box, close ->
            val search = Ui.input(this, "", "Search commands, snippets, history…")
            search.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            box.addView(search, Ui.lp())
            val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            box.addView(list, Ui.lp(top = 6, c = this))

            fun render(q: String) {
                list.removeAllViews()
                val query = q.trim().lowercase()
                fun hit(t: String) = query.isEmpty() || t.lowercase().contains(query)
                fun label(t: String) = list.addView(Ui.groupLabel(this, t), Ui.lp(top = 10, c = this).apply { bottomMargin = dp(2) })

                val cmds = commands.filter { hit(it.cmd) || hit(it.desc) }
                if (cmds.isNotEmpty()) label("Slash commands")
                for (cm in cmds) list.addView(Ui.navRow(this, "/", cm.cmd, cm.desc) {
                    close()
                    if (Sessions.current == null) { toastNotReady(); return@navRow }
                    if (cm.arg) fillOrType(cm.cmd + " ") else sendCommand(cm.cmd)
                }, Ui.lp())

                val snips = readList("snippets").filter { hit(it) }
                label("Snippets")
                if (snips.isEmpty()) list.addView(Ui.text(this, if (query.isEmpty()) "Save prompts you reuse. Long-press one to delete it." else "No matching snippets", 12.5f, Ui.DIM)
                    .apply { setPadding(dp(6), dp(4), 0, dp(4)) }, Ui.lp())
                for (sn in snips) list.addView(Ui.navRow(this, "✎", sn.lines().first().take(60), if (sn.length > 60 || sn.contains("\n")) "…" else "") {
                    close(); fillOrType(sn)
                }.apply {
                    setOnLongClickListener {
                        Ui.confirm(this@MainActivity, "Delete snippet?", sn.take(200), "Delete", danger = true) {
                            writeList("snippets", readList("snippets").filter { x -> x != sn }); render(search.text.toString())
                        }
                        true
                    }
                }, Ui.lp())
                list.addView(Ui.ghost(this, "＋  New snippet") { snippetDialog(msgBox.text.toString()) { render(search.text.toString()) } }, Ui.lp(top = 8, c = this))

                val hist = readList("history").filter { hit(it) }.take(8)
                if (hist.isNotEmpty()) label("Recent messages")
                for (h in hist) list.addView(Ui.navRow(this, "↺", h.take(60), if (h.length > 60) "…" else "") { close(); fillOrType(h) }, Ui.lp())
            }
            search.addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(e: Editable?) { render(e?.toString() ?: "") }
                override fun beforeTextChanged(x: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(x: CharSequence?, a: Int, b: Int, c: Int) {}
            })
            render("")
        }.show()
    }

    private fun snippetDialog(prefill: String, done: () -> Unit) {
        val et = Ui.input(this, prefill, "e.g. Review my last changes and list risks", multiline = true)
        et.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        Ui.modal(this, "New snippet", et,
            Ui.Btn("Cancel") { d -> d.dismiss() },
            Ui.Btn("Save", primary = true) { d ->
                val t = et.text.toString().trim()
                if (t.isNotEmpty()) {
                    val l = readList("snippets"); l.remove(t); l.add(0, t); writeList("snippets", l.take(50))
                    done()
                }
                d.dismiss()
            }).show()
    }

    private fun changeFont(delta: Float) {
        fontSp = (fontSp + delta).coerceIn(8f, 32f)
        terminal.setTextSize(px(fontSp))
        Config.put(this, "font_sp", fontSp.toString())
    }


    // ---------- files: phone -> Claude (attach / share) and Claude -> phone (Outbox) ----------
    private val REQ_ATTACH = 7101

    private fun writeFilesHint(): Boolean = Outbox.writeHint(this)

    private fun pickAttachments() {
        if (!Linux.extracted(this)) { toastNotReady(); return }
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        try { startActivityForResult(i, REQ_ATTACH) } catch (_: Exception) { Toast.makeText(this, "No file picker available on this phone", Toast.LENGTH_LONG).show() }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_ATTACH || resultCode != RESULT_OK || data == null) return
        val l = ArrayList<Uri>()
        data.clipData?.let { for (k in 0 until it.itemCount) l += it.getItemAt(k).uri }
        if (l.isEmpty()) data.data?.let { l += it }
        attachUris(l)
    }

    /** Files shared to this app from other apps (Share → Claude Code). */
    @Suppress("DEPRECATION")
    private fun handleShare(i: Intent?) {
        if (i == null) return
        val act = i.action
        if (act != Intent.ACTION_SEND && act != Intent.ACTION_SEND_MULTIPLE) return
        val uris = ArrayList<Uri>()
        try {
            if (act == Intent.ACTION_SEND) i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris += it }
            else i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris += it }
            i.clipData?.let { cd -> if (uris.isEmpty()) for (k in 0 until cd.itemCount) cd.getItemAt(k).uri?.let { uris += it } }
        } catch (_: Exception) {}
        val text = i.getStringExtra(Intent.EXTRA_TEXT)
        setIntent(Intent())   // handled: never process the same share twice (e.g. after the screen is recreated)
        if (Config.getBool(this, "chat_ui", true) && Linux.ready(this) && Config.configured(this)) {
            // Hand the files to the chat screen; the grant lets it read the shared content.
            val ci = Intent(this, ChatActivity::class.java).putExtra("share", true).putExtra("text", text)
            if (uris.isNotEmpty()) {
                ci.clipData = android.content.ClipData.newRawUri("shared", uris[0]).also { cd -> for (k in 1 until uris.size) cd.addItem(android.content.ClipData.Item(uris[k])) }
                ci.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(ci)
            return
        }
        if (!text.isNullOrBlank() && uris.isEmpty()) { addToMessage(text.trim()); return }
        if (uris.isNotEmpty()) attachUris(uris, text)
    }

    /** Copies the files into /root/inbox with a progress dialog, then puts their paths into the message box. */
    private fun attachUris(uris: List<Uri>, extraText: String? = null) {
        if (uris.isEmpty()) return
        if (!Linux.extracted(this)) { toastNotReady(); return }
        val cancel = java.util.concurrent.atomic.AtomicBoolean(false)
        val status = Ui.text(this, "Copying…", 14f, Ui.DIM)
        val dlg = Ui.modal(this, "Attaching ${uris.size} file(s)", status, Ui.Btn("Cancel") { d -> cancel.set(true); d.dismiss() })
        dlg.setCancelable(false)
        dlg.show()
        val job = Transfer.Job(this, false, Transfer.Conflict.BOTH, cancel) { st ->
            runOnUiThread { status.text = "${st.files} done · ${Transfer.fmt(st.bytes)}\n${st.current}" }
        }
        thread {
            val paths = try { Transfer.importAttachments(job, uris, Outbox.INBOX_GUEST_DIR) } catch (e: Throwable) { job.fail("attach", e); emptyList() }
            runOnUiThread {
                try { dlg.dismiss() } catch (_: Exception) {}
                if (paths.isNotEmpty()) {
                    addToMessage(paths.joinToString(" ") + (if (!extraText.isNullOrBlank()) " " + extraText.trim() else ""))
                    Toast.makeText(this, "Attached ${paths.size} file(s). Add your instruction and send.", Toast.LENGTH_SHORT).show()
                }
                if (job.st.failed > 0) Toast.makeText(this, "Failed: " + job.st.errors.firstOrNull(), Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Appends text to the message box, or types it straight into the terminal in raw-keys mode. */
    private fun addToMessage(t: String) {
        if (charBased) {
            val cur = msgBox.text.toString()
            msgBox.setText(if (cur.isBlank()) "$t " else cur.trimEnd() + " $t ")
            msgBox.setSelection(msgBox.text.length)
            msgBox.requestFocus()
        } else send("$t ")
    }

    private fun openOutbox() {
        if (!Linux.extracted(this)) toastNotReady() else startActivity(Intent(this, OutboxActivity::class.java))
    }

    /** Watches /root/outbox while this screen is open; the chip shows how many files Claude has sent. */
    private val outboxPoll = object : Runnable {
        override fun run() {
            if (::outboxChip.isInitialized) {
                val n = try { if (Linux.extracted(this@MainActivity)) Outbox.count(this@MainActivity) else 0 } catch (_: Exception) { 0 }
                if (n != outboxCount) {
                    val first = outboxCount < 0
                    if (!first && n > outboxCount) Toast.makeText(this@MainActivity, "Claude sent you ${n - outboxCount} file(s). Tap Outbox to open.", Toast.LENGTH_LONG).show()
                    outboxCount = n
                    outboxChip.text = if (n > 0) "↓ Outbox ($n)" else "↓ Outbox"
                    outboxChip.setTextColor(if (n > 0) android.graphics.Color.WHITE else Ui.TEXT)
                    outboxChip.background = Ui.ripple(Ui.round(if (n > 0) Ui.ACCENT else Ui.SURFACE2, 16, this@MainActivity, if (n > 0) null else Ui.BORDER))
                }
            }
            ui.postDelayed(this, 2000)
        }
    }

    private fun openTransfer() {
        if (!Linux.extracted(this)) toastNotReady() else startActivity(Intent(this, TransferActivity::class.java))
    }

    private fun toastNotReady() = Toast.makeText(this, "Finish setup first", Toast.LENGTH_SHORT).show()

    /** Fallback input box: works with any keyboard (autocorrect is fine here), then sends the text to the terminal. */
    private fun typeDialog() {
        val et = Ui.input(this, "", "Type or dictate here…", multiline = true)
        et.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        Ui.modal(this, "Type to terminal", et,
            Ui.Btn("Cancel") { d -> d.dismiss() },
            Ui.Btn("Send") { d -> send(et.text.toString()); d.dismiss() },
            Ui.Btn("Send + Enter", primary = true) { d -> send(et.text.toString().replace("\n", " ") + "\r"); d.dismiss() }
        ).show()
    }

    // ---------- message composer (text mode only) ----------
    private fun buildComposer(): LinearLayout {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.SURFACE) }

        // quick actions
        val quick = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(8), dp(8), dp(8), 0) }
        fun q(label: String, mono: Boolean = true, act: () -> Unit) =
            quick.addView(Ui.chip(this, label, mono = mono, onClick = act), Ui.lp(-2, -2).apply { rightMargin = dp(6) })
        quick.addView(Ui.chip(this, "⌘ Commands", selected = true) { palette() }, Ui.lp(-2, -2).apply { rightMargin = dp(6) })
        quickRow = quick
        outboxChip = Ui.chip(this, "↓ Outbox") { openOutbox() }
        quick.addView(outboxChip, Ui.lp(-2, -2).apply { rightMargin = dp(6) })
        q("⏎ Enter", false) { send("\r") }
        q("Esc", false) { send("\u001b") }
        q("⇧Tab", false) { send("\u001b[Z") }
        q("^L", false) { send("\u000c") }
        for (cmd in listOf("/mcp", "/clear", "/compact", "/model", "/resume", "/cost")) q(cmd) { sendCommand(cmd) }
        box.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(quick) }, Ui.lp())

        // input row
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM
            setPadding(dp(8), dp(8), dp(8), dp(4))
        }
        msgBox = Ui.input(this, "", "Message Claude…").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 5; minLines = 1
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), Ui.round(Ui.SURFACE2, 22, this@MainActivity, Ui.ACCENT))
                addState(intArrayOf(), Ui.round(Ui.SURFACE2, 22, this@MainActivity, Ui.BORDER))
            }
            setPadding(dp(16), dp(11), dp(16), dp(11))
        }
        msgBox.setText(Config.get(this, "draft"))
        msgBox.setSelection(msgBox.text.length)
        // Hardware keyboard: Enter sends, Shift+Enter keeps typing.
        msgBox.setOnKeyListener { _, code, ev ->
            if (code == KeyEvent.KEYCODE_ENTER && !ev.isShiftPressed) {
                if (ev.action == KeyEvent.ACTION_UP) submitMessage()
                true
            } else false
        }
        val attachBtn = TextView(this).apply {
            text = "+"; textSize = 24f; setTextColor(Ui.TEXT); gravity = Gravity.CENTER
            background = Ui.ripple(Ui.round(Ui.SURFACE2, 22, this@MainActivity, Ui.BORDER))
            contentDescription = "Attach images, videos, ZIPs or other files"
            setOnClickListener { Ui.tap(this); pickAttachments() }
        }
        row.addView(attachBtn, LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(8) })
        row.addView(msgBox, LinearLayout.LayoutParams(0, -2, 1f))
        sendBtn = TextView(this).apply {
            text = "↑"; textSize = 20f; setTextColor(android.graphics.Color.WHITE); gravity = Gravity.CENTER
            background = Ui.ripple(Ui.round(Ui.ACCENT, 22, this@MainActivity))
            alpha = if (msgBox.text.isNullOrBlank()) 0.4f else 1f
            contentDescription = "Send message"
            setOnClickListener { Ui.tap(this); submitMessage() }
        }
        row.addView(sendBtn, LinearLayout.LayoutParams(dp(44), dp(44)).apply { leftMargin = dp(8) })
        msgBox.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { sendBtn.alpha = if (s.isNullOrBlank()) 0.4f else 1f }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        row.visibility = View.GONE // "Message Claude…" box removed
        box.addView(row, Ui.lp())
        return box
    }

    private fun submitMessage() {
        val s = Sessions.current ?: return
        val t = msgBox.text.toString().replace("\n", " ").trim()
        if (t.isEmpty()) { s.write("\r"); return }
        msgBox.setText("")
        Config.put(this, "draft", "")
        addHistory(t)
        s.write(t)
        // Enter goes separately so the TUI treats it as "submit", not as part of a pasted block.
        ui.postDelayed({ Sessions.current?.write("\r") }, 120)
    }

    private fun sendCommand(cmd: String) {
        val s = Sessions.current ?: return
        s.write(cmd)
        ui.postDelayed({ Sessions.current?.write("\r") }, 120)
    }

    // ---------- extra keys ----------
    private fun send(s: String) { Sessions.current?.write(s) }

    private fun keyBg(armed: Boolean = false, danger: Boolean = false) = Ui.ripple(
        Ui.round(if (danger) Ui.KEY_DANGER else Ui.KEY_BG, 10, this,
            if (armed) Ui.TERM_ACCENT else if (danger) Ui.KEY_DANGER else Ui.KEY_BORDER))

    /** One key of the grid. Every key gets the same share of the row width. */
    private fun keyBtn(label: String, danger: Boolean = false, onClick: (Button) -> Unit): Button = Button(this).apply {
        text = label; isAllCaps = false; minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0; textSize = 13.5f
        setTextColor(if (danger) Ui.KEY_DANGER_TEXT else Ui.TEXT)
        setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
        background = keyBg(danger = danger); stateListAnimator = null
        setPadding(0, 0, 0, 0)
        isFocusable = false; isFocusableInTouchMode = false
        setOnClickListener { Ui.tap(this); onClick(this) }
    }

    /** Key that sends [alt] when held for a moment (Tab -> Shift+Tab, Home -> PageUp ...). */
    private fun keyWithLong(label: String, seq: String, alt: String): Button = keyBtn(label) { send(seq) }.apply {
        setOnLongClickListener { Ui.tap(this); send(alt); true }
    }

    /** Key that repeats while held (arrows). */
    private fun repeatKey(label: String, seq: String): Button = keyBtn(label) {}.apply {
        var job: Runnable? = null
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true; Ui.tap(v); send(seq)
                    val r = object : Runnable { override fun run() { send(seq); ui.postDelayed(this, 55) } }
                    job = r; ui.postDelayed(r, 350)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    job?.let { ui.removeCallbacks(it) }; job = null
                }
            }
            true
        }
    }

    private fun refreshMods() {
        ctrlBtn.background = keyBg(armed = ctrlOn); ctrlBtn.setTextColor(if (ctrlOn) Ui.TERM_ACCENT else Ui.TEXT)
        altBtn.background = keyBg(armed = altOn); altBtn.setTextColor(if (altOn) Ui.TERM_ACCENT else Ui.TEXT)
    }

    /**
     * Two rows of eight keys, same as WanXiang:
     *   ESC  TAB  /   -   ~   HOME  ▲  END
     *   CTRL ALT  |   ^C  ^D  ◀     ▼  ▶
     * Hold TAB for Shift+Tab, HOME for PageUp, END for PageDown. CTRL and ALT stay armed for the next key.
     */
    private fun buildKeyGrid(): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10), 0, dp(10), dp(10)) }
        fun row(vararg keys: View) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            keys.forEachIndexed { i, k -> addView(k, LinearLayout.LayoutParams(0, dp(46), 1f).apply { if (i > 0) leftMargin = dp(6) }) }
        }
        ctrlBtn = keyBtn("CTRL") { ctrlOn = !ctrlOn; refreshMods() }
        altBtn = keyBtn("ALT") { altOn = !altOn; refreshMods() }
        box.addView(row(
            keyBtn("ESC") { send("\u001b") },
            keyWithLong("TAB", "\t", "\u001b[Z"),
            keyBtn("/") { send("/") }, keyBtn("-") { send("-") }, keyBtn("~") { send("~") },
            keyWithLong("HOME", "\u001b[H", "\u001b[5~"),
            repeatKey("▲", "\u001b[A"),
            keyWithLong("END", "\u001b[F", "\u001b[6~")), Ui.lp())
        box.addView(row(
            ctrlBtn, altBtn,
            keyBtn("|") { send("|") },
            keyBtn("^C", danger = true) { send("\u0003") },
            keyBtn("^D") { send("\u0004") },
            repeatKey("◀", "\u001b[D"), repeatKey("▼", "\u001b[B"), repeatKey("▶", "\u001b[C")), Ui.lp(top = 6, c = this))
        refreshMods()
        return box
    }

    // ---------- TerminalView callbacks ----------
    inner class VC : TerminalViewClient {
        override fun onScale(scale: Float): Float {
            if (scale < 0.9f || scale > 1.1f) {
                fontSp = (fontSp * (if (scale > 1f) 1.1f else 0.9f)).coerceIn(8f, 32f)
                terminal.setTextSize(px(fontSp))
                Config.put(this@MainActivity, "font_sp", fontSp.toString())
                return 1.0f
            }
            return scale
        }
        override fun onSingleTapUp(e: MotionEvent?) {
            terminal.requestFocus()
            ime().showSoftInput(terminal, InputMethodManager.SHOW_IMPLICIT)
        }
        override fun shouldBackButtonBeMappedToEscape() = false
        override fun shouldEnforceCharBasedInput() = charBased
        override fun shouldUseCtrlSpaceWorkaround() = false
        override fun isTerminalViewSelected() = true
        override fun copyModeChanged(copyMode: Boolean) {}
        override fun onKeyDown(keyCode: Int, e: KeyEvent?, session: TerminalSession?) = false
        override fun onKeyUp(keyCode: Int, e: KeyEvent?) = false
        override fun onLongPress(event: MotionEvent?) = false
        override fun readControlKey() = ctrlOn
        override fun readAltKey() = altOn
        override fun readShiftKey() = shiftOn
        override fun readFnKey() = false
        override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession?): Boolean {
            if (ctrlOn || altOn || shiftOn) { ctrlOn = false; altOn = false; shiftOn = false; refreshMods() }
            return false
        }
        override fun onEmulatorSet() {}
        override fun logError(tag: String?, message: String?) {}
        override fun logWarn(tag: String?, message: String?) {}
        override fun logInfo(tag: String?, message: String?) {}
        override fun logDebug(tag: String?, message: String?) {}
        override fun logVerbose(tag: String?, message: String?) {}
        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {}
        override fun logStackTrace(tag: String?, e: Exception?) {}
    }
}
