package dev.claudelinux

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import android.system.Os
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Copy / move files and folders between the phone and the Linux guest.
 *
 * Phone side uses Android's Storage Access Framework (the system file picker), so it needs no storage
 * permission and works with any folder the user picks. Linux side reads/writes the rootfs directly.
 */
object Transfer {
    enum class Conflict { BOTH, OVERWRITE, SKIP }

    class Stats {
        @Volatile var files = 0
        @Volatile var bytes = 0L
        @Volatile var current = ""
        var skipped = 0
        var failed = 0
        var keptOriginals = 0
        var cancelled = false
        val errors = mutableListOf<String>()
    }

    class Cancelled : Exception()

    class Job(
        val c: Context,
        val move: Boolean,
        val conflict: Conflict,
        val cancel: AtomicBoolean,
        val onTick: (Stats) -> Unit
    ) {
        val st = Stats()
        val cr: ContentResolver = c.contentResolver
        val cache = HashMap<String, MutableMap<String, Doc>>()
        private var last = 0L
        fun check() { if (cancel.get()) throw Cancelled() }
        fun tick(force: Boolean = false) {
            val now = System.currentTimeMillis()
            if (force || now - last > 150) { last = now; onTick(st) }
        }
        fun fail(what: String, e: Throwable) {
            st.failed++
            if (st.errors.size < 8) st.errors += "$what: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    class Doc(val id: String, val name: String, val mime: String, val size: Long) {
        val isDir get() = mime == Document.MIME_TYPE_DIR
    }

    // ---------- Linux paths ----------

    /** Guest path (e.g. /root/work) -> real file on the phone. */
    fun host(c: Context, guest: String): File {
        // Resolve "." and ".." like a chroot: a path such as /../../x can never leave the Linux folder.
        val parts = ArrayList<String>()
        for (p in guest.trim().split('/')) when (p) {
            "", "." -> {}
            ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
            else -> parts.add(p)
        }
        return File(Linux.rootfs(c), parts.joinToString("/"))
    }

    fun fmt(b: Long): String = when {
        b < 1024 -> "$b B"
        b < 1024 * 1024 -> "%.1f KB".format(b / 1024.0)
        b < 1024L * 1024 * 1024 -> "%.1f MB".format(b / 1048576.0)
        else -> "%.2f GB".format(b / 1073741824.0)
    }

    private fun safe(n: String): String {
        val t = n.replace('/', '_').replace('\u0000', '_').trim()
        return if (t.isEmpty() || t == "." || t == "..") "_" else t
    }

    private fun uniqueName(name: String, taken: (String) -> Boolean): String {
        if (!taken(name)) return name
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (true) {
            val n = "$stem ($i)$ext"
            if (!taken(n)) return n
            i++
        }
    }

    private fun pump(j: Job, ins: InputStream, out: OutputStream) {
        val buf = ByteArray(128 * 1024)
        while (true) {
            j.check()
            val n = ins.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            j.st.bytes += n
            j.tick()
        }
    }

    private fun exists(f: File) = f.exists() || Files.isSymbolicLink(f.toPath())

    // ---------- SAF helpers ----------

    private fun docUri(tree: Uri, id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)

    private fun displayName(cr: ContentResolver, uri: Uri): String? = try {
        cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (_: Exception) { null }

    private fun children(j: Job, tree: Uri, parentId: String): List<Doc> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val out = ArrayList<Doc>()
        j.cr.query(
            uri,
            arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE),
            null, null, null
        )?.use { cur ->
            while (cur.moveToNext()) {
                out += Doc(cur.getString(0), cur.getString(1) ?: "", cur.getString(2) ?: "", if (cur.isNull(3)) -1L else cur.getLong(3))
            }
        }
        return out
    }

    /** Cached name -> Doc map of a phone folder (so big folders aren't re-listed for every file). */
    private fun names(j: Job, tree: Uri, parentId: String): MutableMap<String, Doc> =
        j.cache.getOrPut(parentId) {
            val m = HashMap<String, Doc>()
            for (d in children(j, tree, parentId)) m[d.name] = d
            m
        }

    private fun deleteDoc(j: Job, uri: Uri): Boolean = try { DocumentsContract.deleteDocument(j.cr, uri) } catch (_: Exception) { false }

    fun mimeFor(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return if (ext.isEmpty()) "application/octet-stream"
        else MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    // =====================================================================
    //  DEVICE -> LINUX
    // =====================================================================

    private fun placeFile(j: Job, dir: File, name: String): File? {
        val t = File(dir, name)
        if (!exists(t)) return t
        return when (j.conflict) {
            Conflict.SKIP -> null
            Conflict.OVERWRITE ->
                if (t.isDirectory) File(dir, uniqueName(name) { exists(File(dir, it)) })
                else { if (Files.isSymbolicLink(t.toPath())) t.delete(); t }
            Conflict.BOTH -> File(dir, uniqueName(name) { exists(File(dir, it)) })
        }
    }

    /** Copies one phone document into [dir]. Returns true when the file was written. */
    private fun importOne(j: Job, uri: Uri, name: String, dir: File): Boolean {
        val target = placeFile(j, dir, name)
        if (target == null) { j.st.skipped++; return false }
        j.st.current = name
        j.tick(true)
        j.cr.openInputStream(uri).use { ins ->
            if (ins == null) throw IOException("cannot open file")
            try {
                FileOutputStream(target).use { out -> pump(j, ins, out) }
            } catch (e: Throwable) { target.delete(); throw e }
        }
        j.st.files++
        return true
    }

    /**
     * Chat attachments (images, videos, ZIPs, anything): copies each picked file into [destGuest] with a shell-safe name
     * (letters, digits, dot, dash, underscore) so the path can be typed into a message without quoting.
     * Never overwrites: a clash gets " (1)" style numbering. Returns the guest paths that were written.
     */
    fun importAttachments(j: Job, uris: List<Uri>, destGuest: String): List<String> {
        val out = ArrayList<String>()
        try {
            val dest = host(j.c, destGuest)
            dest.mkdirs()
            val base = destGuest.trimEnd('/')
            for (u in uris) {
                j.check()
                val raw = displayName(j.cr, u) ?: u.lastPathSegment?.substringAfterLast('/') ?: "file"
                var name = safe(raw).replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_').ifEmpty { "file" }
                if (name.startsWith("-") || name.startsWith(".")) name = "f$name"
                name = uniqueName(name) { exists(File(dest, it)) }
                try {
                    val target = File(dest, name)
                    j.st.current = name
                    j.tick(true)
                    j.cr.openInputStream(u).use { ins ->
                        if (ins == null) throw IOException("cannot open file")
                        try { FileOutputStream(target).use { o -> pump(j, ins, o) } }
                        catch (e: Throwable) { target.delete(); throw e }
                    }
                    j.st.files++
                    out += "$base/$name"
                } catch (e: Cancelled) { throw e } catch (e: Exception) { j.fail(name, e) }
            }
        } catch (_: Cancelled) { j.st.cancelled = true }
        catch (e: Exception) { j.fail("attach", e) }
        j.tick(true)
        return out
    }

    /** Individually picked files. */
    fun importDocs(j: Job, uris: List<Uri>, destGuest: String): Stats {
        val dest = host(j.c, destGuest)
        try {
            dest.mkdirs()
            for (u in uris) {
                j.check()
                val name = safe(displayName(j.cr, u) ?: u.lastPathSegment ?: "file")
                try {
                    if (importOne(j, u, name, dest) && j.move && !deleteDoc(j, u)) j.st.keptOriginals++
                } catch (e: Cancelled) { throw e } catch (e: Exception) { j.fail(name, e) }
            }
        } catch (_: Cancelled) { j.st.cancelled = true }
        catch (e: Exception) { j.fail("import", e) }
        j.tick(true)
        return j.st
    }

    /** A picked phone folder (recursive; merges into an existing folder of the same name). */
    fun importTree(j: Job, tree: Uri, destGuest: String): Stats {
        try {
            val dest = host(j.c, destGuest)
            dest.mkdirs()
            val rootId = DocumentsContract.getTreeDocumentId(tree)
            val rootName = safe(displayName(j.cr, docUri(tree, rootId)) ?: "folder")
            var target = File(dest, rootName)
            if (exists(target) && !target.isDirectory) target = File(dest, uniqueName(rootName) { exists(File(dest, it)) })
            target.mkdirs()
            importDir(j, tree, rootId, target)
        } catch (_: Cancelled) { j.st.cancelled = true }
        catch (e: Exception) { j.fail("import", e) }
        j.tick(true)
        return j.st
    }

    /** Returns true when everything in this folder was copied (nothing skipped or failed). */
    private fun importDir(j: Job, tree: Uri, docId: String, dir: File): Boolean {
        var allOk = true
        for (d in children(j, tree, docId)) {
            j.check()
            val name = safe(d.name)
            try {
                if (d.isDir) {
                    var sub = File(dir, name)
                    if (exists(sub) && !sub.isDirectory) sub = File(dir, uniqueName(name) { exists(File(dir, it)) })
                    sub.mkdirs()
                    if (!importDir(j, tree, d.id, sub)) allOk = false
                } else {
                    val u = docUri(tree, d.id)
                    if (importOne(j, u, name, dir)) {
                        if (j.move && !deleteDoc(j, u)) j.st.keptOriginals++
                    } else allOk = false
                }
            } catch (e: Cancelled) { throw e } catch (e: Exception) { j.fail(name, e); allOk = false }
        }
        if (j.move && allOk) deleteDoc(j, docUri(tree, docId))   // folder is empty now; best effort
        return allOk
    }

    // =====================================================================
    //  LINUX -> DEVICE
    // =====================================================================

    /** Follows guest symlinks inside the rootfs; returns the real regular file or null. */
    private fun resolveLink(c: Context, f: File): File? {
        val rootNorm = Linux.rootfs(c).toPath().normalize()
        var cur = f
        var n = 0
        while (n < 16 && Files.isSymbolicLink(cur.toPath())) {
            val t = try { Os.readlink(cur.path) } catch (_: Exception) { return null }
            cur = if (t.startsWith("/")) File(Linux.rootfs(c), t.removePrefix("/")) else File(cur.parentFile, t)
            if (!cur.toPath().normalize().startsWith(rootNorm)) return null
            n++
        }
        return if (n < 16 && cur.isFile && !Files.isSymbolicLink(cur.toPath())) cur else null
    }

    /** [guestPaths] are Linux paths (files or folders); [tree] is the phone folder picked as destination. */
    fun export(j: Job, guestPaths: List<String>, tree: Uri): Stats {
        try {
            val rootId = DocumentsContract.getTreeDocumentId(tree)
            for (g in guestPaths) {
                j.check()
                val f = host(j.c, g)
                try {
                    if (!exists(f)) { j.st.skipped++; continue }
                    exportNode(j, f, tree, rootId)
                } catch (e: Cancelled) { throw e } catch (e: Exception) { j.fail(f.name, e) }
            }
        } catch (_: Cancelled) { j.st.cancelled = true }
        catch (e: Exception) { j.fail("export", e) }
        j.tick(true)
        return j.st
    }

    private fun exportNode(j: Job, f: File, tree: Uri, parentId: String): Boolean {
        if (Files.isSymbolicLink(f.toPath())) {
            val real = resolveLink(j.c, f)
            if (real == null) { j.st.skipped++; return false }
            val ok = exportFile(j, real, f.name, tree, parentId)
            if (ok && j.move) f.delete()          // removes only the link, never its target
            return ok
        }
        if (f.isDirectory) return exportDir(j, f, tree, parentId)
        if (f.isFile) {
            val ok = exportFile(j, f, f.name, tree, parentId)
            if (ok && j.move && !f.delete()) j.st.keptOriginals++
            return ok
        }
        j.st.skipped++
        return false
    }

    private fun createDoc(j: Job, tree: Uri, parentId: String, mime: String, name: String): Doc {
        val u = DocumentsContract.createDocument(j.cr, docUri(tree, parentId), mime, name)
            ?: throw IOException("could not create $name")
        val d = Doc(DocumentsContract.getDocumentId(u), name, mime, -1L)
        names(j, tree, parentId)[name] = d
        return d
    }

    private fun exportDir(j: Job, dir: File, tree: Uri, parentId: String): Boolean {
        val map = names(j, tree, parentId)
        val ex = map[dir.name]
        val id = if (ex != null && ex.isDir) ex.id
        else createDoc(j, tree, parentId, Document.MIME_TYPE_DIR,
            if (ex == null) dir.name else uniqueName(dir.name) { map.containsKey(it) }).id
        var allOk = true
        val kids = dir.listFiles()?.sortedBy { it.name } ?: emptyList()
        for (k in kids) {
            j.check()
            try { if (!exportNode(j, k, tree, id)) allOk = false }
            catch (e: Cancelled) { throw e } catch (e: Exception) { j.fail(k.name, e); allOk = false }
        }
        if (j.move && allOk) dir.delete()          // only succeeds when the folder is empty
        return allOk
    }

    private fun exportFile(j: Job, f: File, name: String, tree: Uri, parentId: String): Boolean {
        val map = names(j, tree, parentId)
        val ex = map[name]
        var uri: Uri? = null
        var mode = "w"
        var created: Doc? = null
        if (ex == null) {
            created = createDoc(j, tree, parentId, mimeFor(name), name)
        } else when (j.conflict) {
            Conflict.SKIP -> { j.st.skipped++; return false }
            Conflict.OVERWRITE ->
                if (!ex.isDir) { uri = docUri(tree, ex.id); mode = "wt" }
                else created = createDoc(j, tree, parentId, mimeFor(name), uniqueName(name) { map.containsKey(it) })
            Conflict.BOTH -> created = createDoc(j, tree, parentId, mimeFor(name), uniqueName(name) { map.containsKey(it) })
        }
        if (created != null) uri = docUri(tree, created.id)
        val target = uri ?: throw IOException("no target for $name")
        j.st.current = name
        j.tick(true)
        try {
            j.cr.openOutputStream(target, mode).use { out ->
                if (out == null) throw IOException("cannot write file")
                FileInputStream(f).use { ins -> pump(j, ins, out) }
            }
        } catch (e: Throwable) {
            if (created != null) { deleteDoc(j, target); map.remove(created.name) }   // don't leave a half file
            throw e
        }
        j.st.files++
        return true
    }
}
