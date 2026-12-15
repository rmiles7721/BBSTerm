package net.shadowscope.bbsterm.transfer

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * Saves downloads where the user can find them:
 *
 * * a folder the user picked in Settings ([folderUri], a document tree), or
 * * Download/BBSTerm (Android 10+, no permission needed), or
 * * on Android 8–9 without a picked folder, the app's own folder
 *   Android/data/net.shadowscope.bbsterm/files/Download.
 *
 * Files are written under a hidden/pending name and only appear once complete;
 * a failed transfer leaves nothing behind.  Existing files are never
 * overwritten: Android adds " (1)" etc. to the name.
 */
class AndroidDownloads(private val context: Context, private val folderUri: String?) : DownloadSink {

    override fun create(name: String, size: Long): SinkFile {
        val tree = folderUri?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
        return when {
            tree != null -> treeFile(tree, name)
            Build.VERSION.SDK_INT >= 29 -> mediaStoreFile(name)
            else -> appFolderFile(name)
        }
    }

    private fun mime(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"

    // ---- Download/BBSTerm via MediaStore (Android 10+) ----

    private fun mediaStoreFile(name: String): SinkFile {
        val cr = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime(name))
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/BBSTerm")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = cr.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: throw IllegalStateException("storage refused the file")
        val out = cr.openOutputStream(uri) ?: throw IllegalStateException("could not open the file")
        val counting = CountingStream(java.io.BufferedOutputStream(out, 65536))
        return object : SinkFile {
            override val out: OutputStream = counting
            override fun commit(): SavedFile {
                cr.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                val finalName = cr.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                } ?: name
                return SavedFile(finalName, counting.count, "Download/BBSTerm", uri.toString())
            }
            override fun abort() { try { cr.delete(uri, null, null) } catch (_: Exception) {} }
        }
    }

    // ---- a folder picked by the user (Storage Access Framework) ----

    private fun treeFile(tree: Uri, name: String): SinkFile {
        val cr = context.contentResolver
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val doc = DocumentsContract.createDocument(cr, parent, mime(name), name)
            ?: throw IllegalStateException("the folder refused the file (was it removed?)")
        val out = cr.openOutputStream(doc) ?: throw IllegalStateException("could not open the file")
        val counting = CountingStream(java.io.BufferedOutputStream(out, 65536))
        return object : SinkFile {
            override val out: OutputStream = counting
            override fun commit(): SavedFile {
                val finalName = cr.query(doc, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                } ?: name
                return SavedFile(finalName, counting.count, folderLabel(tree), doc.toString())
            }
            override fun abort() { try { DocumentsContract.deleteDocument(cr, doc) } catch (_: Exception) {} }
        }
    }

    // ---- Android 8/9 fallback: the app's own external folder ----

    private fun appFolderFile(name: String): SinkFile {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(context.filesDir, "Download")
        dir.mkdirs()
        val target = uniqueFile(dir, name)
        val part = File(dir, ".${target.name}.part")
        val counting = CountingStream(java.io.BufferedOutputStream(FileOutputStream(part), 65536))
        return object : SinkFile {
            override val out: OutputStream = counting
            override fun commit(): SavedFile {
                val t = uniqueFile(dir, target.name)
                if (!part.renameTo(t)) throw IllegalStateException("could not rename the finished file")
                return SavedFile(t.name, counting.count, dir.absolutePath, Uri.fromFile(t).toString())
            }
            override fun abort() { part.delete() }
        }
    }

    companion object {
        fun uniqueFile(dir: File, name: String): File {
            var f = File(dir, name)
            if (!f.exists()) return f
            val base = name.substringBeforeLast('.', name)
            val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
            var i = 1
            while (f.exists()) f = File(dir, "$base (${i++})$ext")
            return f
        }

        /** "primary:Download/BBS" -> "Download/BBS" for display. */
        fun folderLabel(tree: Uri): String = try {
            DocumentsContract.getTreeDocumentId(tree).substringAfter(':').ifBlank { "the chosen folder" }
        } catch (_: Exception) { "the chosen folder" }
    }
}

/** Counts bytes written. */
class CountingStream(private val inner: OutputStream) : OutputStream() {
    var count = 0L; private set
    override fun write(b: Int) { inner.write(b); count++ }
    override fun write(b: ByteArray, off: Int, len: Int) { inner.write(b, off, len); count += len }
    override fun flush() = inner.flush()
    override fun close() = inner.close()
}
