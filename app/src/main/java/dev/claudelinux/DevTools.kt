package dev.claudelinux

import android.content.Context
import android.system.Os
import java.io.File

/**
 * Developer tooling ported from Taixu: Android / Flutter / Rust build scripts, JADX, NDK, wireless ADB,
 * logcat helpers and the built-in MCP servers. The files live in assets/cctools and are copied into the
 * guest at /opt/cc every time a session is prepared (cheap, idempotent).
 */
object DevTools {
    private fun chmod(f: File, mode: Int) { try { Os.chmod(f.path, mode) } catch (_: Exception) {} }

    private fun copyDir(c: Context, asset: String, dest: File) {
        val names = c.assets.list(asset) ?: return
        dest.mkdirs(); chmod(dest, 0x1ED)   // 755
        for (n in names) {
            val child = "$asset/$n"
            val sub = c.assets.list(child)
            if (sub != null && sub.isNotEmpty()) copyDir(c, child, File(dest, n))
            else {
                val f = File(dest, n)
                c.assets.open(child).use { i -> f.outputStream().use { o -> i.copyTo(o) } }
                chmod(f, 0x1ED)
            }
        }
    }

    /** Copy the bundled scripts into [root]/opt/cc and put them on PATH. */
    fun installInto(c: Context, root: File) {
        try {
            val base = File(root, "opt/cc")
            for (d in listOf("bin", "scripts", "tools")) copyDir(c, "cctools/$d", File(base, d))
            File(base, "mcp").mkdirs(); File(base, "locks").mkdirs()
            // Bundled Claude Code skills (play-test workflow). Written to the user skills folder; own files only.
            copyDir(c, "cctools/skills", File(root, "root/.claude/skills"))
            val pd = File(root, "etc/profile.d").apply { mkdirs() }
            File(pd, "cc-tools.sh").writeText(
                "# Added by the app: Android / Flutter / MCP helper tools\n" +
                "case \":\$PATH:\" in *:/opt/cc/bin:*) ;; *) export PATH=\"\$PATH:/opt/cc/bin\" ;; esac\n" +
                "export CCX_TOOL_DIR=/opt/cc/tools\n")
        } catch (_: Exception) { /* tools are optional; never block a session */ }
    }

    class Tool(val id: String, val glyph: String, val title: String, val sub: String, val needsInternet: Boolean = true, val command: (String) -> String)

    /** Packages needed before the Android / JVM scripts, per package manager. Also links the JDK to the path the scripts look for. */
    private fun jdkPrep(pm: String): String {
        val install = when (pm) {
            "apt" -> "apt-get update -y && apt-get install -y --no-install-recommends openjdk-17-jdk-headless unzip zip xz-utils tar curl ca-certificates util-linux || apt-get install -y --no-install-recommends default-jdk-headless unzip zip xz-utils tar curl ca-certificates util-linux"
            "apk" -> "apk add --no-cache openjdk17-jdk unzip zip xz tar curl ca-certificates util-linux gcompat libstdc++"
            "pacman" -> "pacman -S --noconfirm --needed jdk17-openjdk unzip zip xz tar curl ca-certificates util-linux"
            "dnf" -> "dnf install -y java-17-openjdk-devel unzip zip xz tar curl ca-certificates util-linux"
            "zypper" -> "zypper --non-interactive install java-17-openjdk-devel unzip zip xz tar curl ca-certificates util-linux"
            else -> "true"
        }
        return "$install && { [ -e /usr/lib/jvm/java-17-openjdk-arm64 ] || { d=\$(ls -d /usr/lib/jvm/*17* 2>/dev/null | head -n 1); [ -n \"\$d\" ] && ln -sfn \"\$d\" /usr/lib/jvm/java-17-openjdk-arm64; }; }"
    }

    private fun adbPrep(pm: String) = when (pm) {
        "apt" -> "apt-get update -y && apt-get install -y --no-install-recommends adb"
        "apk" -> "apk add --no-cache android-tools"
        "pacman" -> "pacman -S --noconfirm --needed android-tools"
        "dnf" -> "dnf install -y android-tools"
        "zypper" -> "zypper --non-interactive install android-tools"
        else -> "true"
    }

    private fun pyPrep(pm: String) = when (pm) {
        "apt" -> "apt-get install -y --no-install-recommends python3"
        "apk" -> "apk add --no-cache python3"
        "pacman" -> "pacman -S --noconfirm --needed python"
        "dnf" -> "dnf install -y python3"
        "zypper" -> "zypper --non-interactive install python3"
        else -> "true"
    }

    /** Optional Pillow for sharper screenshot resizing. The emulator tools also work without it. */
    private fun pilPrep(pm: String) = when (pm) {
        "apt" -> "apt-get install -y --no-install-recommends python3-pil"
        "apk" -> "apk add --no-cache py3-pillow"
        "pacman" -> "pacman -S --noconfirm --needed python-pillow"
        "dnf" -> "dnf install -y python3-pillow"
        "zypper" -> "zypper --non-interactive install python3-Pillow"
        else -> "true"
    }

    private fun sshPrep(pm: String) = when (pm) {
        "apt" -> "apt-get update -y && apt-get install -y --no-install-recommends openssh-server"
        "apk" -> "apk add --no-cache openssh-server openssh-sftp-server"
        "pacman" -> "pacman -S --noconfirm --needed openssh"
        "dnf" -> "dnf install -y openssh-server"
        "zypper" -> "zypper --non-interactive install openssh-server"
        else -> "true"
    }

    /** This phone's IPv4 addresses on Wi-Fi / Ethernet, so the SSH tool can print a ready-to-use command. */
    fun hostIps(): String = try {
        val out = ArrayList<String>()
        val en = java.net.NetworkInterface.getNetworkInterfaces()
        while (en != null && en.hasMoreElements()) {
            val ni = en.nextElement()
            if (!ni.isUp || ni.isLoopback) continue
            val n = ni.name ?: ""
            if (n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("dummy")) continue   // mobile data: not reachable from a computer
            for (a in ni.inetAddresses) if (a is java.net.Inet4Address && !a.isLoopbackAddress) a.hostAddress?.let { out += it }
        }
        out.joinToString(" ")
    } catch (_: Exception) { "" }

    val TOOLS: List<Tool> = listOf(
        Tool("android", "▦", "Android build toolchain", "JDK 17, Gradle, Android SDK, ARM64 build tools. Use cc-build for Gradle projects") { pm ->
            "(${jdkPrep(pm)}) && sh /opt/cc/scripts/setup_android_core.sh" },
        Tool("ndk", "⚙", "Android NDK (ARM64)", "Native C/C++ builds for Android. Needs the Android toolchain first") { _ ->
            "sh /opt/cc/scripts/setup_termux_ndk.sh" },
        Tool("flutter", "◇", "Flutter SDK", "ARM64 Flutter for flutter build apk. Needs the Android toolchain first") { pm ->
            "(${jdkPrep(pm)}) && sh /opt/cc/scripts/setup_flutter.sh" },
        Tool("jadx", "⌕", "JADX (APK decompiler)", "Reverse-engineer APKs. Used by the APK audit MCP server") { pm ->
            "(${jdkPrep(pm)}) && sh /opt/cc/scripts/setup_jadx.sh" },
        Tool("rust", "⛭", "Rust toolchain", "Rust for ARM64 plus the Android target for JNI libraries") { _ ->
            "sh /opt/cc/scripts/setup_rust.sh" },
        Tool("pnpm", "▤", "pnpm and yarn", "Extra Node package managers") { _ ->
            "sh /opt/cc/scripts/setup_pnpm.sh" },
        Tool("adb", "⇌", "Wireless ADB", "Pair and connect to this phone's Wireless debugging, then adb / logcat work") { pm ->
            "(${adbPrep(pm)}) ; cc-adb-setup" },
        Tool("emu", "▶", "Android emulator (AI play-test)", "Let Claude play a game or app on an emulator or device, send screenshots and report bugs. Installs adb, asks how to reach the emulator") { pm ->
            "(${adbPrep(pm)}) ; (${pyPrep(pm)}) ; (${pilPrep(pm)}) ; cc-emu setup" },
        Tool("ssh", "⇢", "SSH server", "Open this Linux from a computer on your Wi-Fi: shell, claude, scp / sftp. Port 8022") { pm ->
            "(${sshPrep(pm)}) && export CC_HOST_IPS=\"${hostIps()}\" && cc-sshd setup" },
        Tool("mirror", "⇲", "Fastest package mirrors", "Switches apt / apk, npm and pip to the quickest reachable mirror. Helps where default servers are slow or blocked. Undo: cc-mirror reset") { _ ->
            "cc-mirror auto" },
        Tool("doctor", "✚", "Health check", "Shows distro, Node, Claude Code, Python, Java, adb, disk and network", needsInternet = false) { _ ->
            "cc-doctor" }
    )

    fun commandFor(c: Context, t: Tool): String =
        "export PATH=\"/opt/cc/bin:\$PATH\"; ${t.command(Distros.spec(Linux.installedDistro(c)).pm)}; " +
        "echo; echo \"[\${?}] finished\"; read -r -p 'Press Enter to close ' _"
}
