package dev.claudelinux

import android.content.Context
import android.os.Build
import android.os.Environment
import android.system.Os
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/** Everything about the proot + Alpine guest: paths, install, launch command line. */
object Linux {
    private const val ALPINE_BASE = "https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/aarch64/"

    private const val DEBIAN_BASE = "https://raw.githubusercontent.com/debuerreotype/docker-debian-artifacts/dist-arm64v8/stable/slim/oci/blobs/"
    private val UBUNTU_BASES = listOf(
        "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/",
        "https://cdimage.ubuntu.com/ubuntu-base/releases/noble/release/"
    )

    class Distro(val id: String, val label: String, val info: String)
    val DISTROS: List<Distro> = Distros.ALL.map { Distro(it.id, it.label, it.info) }

    private const val ARCH_TARBALL = "http://os.archlinuxarm.org/os/ArchLinuxARM-aarch64-latest.tar.gz"

    /** What the user picked on the setup screen (used by the next install). */
    fun selectedDistro(c: Context): String =
        Config.get(c, "distro", "alpine").let { id -> if (DISTROS.any { it.id == id }) id else "alpine" }

    /** What is actually installed. Installs from before distros existed have no marker and are Alpine. */
    fun installedDistro(c: Context): String = distroOf(rootfs(c))

    fun distroOf(root: File): String =
        File(root, ".distro").takeIf { it.exists() }?.readText()?.trim()?.takeIf { Distros.known(it) } ?: "alpine"

    // ---------- several installed distros ----------
    // The active system always lives in files/rootfs. Others are parked in files/rootfs-<id> and swapped in by rename.
    private fun parked(c: Context, id: String) = File(c.filesDir, "rootfs-$id")

    class Installed(val id: String, val active: Boolean, val bytes: Long)

    private fun dirSize(f: File): Long = try {
        if (f.isFile) f.length() else f.listFiles()?.sumOf { if (java.nio.file.Files.isSymbolicLink(it.toPath())) 0L else dirSize(it) } ?: 0L
    } catch (_: Exception) { 0L }

    /** Active first, then parked systems. */
    fun installedAll(c: Context): List<Installed> {
        val out = mutableListOf<Installed>()
        if (extracted(c)) out += Installed(installedDistro(c), true, dirSize(rootfs(c)))
        for (d in Distros.ALL) {
            val p = parked(c, d.id)
            if (File(p, ".extracted").exists() && out.none { it.id == d.id && it.active }) out += Installed(d.id, false, dirSize(p))
        }
        return out
    }

    /** Make [id] the active system. Close every session first. Blocking (renames only, fast). */
    fun switchTo(c: Context, id: String) {
        if (extracted(c) && installedDistro(c) == id) return
        val target = parked(c, id)
        if (!File(target, ".extracted").exists()) throw IOException("$id is not installed")
        if (extracted(c) || rootfs(c).exists()) {
            val cur = installedDistro(c)
            val park = parked(c, cur)
            if (park.exists()) park.deleteRecursively()
            if (!rootfs(c).renameTo(park)) throw IOException("Could not park the current system")
        }
        if (!target.renameTo(rootfs(c))) throw IOException("Could not activate $id")
        Config.put(c, "distro", id)
    }

    /** Delete a parked (not active) system. */
    fun removeParked(c: Context, id: String) { parked(c, id).deleteRecursively() }

    // ---------- extra folder bindings (Settings > Folders) ----------
    class Mount(val host: String, val guest: String)

    fun mounts(c: Context): List<Mount> = try {
        val a = org.json.JSONArray(Config.get(c, "mounts", "[]"))
        (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { Mount(it.optString("host"), it.optString("guest")) } }
            .filter { it.host.startsWith("/") && it.guest.startsWith("/") }
    } catch (_: Exception) { emptyList() }

    fun saveMounts(c: Context, list: List<Mount>) {
        val a = org.json.JSONArray()
        list.forEach { a.put(org.json.JSONObject().put("host", it.host).put("guest", it.guest)) }
        Config.put(c, "mounts", a.toString())
    }

    fun rootfs(c: Context) = File(c.filesDir, "rootfs")
    private fun lib(c: Context, n: String) = File(c.applicationInfo.nativeLibraryDir, n)
    fun prootPath(c: Context): String = lib(c, "libproot.so").absolutePath
    fun extracted(c: Context) = File(rootfs(c), ".extracted").exists()
    fun ready(c: Context) = File(rootfs(c), "root/.bootstrapped").exists()

    /** Storage modes: "off" (default), "downloads" (only the Download folder), "all" (whole shared storage). */
    fun storageMode(c: Context) = Config.get(c, "storage", "off")

    /** Has the user granted Android's file access permission? */
    fun storageGranted(c: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else c.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /** The real folder to expose as /sdcard in the guest, or null when disabled / not permitted. */
    fun storageSource(c: Context): File? {
        if (!storageGranted(c)) return null
        @Suppress("DEPRECATION")
        val root = Environment.getExternalStorageDirectory()
        val f = when (storageMode(c)) {
            "all" -> root
            "downloads" -> File(root, "Download").apply { mkdirs() }
            else -> return null
        }
        return if (f.exists()) f else null
    }

    /** argv for proot (argv[0] included). `guest` is the command run inside the Alpine rootfs. */
    fun argv(c: Context, guest: List<String>): Array<String> {
        val fake = File(c.filesDir, "fakeproc")
        val l = mutableListOf(
            "proot", "--kill-on-exit", "--link2symlink", "-0",
            "-r", rootfs(c).absolutePath,
            "-b", "/dev", "-b", "/proc", "-b", "/sys"
        )
        // Android hides these from apps; Node/others read them.
        for (n in listOf("stat", "loadavg", "uptime", "version")) l += listOf("-b", "${File(fake, n).absolutePath}:/proc/$n")
        // Optional phone-storage access (Settings > Phone storage). Off by default.
        storageSource(c)?.let { l += listOf("-b", "${it.absolutePath}:/sdcard") }
        for (m in mounts(c)) if (File(m.host).exists()) l += listOf("-b", "${m.host}:${m.guest}")
        l += listOf("-w", "/root")
        l += guest
        return l.toTypedArray()
    }

    /** [setup] = the one-time installer, which always gets full network access. */
    fun env(c: Context, setup: Boolean = false): Array<String> {
        val tmp = File(c.filesDir, "tmp").apply { mkdirs() }
        val e = mutableListOf(
            "PROOT_LOADER=${lib(c, "libproot_loader.so").absolutePath}",
            "PROOT_TMP_DIR=${tmp.absolutePath}",
            "HOME=/root", "USER=root", "LOGNAME=root", "SHELL=/bin/bash",
            "TERM=xterm-256color", "COLORTERM=truecolor", "LANG=C.UTF-8", "TMPDIR=/tmp",
            "PATH=/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "USE_BUILTIN_RIPGREP=0", "DISABLE_AUTOUPDATER=1"
        )
        System.getenv("ANDROID_ROOT")?.let { e += "ANDROID_ROOT=$it" }
        System.getenv("ANDROID_DATA")?.let { e += "ANDROID_DATA=$it" }
        // Network policy (Settings > Network access): route traffic through the filtering proxy.
        if (!setup && NetProxy.restricted(c)) {
            val p = "http://127.0.0.1:${NetProxy.start(c)}"
            for (k in listOf("HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy")) e += "$k=$p"
            e += "NO_PROXY=localhost,127.0.0.1,::1"; e += "no_proxy=localhost,127.0.0.1,::1"
            e += "NODE_USE_ENV_PROXY=1"
        }
        // Claude Code refuses --dangerously-skip-permissions as root unless it is told this is a sandbox.
        if (Config.getBool(c, "yolo", false)) e += "IS_SANDBOX=1"
        e += Config.envVars(c)
        return e.toTypedArray()
    }

    /**
     * Android starts the app with extra group ids (internet, sdcard and so on). Linux has no names for them, so
     * `groups` and `id` print "cannot find name for group ID ..." for each one. Give every id a name in /etc/group.
     */
    private fun registerAndroidGroups(root: File) {
        // remove the earlier workaround that hid the messages
        File(root, "usr/local/bin/groups").let { w -> try { if (w.isFile && w.readText().contains("2>/dev/null")) w.delete() } catch (_: Exception) {} }
        try {
            val ids = LinkedHashSet<Int>()
            File("/proc/self/status").readLines().firstOrNull { it.startsWith("Groups:") }
                ?.removePrefix("Groups:")?.trim()?.split(Regex("\\s+"))?.forEach { it.toIntOrNull()?.let(ids::add) }
            try { ids.add(Os.getgid()) } catch (_: Exception) {}
            val f = File(root, "etc/group")
            val old = if (f.exists()) f.readText() else ""
            val known = old.lines().mapNotNull { it.split(':').getOrNull(2)?.toIntOrNull() }.toSet()
            val names = old.lines().mapNotNull { it.split(':').getOrNull(0) }.toSet()
            val add = StringBuilder()
            for (g in ids) if (g !in known && "android_$g" !in names) add.append("android_$g:x:$g:\n")
            if (add.isEmpty() && f.exists()) return
            f.parentFile?.mkdirs()
            f.writeText(old + (if (old.isNotEmpty() && !old.endsWith("\n")) "\n" else "") + add)
        } catch (_: Exception) { /* cosmetic only: never block a session */ }
    }

    /** Idempotent: files proot needs before every launch. */
    fun prepare(c: Context, setup: Boolean = false, root: File = rootfs(c)) {
        File(c.filesDir, "tmp").mkdirs()
        val fake = File(c.filesDir, "fakeproc").apply { mkdirs() }
        fun w(n: String, s: String) { val f = File(fake, n); if (!f.exists()) f.writeText(s) }
        w("stat", "cpu  1957 0 2877 93280 262 342 254 87 0 0\ncpu0 1957 0 2877 93280 262 342 254 87 0 0\nintr 0\nctxt 0\nbtime 0\nprocesses 0\nprocs_running 1\nprocs_blocked 0\n")
        w("loadavg", "0.12 0.07 0.02 2/165 765\n")
        w("uptime", "124.08 932.80\n")
        w("version", "Linux version 6.1.0 (proot@android) (gcc 12.2.0) #1 SMP PREEMPT\n")
        File(root, "root").mkdirs()
        File(root, "root/inbox").mkdirs(); File(root, "root/outbox").mkdirs()   // phone -> AI and AI -> phone files
        File(root, "sdcard").mkdirs()   // mount point for phone storage
        for (m in mounts(c)) File(root, m.guest.trimStart('/')).mkdirs()   // mount points for extra folders
        File(root, "etc/resolv.conf").apply { parentFile?.mkdirs() }.writeText(
            // Restricted network modes: no usable DNS, so only proxy-aware tools can reach the internet.
            if (!setup && NetProxy.restricted(c)) "nameserver 127.0.0.1\n" else "nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
        // "Never ask" mode: make the `claude` command skip permission prompts (also when typed again after an exit).
        val pd = File(root, "etc/profile.d").apply { mkdirs() }
        // Always (re)define `claude` so it self-repairs a missing install first; "Never ask" mode adds the permission-skip flags.
        c.assets.open("cc-ensure.sh").use { i -> File(root, "root/cc-ensure.sh").outputStream().use { o -> i.copyTo(o) } }
        val yoloFlags = if (Config.getBool(c, "yolo", false)) "IS_SANDBOX=1 " else ""
        val yoloArg = if (Config.getBool(c, "yolo", false)) " --dangerously-skip-permissions" else ""
        File(pd, "zz-claude-yolo.sh").writeText(
            "claude() { [ -x /root/.local/bin/claude ] || bash /root/cc-ensure.sh || return 1; mkdir -p /tmp/cc-msg /root/inbox /root/outbox && chmod 700 /tmp/cc-msg; ${yoloFlags}/root/.local/bin/claude$yoloArg --add-dir /root/inbox --messaging-socket-path \"/tmp/cc-msg/\$\$.sock\" \"\$@\"; }\n")
        registerAndroidGroups(root)
        File(root, "etc/hosts").let { if (!it.exists()) it.writeText("127.0.0.1 localhost\n::1 localhost ip6-localhost\n") }
        val id = distroOf(root)
        c.assets.open(Distros.bootstrapAsset(id)).use { i -> File(root, "root/bootstrap.sh").outputStream().use { o -> i.copyTo(o) } }
        // A hint Claude can read: which distro this is and how to install packages.
        File(root, "etc/cc-distro").writeText("distro=$id\npackage_install=${Distros.installHint(id)}\n")
        DevTools.installInto(c, root)
    }

    private class Source(val url: String, val file: String, val sha: String)

    private fun resolveAlpine(): Source {
        val yaml = httpText(ALPINE_BASE + "latest-releases.yaml")
        var file: String? = null
        var sha: String? = null
        for (line in yaml.lines()) {
            val t = line.trim()
            if (file == null && t.startsWith("file: alpine-minirootfs-")) file = t.removePrefix("file:").trim()
            else if (file != null && sha == null && t.startsWith("sha256:")) sha = t.removePrefix("sha256:").trim()
        }
        val f = file ?: throw IOException("Could not find the Alpine minirootfs in the release list")
        val s = sha ?: throw IOException("Could not find the Alpine SHA-256 in the release list")
        return Source(ALPINE_BASE + f, f, s)
    }

    private fun resolveDebian(): Source {
        // The layer digest in the image manifest is the SHA-256 of the gzip rootfs next to it.
        val m = org.json.JSONObject(httpText(DEBIAN_BASE + "image-manifest.json"))
        val d = m.getJSONArray("layers").getJSONObject(0).getString("digest").removePrefix("sha256:")
        return Source(DEBIAN_BASE + "rootfs.tar.gz", "debian-rootfs.tar.gz", d)
    }

    private fun resolveUbuntu(): Source {
        var last: Exception? = null
        for (base in UBUNTU_BASES) {
            try {
                for (line in httpText(base + "SHA256SUMS").lines()) {
                    val p = line.trim().split(Regex("\\s+"))
                    if (p.size >= 2) {
                        val f = p[1].removePrefix("*")
                        if (f.startsWith("ubuntu-base-") && f.endsWith("-base-arm64.tar.gz")) return Source(base + f, f, p[0])
                    }
                }
            } catch (e: Exception) { last = e }
        }
        throw IOException("Could not find the Ubuntu base image" + (last?.message?.let { ": $it" } ?: ""))
    }

    /**
     * Download + verify + unpack a distro's aarch64 rootfs. Blocking: call off the UI thread.
     * [id] defaults to the one chosen on the setup screen and [parkedOnly] installs it next to the active system.
     */
    fun install(c: Context, id: String = selectedDistro(c), parkedOnly: Boolean = false, progress: (String, Int) -> Unit) {
        val spec = Distros.spec(id)
        val root = if (parkedOnly) parked(c, id) else rootfs(c)
        // Download plus unpacked system needs well over a gigabyte at peak; say so now instead of failing halfway.
        val free = c.filesDir.usableSpace
        val need = maxOf(1500L, spec.approxMb * 2L + 500L) * 1_048_576L
        if (free in 1 until need) throw IOException("Not enough free space: ${free / 1_048_576} MB free, about ${need / 1_048_576} MB needed. Free some storage and retry.")
        if (root.exists()) root.deleteRecursively()
        root.mkdirs()
        try {
            progress("Looking up latest ${spec.label}…", -1)
            val label: String
            when {
                id == "alpine" || id == "debian" || id == "ubuntu" -> {
                    val src = when (id) { "debian" -> resolveDebian(); "ubuntu" -> resolveUbuntu(); else -> resolveAlpine() }
                    val tgz = File(c.cacheDir, src.file)
                    download(src.url, tgz, src.sha, "SHA-256") { pct -> progress("Downloading ${src.file}", pct) }
                    progress("Unpacking…", -1)
                    GZIPInputStream(BufferedInputStream(FileInputStream(tgz))).use { extract(it, root, false) }
                    tgz.delete(); label = src.file
                }
                id == "arch" -> {
                    val md5 = httpText("$ARCH_TARBALL.md5").trim().split(Regex("\\s+")).first()
                    val tgz = File(c.cacheDir, "ArchLinuxARM-aarch64-latest.tar.gz")
                    download(ARCH_TARBALL, tgz, md5, "MD5") { pct -> progress("Downloading Arch Linux ARM", pct) }
                    progress("Unpacking…", -1)
                    GZIPInputStream(BufferedInputStream(FileInputStream(tgz))).use { extract(it, root, false) }
                    tgz.delete(); label = "ArchLinuxARM-aarch64-latest.tar.gz"
                }
                else -> {
                    val ref = spec.oci ?: throw IOException("No image source for ${spec.label}")
                    val img = Oci.resolve(ref)
                    val n = img.layers.size
                    img.layers.forEachIndexed { i, l ->
                        val blob = File(c.cacheDir, "layer-${l.digest.substringAfter(':').take(16)}")
                        val part = "(${i + 1}/$n)"
                        Oci.downloadLayer(img, l, blob) { pct -> progress("Downloading ${spec.label} $part", pct) }
                        progress("Unpacking ${spec.label} $part…", -1)
                        val mt = l.mediaType
                        if (mt.contains("zstd")) { blob.delete(); throw IOException("This image uses zstd layers, which this app cannot unpack yet.") }
                        val raw = BufferedInputStream(FileInputStream(blob))
                        (if (mt.endsWith("tar") ) raw else GZIPInputStream(raw)).use { extract(it, root, true) }
                        blob.delete()
                    }
                    label = ref
                }
            }
            File(root, ".distro").writeText(id)
            prepare(c, root = root)
            File(root, ".extracted").writeText(label)
        } catch (e: Exception) { if (parkedOnly) root.deleteRecursively(); throw e }
    }

    /** Opens [url] and follows redirects by hand, including http -> https (HttpURLConnection will not). */
    private fun openFollow(url: String): HttpURLConnection {
        var u = url
        repeat(8) {
            val c = URL(u).openConnection() as HttpURLConnection
            c.connectTimeout = 20000; c.readTimeout = 30000; c.instanceFollowRedirects = false
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location") ?: throw IOException("Redirect without Location from ${URL(u).host}")
                c.disconnect(); u = URL(URL(u), loc).toString()
            } else return c
        }
        throw IOException("Too many redirects from ${URL(url).host}")
    }

    private fun httpText(url: String): String {
        val conn = openFollow(url)
        try {
            if (conn.responseCode !in 200..299) throw IOException("HTTP ${conn.responseCode} from ${URL(url).host}")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally { conn.disconnect() }
    }

    private fun download(url: String, dest: File, sum: String, algo: String, cb: (Int) -> Unit) {
        val conn = openFollow(url)
        if (conn.responseCode !in 200..299) { val code = conn.responseCode; conn.disconnect(); throw IOException("HTTP $code from ${URL(url).host}") }
        val total = conn.contentLengthLong
        val md = MessageDigest.getInstance(if (algo == "MD5") "MD5" else "SHA-256")
        try {
            conn.inputStream.use { ins ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(128 * 1024)
                    var done = 0L
                    var lastPct = -1
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n); md.update(buf, 0, n); done += n
                        // Only report when the percentage changes, so the UI isn't flooded with thousands of updates.
                        if (total > 0) { val pct = (done * 100 / total).toInt(); if (pct != lastPct) { lastPct = pct; cb(pct) } }
                    }
                }
            }
        } catch (e: Exception) { dest.delete(); throw e }
        finally { conn.disconnect() }
        val got = md.digest().joinToString("") { "%02x".format(it) }
        if (!got.equals(sum, ignoreCase = true)) { dest.delete(); throw IOException("$algo mismatch for download") }
    }

    private fun chmod(f: File, mode: Int) { try { Os.chmod(f.path, mode) } catch (_: Exception) {} }

    /** Unpack a tar stream into [root]. With [layer] = true, OCI whiteout entries delete files from lower layers. */
    private fun extract(stream: java.io.InputStream, root: File, layer: Boolean) {
        val rootPath = root.toPath().normalize()
        run {
            val tar = TarReader(stream)
            var e = tar.next()
            while (e != null) {
                val name = e.name.removePrefix("./").trimEnd('/')
                val dest = File(root, name)
                if (name.isNotEmpty() && dest.toPath().normalize().startsWith(rootPath)) {
                    val base = dest.name
                    if (layer && base.startsWith(".wh.")) {
                        if (base == ".wh..wh..opq") dest.parentFile?.listFiles()?.forEach { it.deleteRecursively() }
                        else File(dest.parentFile, base.removePrefix(".wh.")).let { t -> try { if (java.nio.file.Files.isSymbolicLink(t.toPath())) t.delete() else t.deleteRecursively() } catch (_: Exception) {} }
                        e = tar.next(); continue
                    }
                    val mode = e.mode and 0xFFF
                    when {
                        e.isDirectory -> { dest.mkdirs(); chmod(dest, mode or 0x1C0) }
                        e.isSymbolicLink -> {
                            dest.parentFile?.mkdirs(); dest.delete()
                            try { Os.symlink(e.linkName, dest.path) } catch (_: Exception) {}
                        }
                        e.isLink -> {
                            val src = File(root, e.linkName.removePrefix("./"))
                            dest.parentFile?.mkdirs()
                            if (src.exists()) { src.copyTo(dest, overwrite = true); chmod(dest, mode or 0x180) }   // keep the exec bit
                        }
                        e.isFile -> {
                            dest.parentFile?.mkdirs()
                            try { if (java.nio.file.Files.isSymbolicLink(dest.toPath())) dest.delete() } catch (_: Exception) {}
                            FileOutputStream(dest).use { out -> tar.copyTo(out) }
                            chmod(dest, mode or 0x180)
                        }
                        else -> { /* device nodes, fifos: proot binds /dev instead */ }
                    }
                }
                e = tar.next()
            }
        }
    }
}
