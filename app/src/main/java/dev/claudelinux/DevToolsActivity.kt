package dev.claudelinux

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast

/**
 * Developer tools ported from Taixu: Android / Flutter / Rust toolchains, JADX, NDK, wireless ADB,
 * logcat helpers, a health check and the built-in MCP servers. Each action opens a terminal tab.
 */
class DevToolsActivity : Activity() {
    private fun dp(v: Int) = Ui.dp(this, v)

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG) }
        root.addView(Ui.header(this, "Developer tools", "Android, Flutter, Rust, ADB, logcat, MCP") { finish() }.first, Ui.lp())
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(6), dp(16), dp(28)) }
        root.addView(ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(box) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        val pm = Distros.spec(Linux.installedDistro(this)).pm
        box.addView(Ui.text(this, "Each tool installs inside your Linux and runs in a new terminal tab, so you can watch it. Claude Code can then use it from any session.", 13f, Ui.DIM), Ui.lp(top = 6, c = this))
        if (pm == "apk") box.addView(Ui.text(this, "You are on Alpine (musl). Android SDK tools are built for glibc, so Android, NDK and Flutter builds work best on Debian, Ubuntu or Fedora.", 12.5f, Ui.ERR), Ui.lp(top = 8, c = this))

        box.addView(Ui.groupLabel(this, "Install and run"), Ui.lp(top = 14, c = this))
        for (t in DevTools.TOOLS) {
            val installed = isInstalled(t.id)
            box.addView(Ui.navRow(this, t.glyph, t.title + if (installed) "  ✓" else "", t.sub) { run(t) }, Ui.lp())
        }

        box.addView(Ui.groupLabel(this, "Built-in MCP servers"), Ui.lp(top = 18, c = this))
        box.addView(Ui.navRow(this, "⚡", "SQLite, Git, CodeGraph, Web search, APK audit, Android emulator", "Add them from MCP servers > Presets") {
            startActivity(Intent(this, McpActivity::class.java))
        }, Ui.lp())

        box.addView(Ui.groupLabel(this, "Commands available in every shell"), Ui.lp(top = 18, c = this))
        val help = """
cc-build [task]        guarded Gradle / Flutter build (APK output)
cc-doctor              health check of this Linux
cc-adb-setup           pair and connect Wireless debugging
adb                    wrapper that finds the real adb
cc-emu [setup|host|connect|keyboard|touch|devices|shot|scan|bugs]   emulator for AI play-testing
logcat-tail <package>  follow an app's log
logcat-export <package> <file>   save an app's log
cc-sshd [setup|start|stop|status]   SSH server on port 8022
cc-mirror [auto|status|reset]       fastest apt/apk, npm and pip mirrors
        """.trim()
        box.addView(Ui.text(this, help, 12.5f, Ui.TEXT).apply { typeface = android.graphics.Typeface.MONOSPACE; setPadding(dp(6), dp(4), dp(6), dp(4)) }, Ui.lp(top = 4, c = this))
    }

    /** Best-effort marker check on the host side of the rootfs. */
    private fun isInstalled(id: String): Boolean {
        val r = Linux.rootfs(this)
        return when (id) {
            "android" -> java.io.File(r, "opt/android-sdk").isDirectory
            "ndk" -> java.io.File(r, "opt/cc/toolchains/android/ndk").exists()
            "flutter" -> java.io.File(r, "opt/flutter/bin").isDirectory
            "jadx" -> java.io.File(r, "opt/jadx").isDirectory
            "rust" -> java.io.File(r, "opt/cc/toolchains/rust").isDirectory
            "pnpm" -> java.io.File(r, "root/.local/bin/pnpm").exists()
            "emu" -> java.io.File(r, "root/.cc-emu.json").exists()
            "adb" -> java.io.File(r, "usr/bin/adb").exists() || java.io.File(r, "opt/android-sdk/platform-tools/adb").exists()
            "ssh" -> java.io.File(r, "usr/sbin/sshd").exists() || java.io.File(r, "usr/bin/sshd").exists()
            "mirror" -> java.io.File(r, "etc/apt/sources.list.d/cc-mirrors.list").exists() || java.io.File(r, "etc/apk/repositories.cc-backup").exists()
            else -> false
        }
    }

    private fun run(t: DevTools.Tool) {
        if (!Linux.ready(this)) { Toast.makeText(this, "Finish installing Linux and Claude Code first", Toast.LENGTH_LONG).show(); return }
        val msg = if (t.needsInternet) "Runs in a new terminal tab inside Linux. Needs internet and can download several hundred MB. Keep the app open until it finishes." else "Runs in a new terminal tab."
        Ui.confirm(this, t.title, msg, "Run") {
            Pending.shell = Pair(t.title, DevTools.commandFor(this, t))
            finish()
        }
    }
}
