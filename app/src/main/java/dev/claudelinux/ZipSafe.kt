package dev.claudelinux

import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * ZIP extraction that cannot write outside its target folder ("Zip Slip") and refuses
 * absurdly large archives. Used for importing projects and Claude Code skills.
 */
object ZipSafe {
    class TooBig(msg: String) : Exception(msg)

    /** Extracts into [dest] (created if needed). Returns the number of files written. */
    fun extract(input: InputStream, dest: File, maxBytes: Long = 1L shl 30, maxEntries: Int = 40000): Int {
        dest.mkdirs()
        val base = dest.canonicalFile
        var files = 0
        var entries = 0
        var total = 0L
        ZipInputStream(input.buffered()).use { zin ->
            while (true) {
                val e = zin.nextEntry ?: break
                if (++entries > maxEntries) throw TooBig("The ZIP has more than $maxEntries entries")
                val name = e.name.replace('\\', '/')
                if (name.startsWith("__MACOSX/") || name.endsWith(".DS_Store")) continue
                if (name.startsWith("/") || name.split('/').any { it == ".." }) continue   // absolute or climbing path: skip
                val target = File(base, name).canonicalFile
                if (target.path != base.path && !target.path.startsWith(base.path + File.separator)) continue   // belt and braces
                if (e.isDirectory) { target.mkdirs(); continue }
                target.parentFile?.mkdirs()
                target.outputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = zin.read(buf); if (n < 0) break
                        total += n
                        if (total > maxBytes) throw TooBig("The ZIP unpacks to more than ${maxBytes shr 20} MB")
                        out.write(buf, 0, n)
                    }
                }
                // ZIP streams carry no permission bits; keep scripts runnable.
                val n = target.name
                if (n.endsWith(".sh") || n == "gradlew") target.setExecutable(true, false)
                files++
            }
        }
        return files
    }

    /** If [dir] holds exactly one folder and nothing else (the usual GitHub ZIP shape), return that folder. */
    fun singleRoot(dir: File): File {
        val kids = dir.listFiles()?.filter { !it.name.startsWith("__MACOSX") } ?: return dir
        return if (kids.size == 1 && kids[0].isDirectory) kids[0] else dir
    }

    /** Recursive copy that skips symlinks (so a link can never pull in files from elsewhere). */
    fun copyTree(src: File, dst: File, depth: Int = 0) {
        if (depth > 12) return
        if (java.nio.file.Files.isSymbolicLink(src.toPath())) return
        if (src.isDirectory) {
            dst.mkdirs()
            src.listFiles()?.forEach { copyTree(it, File(dst, it.name), depth + 1) }
        } else if (src.isFile) {
            dst.parentFile?.mkdirs()
            src.inputStream().use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
            if (src.canExecute()) dst.setExecutable(true, false)
        }
    }

    /** A folder name that is safe on any file system. */
    fun safeName(raw: String, fallback: String = "project"): String {
        val s = raw.trim().replace(Regex("[^A-Za-z0-9._-]+"), "-").trim('-', '.')
        return if (s.isEmpty()) fallback else s.take(60)
    }
}
