package dev.claudelinux

import android.content.Context
import android.os.Environment
import android.system.Os
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * File access for the Workspace screen.
 *
 * A [Root] is a folder on the phone that is shown as "/" (the Linux system, or the phone's shared storage).
 * Every path the UI passes in is a *virtual* path inside that root. Paths are resolved like a chroot:
 * ".." can never climb above the root, and an absolute symbolic link (for example /bin/sh -> /usr/bin/dash
 * inside Linux) is followed inside the root, never out to Android's own folders.
 */
object GuestFs {
    class Root(val id: String, val label: String, val base: File, val prefix: String) {
        /** What the user sees for a virtual path: Linux shows it as is, phone storage as /sdcard/... */
        fun display(vpath: String) = if (prefix.isEmpty()) vpath else (prefix + if (vpath == "/") "" else vpath)
    }

    fun linux(c: Context) = Root("linux", "Linux", Linux.rootfs(c), "")

    @Suppress("DEPRECATION")
    fun phone() = Root("phone", "Phone storage", Environment.getExternalStorageDirectory(), "/sdcard")

    fun rootFor(c: Context, id: String?): Root = if (id == "phone") phone() else linux(c)

    class Entry(
        val name: String, val vpath: String, val isDir: Boolean, val isLink: Boolean,
        val linkTarget: String?, val broken: Boolean, val size: Long, val modified: Long, val mode: Int
    )

    class Resolved(val file: File, val vpath: String)

    const val MAX_TEXT = 1L shl 20   // text editor limit: 1 MB

    // ---------- paths ----------

    /** Absolute, normalised virtual path: "a//b/./c/../d" -> "/a/b/d". Never goes above "/". */
    fun norm(path: String): String {
        val parts = ArrayList<String>()
        for (p in path.split('/')) when (p) {
            "", "." -> {}
            ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
            else -> parts.add(p)
        }
        return "/" + parts.joinToString("/")
    }

    fun join(dir: String, name: String) = if (dir == "/") "/$name" else "$dir/$name"
    fun parent(vpath: String): String = norm(vpath).let { if (it == "/") "/" else it.substringBeforeLast('/').ifEmpty { "/" } }
    fun nameOf(vpath: String): String = norm(vpath).let { if (it == "/") "/" else it.substringAfterLast('/') }

    fun isLink(f: File) = try { Files.isSymbolicLink(f.toPath()) } catch (_: Exception) { false }

    /** Walks [vpath] inside [root], following symlinks like a chroot. With [followLast] false the final name is not followed. */
    fun resolve(root: Root, vpath: String, followLast: Boolean = true): Resolved {
        val pending = ArrayDeque<String>(vpath.split('/'))
        val cur = ArrayList<String>()
        var hops = 0
        while (pending.isNotEmpty()) {
            val p = pending.removeFirst()
            if (p.isEmpty() || p == ".") continue
            if (p == "..") { if (cur.isNotEmpty()) cur.removeAt(cur.size - 1); continue }
            val f = File(root.base, (cur + p).joinToString("/"))
            val last = pending.none { it.isNotEmpty() && it != "." }
            if ((followLast || !last) && isLink(f)) {
                if (++hops > 40) throw IOException("Too many levels of symbolic links")
                val t = try { Files.readSymbolicLink(f.toPath()).toString() } catch (e: Exception) { throw IOException("Cannot read link ${f.name}") }
                if (t.startsWith("/")) cur.clear()
                val parts = t.split('/')
                for (i in parts.indices.reversed()) pending.addFirst(parts[i])
            } else cur.add(p)
        }
        return Resolved(File(root.base, cur.joinToString("/")), "/" + cur.joinToString("/"))
    }

    /** The file itself (a symlink is not followed): what rename, delete and copy work on. */
    private fun self(root: Root, vpath: String): File {
        if (norm(vpath) == "/") throw IOException("Cannot change the root folder")
        return resolve(root, vpath, followLast = false).file
    }

    private fun present(f: File) = f.exists() || isLink(f)

    fun validName(n: String): String {
        val t = n.trim()
        if (t.isEmpty() || t == "." || t == ".." || t.contains('/') || t.contains('\u0000')) throw IOException("\"$n\" is not a valid name")
        if (t.length > 200) throw IOException("The name is too long")
        return t
    }

    // ---------- reading ----------

    fun modeOf(f: File): Int = try { Os.lstat(f.path).st_mode and 0xFFF } catch (_: Exception) { 0 }

    fun modeText(mode: Int, dir: Boolean, link: Boolean): String {
        val t = StringBuilder().append(if (link) 'l' else if (dir) 'd' else '-')
        val bits = "rwxrwxrwx"
        for (i in 0 until 9) t.append(if (mode and (1 shl (8 - i)) != 0) bits[i] else '-')
        return t.toString()
    }

    /** Folders first, then names A to Z. */
    fun list(root: Root, vpath: String): List<Entry> {
        val dir = resolve(root, vpath)
        if (!dir.file.isDirectory) throw IOException("Not a folder")
        val names = dir.file.list() ?: throw IOException("Cannot read this folder (permission denied)")
        val out = ArrayList<Entry>(names.size)
        for (n in names) {
            val f = File(dir.file, n)
            val vp = join(dir.vpath, n)
            val link = isLink(f)
            var isDir = false; var broken = false; var target: String? = null
            if (link) {
                target = try { Files.readSymbolicLink(f.toPath()).toString() } catch (_: Exception) { null }
                try {
                    val r = resolve(root, vp)
                    if (!r.file.exists()) broken = true else isDir = r.file.isDirectory
                } catch (_: Exception) { broken = true }
            } else isDir = f.isDirectory
            out += Entry(n, vp, isDir, link, target, broken, if (isDir) 0 else f.length(), f.lastModified(), modeOf(f))
        }
        out.sortWith(compareBy<Entry>({ !it.isDir }, { it.name.lowercase() }))
        return out
    }

    class TextFile(val text: String?, val reason: String?, val size: Long, val mode: Int)

    /** Reads a small text file. [text] is null (with a [reason]) when it is too big or not text. */
    fun readText(root: Root, vpath: String): TextFile {
        val f = resolve(root, vpath).file
        if (!f.isFile) throw IOException("Not a file")
        val size = f.length()
        val mode = modeOf(f)
        if (size > MAX_TEXT) return TextFile(null, "This file is ${Transfer.fmt(size)}. The editor opens files up to 1 MB.", size, mode)
        val bytes = f.readBytes()
        for (i in 0 until minOf(bytes.size, 8192)) if (bytes[i].toInt() == 0) return TextFile(null, "This looks like a binary file, not text.", size, mode)
        return TextFile(String(bytes, Charsets.UTF_8), null, size, mode)
    }

    /** Writes through a temporary file so a failed save never leaves a half-written file. Keeps the permission bits. */
    fun writeText(root: Root, vpath: String, text: String) {
        val f = resolve(root, vpath).file
        val mode = if (f.exists()) modeOf(f) else -1
        val tmp = File(f.parentFile, ".${f.name}.cc-save")
        try {
            tmp.writeBytes(text.toByteArray(Charsets.UTF_8))
            if (mode >= 0) try { Os.chmod(tmp.path, mode) } catch (_: Exception) {}
            if (!tmp.renameTo(f)) { f.writeBytes(text.toByteArray(Charsets.UTF_8)); tmp.delete() }
        } catch (e: Exception) { tmp.delete(); throw IOException(e.message ?: "Could not save") }
    }

    // ---------- changing things ----------

    fun makeDir(root: Root, dirVpath: String, name: String): String {
        val n = validName(name)
        val dir = resolve(root, dirVpath).file
        val f = File(dir, n)
        if (present(f)) throw IOException("\"$n\" already exists")
        if (!f.mkdir()) throw IOException("Could not create the folder")
        return join(norm(dirVpath), n)
    }

    fun makeFile(root: Root, dirVpath: String, name: String): String {
        val n = validName(name)
        val dir = resolve(root, dirVpath).file
        val f = File(dir, n)
        if (present(f)) throw IOException("\"$n\" already exists")
        if (!f.createNewFile()) throw IOException("Could not create the file")
        return join(norm(dirVpath), n)
    }

    fun rename(root: Root, vpath: String, newName: String) {
        val n = validName(newName)
        val from = self(root, vpath)
        val to = File(from.parentFile, n)
        if (to.name == from.name) return
        if (present(to)) throw IOException("\"$n\" already exists")
        if (!from.renameTo(to)) throw IOException("Could not rename")
    }

    fun chmod(root: Root, vpath: String, mode: Int) {
        val f = resolve(root, vpath).file
        try { Os.chmod(f.path, mode) } catch (e: Exception) { throw IOException("Could not change permissions: ${e.message}") }
    }

    /** Deletes a file, a link (only the link, never what it points to) or a folder with everything in it. */
    fun delete(root: Root, vpath: String) { deleteTree(self(root, vpath)) }

    fun deleteTree(f: File) {
        if (!isLink(f) && f.isDirectory) f.listFiles()?.forEach { deleteTree(it) }
        if (!f.delete() && present(f)) throw IOException("Could not delete ${f.name}")
    }

    private fun uniqueIn(dir: File, name: String): String {
        if (!present(File(dir, name))) return name
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (true) { val n = "$stem copy${if (i > 1) " $i" else ""}$ext"; if (!present(File(dir, n))) return n; i++ }
    }

    /** Copy keeps symbolic links as links and keeps permission bits. */
    fun copyTree(src: File, dst: File, depth: Int = 0) {
        if (depth > 40) throw IOException("Folder is nested too deeply")
        if (isLink(src)) {
            val t = Files.readSymbolicLink(src.toPath()).toString()
            try { Os.symlink(t, dst.path) } catch (_: Exception) { /* phone storage cannot hold links: skip */ }
        } else if (src.isDirectory) {
            if (!dst.exists() && !dst.mkdirs()) throw IOException("Could not create ${dst.name}")
            src.listFiles()?.forEach { copyTree(it, File(dst, it.name), depth + 1) }
            try { Os.chmod(dst.path, modeOf(src) or 0x1C0) } catch (_: Exception) {}
        } else {
            src.inputStream().use { i -> dst.outputStream().use { o -> i.copyTo(o, 128 * 1024) } }
            try { Os.chmod(dst.path, modeOf(src)) } catch (_: Exception) {}
        }
    }

    /**
     * Copy or move [srcVpath] (in [src]) into the folder [dstDirVpath] (in [dst]). A name clash gets " copy" added.
     * Returns the new virtual path. Moving inside one root is a rename; across roots it is copy then delete.
     */
    fun transfer(src: Root, srcVpath: String, dst: Root, dstDirVpath: String, move: Boolean): String {
        val from = self(src, srcVpath)
        val dir = resolve(dst, dstDirVpath).file
        if (!dir.isDirectory) throw IOException("The target is not a folder")
        if (!isLink(from) && from.isDirectory) {
            val a = from.canonicalPath; val b = dir.canonicalPath
            if (b == a || b.startsWith("$a/")) throw IOException("Cannot put a folder inside itself")
        }
        val name = uniqueIn(dir, from.name)
        val to = File(dir, name)
        if (move && src.base == dst.base) {
            if (from.parentFile?.canonicalPath == dir.canonicalPath) return join(norm(dstDirVpath), from.name)   // same place
            if (from.renameTo(to)) return join(norm(dstDirVpath), name)
        }
        copyTree(from, to)
        if (move) deleteTree(from)
        return join(norm(dstDirVpath), name)
    }

    /** Folder size, capped so a huge tree cannot freeze the screen. */
    fun sizeOf(f: File, limit: Int = 20000): Pair<Long, Int> {
        var bytes = 0L; var n = 0
        fun walk(x: File) {
            if (n >= limit) return
            n++
            if (isLink(x)) return
            if (x.isDirectory) x.listFiles()?.forEach { walk(it) } else bytes += x.length()
        }
        walk(f)
        return Pair(bytes, n)
    }
}
