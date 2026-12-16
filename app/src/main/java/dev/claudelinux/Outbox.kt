package dev.claudelinux

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Files Claude sends to the phone. Inside Linux the `cc-send` command copies them to /root/outbox;
 * this object lists that folder and [OutboxProvider] lets other apps open or share them.
 */
object Outbox {
    const val GUEST_DIR = "/root/outbox"
    const val INBOX_GUEST_DIR = "/root/inbox"
    const val AUTHORITY = "dev.claudelinux.outbox"

    fun dir(c: Context): File = Transfer.host(c, GUEST_DIR)

    /** Short instructions appended to Claude's system prompt so it knows about attachments and cc-send. */
    val FILES_HINT = """
The user is on an Android phone and can send you files of any kind (images, videos, ZIP archives, documents). Files they attach are saved in /root/inbox/ and their paths appear in the message.
- Images: open them with the Read tool to look at them.
- Videos: you cannot watch a video directly. Use ffmpeg (install it first if missing; see /etc/cc-distro for the package manager) to pull out frames (for example one per second as JPG) or the audio, then Read those.
- ZIP files: unpack into a NEW folder (unzip, or python3 -m zipfile -e) and never over the user's project.
To send the user a file (image, video, ZIP, document, APK, anything), run: /opt/cc/bin/cc-send <path> [more paths]. A folder is zipped automatically. The file then appears in the Outbox on their phone, where they can preview, open, save or share it. Send a file when they ask for one or when it is the natural result of the task, and name it in your reply.
Your replies are shown in a phone chat screen with Markdown formatting, so keep them compact.
""".trimStart()

    fun writeHint(c: Context): Boolean = try {
        val f = File(Linux.rootfs(c), "root/.cc-files.txt")
        f.parentFile?.mkdirs()
        f.writeText(FILES_HINT)
        true
    } catch (_: Exception) { false }

    fun openIntent(f: File, action: String = android.content.Intent.ACTION_VIEW): android.content.Intent {
        val u = uri(f)
        return android.content.Intent(action).apply {
            setDataAndType(u, mime(f.name))
            clipData = android.content.ClipData.newRawUri(f.name, u)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun shareIntent(f: File): android.content.Intent {
        val u = uri(f)
        return android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = mime(f.name)
            putExtra(android.content.Intent.EXTRA_STREAM, u)
            clipData = android.content.ClipData.newRawUri(f.name, u)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /** Regular files only (no folders, no links), newest first. */
    fun list(c: Context): List<File> {
        val d = dir(c)
        return (d.listFiles() ?: emptyArray())
            .filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) }
            .sortedByDescending { it.lastModified() }
    }

    fun count(c: Context): Int = list(c).size

    fun uri(f: File): Uri = Uri.parse("content://$AUTHORITY/" + Uri.encode(f.name))

    fun mime(name: String): String = Transfer.mimeFor(name)
    fun isImage(name: String) = mime(name).startsWith("image/")
    fun isVideo(name: String) = mime(name).startsWith("video/")

    /** A short glyph for files that have no preview. */
    fun glyph(name: String): String {
        val m = mime(name)
        val ext = name.substringAfterLast('.', "").lowercase()
        return when {
            m.startsWith("image/") -> "▣"
            m.startsWith("video/") -> "▶"
            m.startsWith("audio/") -> "♪"
            ext in setOf("zip", "gz", "tgz", "tar", "7z", "rar", "xz") -> "⧉"
            ext == "apk" -> "▦"
            ext == "pdf" -> "▤"
            else -> "▢"
        }
    }
}

/** Read-only provider over the Outbox folder: one level deep, no links, nothing outside the folder. */
class OutboxProvider : ContentProvider() {
    override fun onCreate() = true

    private fun fileFor(uri: Uri): File? {
        val c = context ?: return null
        val name = uri.lastPathSegment ?: return null
        if (name.contains('/') || name == "." || name == "..") return null
        val dir = Outbox.dir(c).canonicalFile
        val f = File(dir, name)
        return try {
            if (f.isFile && f.canonicalFile.parentFile == dir) f else null
        } catch (_: Exception) { null }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        val f = fileFor(uri) ?: return null
        val cols: Array<out String> = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val row = arrayOfNulls<Any?>(cols.size)
        for (k in cols.indices) {
            row[k] = when (cols[k]) {
                OpenableColumns.DISPLAY_NAME -> f.name
                OpenableColumns.SIZE -> f.length()
                else -> null
            }
        }
        return MatrixCursor(Array(cols.size) { cols[it] }).apply { addRow(row) }
    }

    override fun getType(uri: Uri): String? = fileFor(uri)?.let { Outbox.mime(it.name) }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("read-only")
        val f = fileFor(uri) ?: throw FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
