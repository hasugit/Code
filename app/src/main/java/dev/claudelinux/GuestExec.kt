package dev.claudelinux

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Runs one short shell command inside Linux (through PRoot) and returns what it printed.
 * Used by the Git and Projects screens. Long or interactive jobs (clone, pull, push) go to a
 * terminal tab instead, through [Pending.shell].
 */
object GuestExec {
    class Result(val code: Int, val out: String) { val ok: Boolean get() = code == 0 }

    private const val MAX_OUT = 256 * 1024

    /** Single-quote [s] for /bin/sh. */
    fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /** Call from a background thread. Never throws. */
    fun run(c: Context, script: String, timeoutSec: Long = 30): Result {
        return try {
            // A session normally prepared these already; only redo it if the helper files are missing.
            if (!File(c.filesDir, "fakeproc/stat").exists()) Linux.prepare(c)
            val argv = Linux.argv(c, listOf("/bin/sh", "-c", script))
            val cmd = ArrayList<String>()
            cmd += Linux.prootPath(c)
            for (i in 1 until argv.size) cmd += argv[i]   // argv[0] is just the program name
            val pb = ProcessBuilder(cmd)
            pb.directory(c.filesDir)
            pb.redirectErrorStream(true)
            val env = pb.environment()
            env.clear()
            for (kv in Linux.env(c)) { val i = kv.indexOf('='); if (i > 0) env[kv.substring(0, i)] = kv.substring(i + 1) }
            val p = pb.start()
            p.outputStream.close()
            val sb = StringBuilder()
            val reader = thread(isDaemon = true) {
                try {
                    p.inputStream.bufferedReader().use { r ->
                        val buf = CharArray(4096)
                        while (true) {
                            val n = r.read(buf); if (n < 0) break
                            if (sb.length < MAX_OUT) synchronized(sb) { sb.append(buf, 0, n) }
                        }
                    }
                } catch (_: Exception) {}
            }
            val done = p.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!done) p.destroyForcibly()
            reader.join(1500)
            val text = synchronized(sb) { sb.toString() }
            if (!done) Result(124, text + "\n[timed out after ${timeoutSec}s]") else Result(p.exitValue(), text)
        } catch (e: Exception) {
            Result(-1, "Could not run the command: ${e.message}")
        }
    }

    /** Go back to the main screen (closing screens above it) so it can pick up [Pending] work. */
    fun toMain(a: android.app.Activity) {
        a.startActivity(android.content.Intent(a, MainActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }

    /** Host-side path of a guest path (only for folders that live inside the Linux root). */
    fun hostFile(c: Context, guestPath: String): File = File(Linux.rootfs(c), guestPath.trimStart('/'))
}
