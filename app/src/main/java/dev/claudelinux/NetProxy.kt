package dev.claudelinux

import android.content.Context
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Network policy for the Linux sandbox.
 *
 *  - "all"    : no filtering (default, same as before).
 *  - "custom" : only the domains in the allow list (plus your API endpoint) are reachable.
 *  - "off"    : nothing is reachable except your API endpoint.
 *
 * In "custom" and "off" the guest gets HTTP(S)_PROXY pointing at this loopback proxy, and its DNS is
 * pointed at nowhere, so tools that ignore the proxy cannot resolve names either. This is a guardrail for
 * normal tools (npm, pip, apk, git, curl, Claude Code), not a hard security boundary: a program that is
 * deliberately written to dodge it (hard-coded IPs, rewriting resolv.conf) can still get out, because
 * PRoot has no firewall.
 */
object NetProxy {
    val COMMON = listOf(
        "registry.npmjs.org", "npmjs.org", "pypi.org", "files.pythonhosted.org",
        "github.com", "api.github.com", "codeload.github.com", "raw.githubusercontent.com",
        "objects.githubusercontent.com", "release-assets.githubusercontent.com",
        "dl-cdn.alpinelinux.org", "crates.io", "index.crates.io", "static.crates.io",
        "proxy.golang.org", "sum.golang.org", "rubygems.org", "repo.maven.apache.org"
    )

    private var server: ServerSocket? = null
    private var appCtx: Context? = null
    private val pool = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }

    /** Hosts the proxy refused recently (most recent last), with hit counts. For the Settings screen. */
    private val blocked = LinkedHashMap<String, Int>()
    fun recentBlocked(): List<String> = synchronized(blocked) { blocked.keys.toList().asReversed() }
    private fun noteBlocked(h: String) = synchronized(blocked) {
        val n = (blocked.remove(h) ?: 0) + 1
        blocked[h] = n
        while (blocked.size > 30) blocked.remove(blocked.keys.first())
    }

    // ---------- policy ----------
    fun mode(c: Context) = Config.get(c, "net_mode", "all")
    fun restricted(c: Context) = mode(c).let { it == "custom" || it == "off" }

    /** "https://GitHub.com/foo", "*.github.com", " github.com:443 # note"  ->  "github.com" (or null). */
    fun normalize(raw: String): String? {
        var s = raw.substringBefore('#').trim().lowercase()
        if (s.isEmpty()) return null
        s = s.substringAfter("://")
        s = s.substringBefore('/').substringBefore('?')
        if (!s.startsWith("[") && s.count { it == ':' } == 1) s = s.substringBefore(':')
        s = s.removePrefix("*.").removePrefix(".").trimEnd('.')
        return s.ifEmpty { null }
    }

    fun allowList(c: Context): List<String> =
        Config.get(c, "net_allow", COMMON.joinToString("\n")).lines().mapNotNull { normalize(it) }.distinct()

    private fun apiHost(c: Context): String? = try {
        URI(Config.cleanBase(Config.get(c, "base_url"))).host?.lowercase()
    } catch (_: Exception) { null }

    fun allowed(c: Context, host: String): Boolean {
        val h = host.lowercase().trimEnd('.').removePrefix("[").removeSuffix("]")
        if (h == "localhost" || h == "127.0.0.1" || h == "::1") return true
        if (h == apiHost(c)) return true            // Claude Code must always reach its own model endpoint
        return when (mode(c)) {
            "all" -> true
            "off" -> false
            else -> allowList(c).any { h == it || h.endsWith(".$it") }
        }
    }

    // ---------- server ----------
    @Synchronized
    fun start(c: Context): Int {
        appCtx = c.applicationContext
        server?.let { if (!it.isClosed) return it.localPort }
        val s = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        server = s
        pool.execute {
            while (!s.isClosed) {
                try {
                    val sock = s.accept()
                    pool.execute { try { handle(sock) } catch (_: Exception) {} finally { try { sock.close() } catch (_: Exception) {} } }
                } catch (_: IOException) { if (s.isClosed) break; try { Thread.sleep(200) } catch (_: InterruptedException) { break } }
            }
        }
        return s.localPort
    }

    private fun readHead(ins: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var state = 0
        while (buf.size() < 65536) {
            val b = ins.read()
            if (b < 0) return null
            buf.write(b)
            state = when {
                b == '\r'.code && (state == 0 || state == 2) -> state + 1
                b == '\n'.code && (state == 1 || state == 3) -> state + 1
                else -> 0
            }
            if (state == 4) return buf.toString("ISO-8859-1")
        }
        return null
    }

    private fun reply(out: java.io.OutputStream, code: Int, msg: String, body: String) {
        val b = body.toByteArray()
        out.write("HTTP/1.1 $code $msg\r\nContent-Type: text/plain\r\nConnection: close\r\nContent-Length: ${b.size}\r\n\r\n".toByteArray())
        out.write(b); out.flush()
    }

    private fun splitHostPort(hp: String, defPort: Int): Pair<String, Int>? {
        return try {
            if (hp.startsWith("[")) {
                val end = hp.indexOf(']')
                val port = if (hp.length > end + 2 && hp[end + 1] == ':') hp.substring(end + 2).toInt() else defPort
                Pair(hp.substring(1, end), port)
            } else {
                val i = hp.lastIndexOf(':')
                if (i > 0) Pair(hp.substring(0, i), hp.substring(i + 1).toInt()) else Pair(hp, defPort)
            }
        } catch (_: Exception) { null }
    }

    private fun copy(a: InputStream, b: java.io.OutputStream) {
        val buf = ByteArray(32 * 1024)
        try {
            while (true) {
                val n = a.read(buf)
                if (n < 0) break
                b.write(buf, 0, n); b.flush()
            }
        } catch (_: IOException) {}
    }

    private fun pipe(client: Socket, cin: InputStream, remote: Socket) {
        val up = pool.submit(Runnable {
            copy(cin, remote.getOutputStream())
            try { remote.shutdownOutput() } catch (_: Exception) {}
        })
        copy(remote.getInputStream(), client.getOutputStream())
        try { client.shutdownOutput() } catch (_: Exception) {}
        // The upload side normally ends when the client closes. Don't let a half-open client hold this thread for minutes.
        try { up.get(10, TimeUnit.SECONDS) } catch (_: Exception) { up.cancel(true) }
    }

    private fun handle(client: Socket) {
        val c = appCtx ?: return
        client.soTimeout = 600_000
        val cin = BufferedInputStream(client.getInputStream())
        val cout = client.getOutputStream()
        val head = readHead(cin) ?: return
        val lines = head.split("\r\n")
        val parts = lines[0].split(" ")
        if (parts.size < 3) { reply(cout, 400, "Bad Request", "Bad request"); return }
        val method = parts[0]; val target = parts[1]

        if (method.equals("CONNECT", true)) {
            val (host, port) = splitHostPort(target, 443) ?: run { reply(cout, 400, "Bad Request", "Bad target"); return }
            if (!allowed(c, host)) { deny(cout, host); return }
            val remote = connect(host, port) ?: run { reply(cout, 502, "Bad Gateway", "Could not connect to $host"); return }
            remote.use {
                remote.soTimeout = 600_000
                cout.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray()); cout.flush()
                pipe(client, cin, remote)
            }
            return
        }

        if (!target.startsWith("http://", true)) { reply(cout, 400, "Bad Request", "Proxy requests only"); return }
        val rest = target.substring(7)
        val slash = rest.indexOf('/')
        val hp = if (slash >= 0) rest.substring(0, slash) else rest
        val path = if (slash >= 0) rest.substring(slash) else "/"
        val (host, port) = splitHostPort(hp, 80) ?: run { reply(cout, 400, "Bad Request", "Bad target"); return }
        if (!allowed(c, host)) { deny(cout, host); return }
        val remote = connect(host, port) ?: run { reply(cout, 502, "Bad Gateway", "Could not connect to $host"); return }
        remote.use {
            remote.soTimeout = 600_000
            val sb = StringBuilder("$method $path ${parts[2]}\r\n")
            for (l in lines.drop(1)) {
                if (l.isEmpty()) continue
                val k = l.substringBefore(':').trim().lowercase()
                if (k == "proxy-connection" || k == "connection" || k == "proxy-authorization") continue
                sb.append(l).append("\r\n")
            }
            sb.append("Connection: close\r\n\r\n")
            remote.getOutputStream().apply { write(sb.toString().toByteArray(Charsets.ISO_8859_1)); flush() }
            pipe(client, cin, remote)
        }
    }

    private fun connect(host: String, port: Int): Socket? = try {
        Socket().also { it.connect(InetSocketAddress(host, port), 15_000) }
    } catch (_: Exception) { null }

    private fun deny(out: java.io.OutputStream, host: String) {
        noteBlocked(host)
        reply(out, 403, "Forbidden",
            "Blocked by the Claude Code app network policy: $host is not on the allow list.\n" +
                "The phone owner can allow it in Settings > Network access.\n")
    }
}
