package net.shadowscope.bbsterm.transfer

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns

/** Files picked with the Android file picker, ready to upload. */
object AndroidUploads {

    fun from(context: Context, uris: List<Uri>): List<UploadFile> = uris.mapNotNull { from(context, it) }

    fun from(context: Context, uri: Uri): UploadFile? {
        val cr = context.contentResolver
        var name: String? = null
        var size = -1L
        var modified = 0L
        try {
            cr.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { if (!c.isNull(it)) name = c.getString(it) }
                    c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }?.let { if (!c.isNull(it)) size = c.getLong(it) }
                    c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED).takeIf { it >= 0 }?.let { if (!c.isNull(it)) modified = c.getLong(it) }
                }
            }
        } catch (_: Exception) {}
        val open = { cr.openInputStream(uri) ?: throw IllegalStateException("the file can't be opened") }
        if (size < 0) {
            // the provider didn't say: count it (the protocols need the size up front)
            size = try { open().use { s -> var n = 0L; val b = ByteArray(65536); while (true) { val k = s.read(b); if (k < 0) break; n += k }; n } }
                   catch (_: Exception) { return null }
        }
        // BBS file names: no spaces or odd characters would be safest, but keep what the user picked
        val clean = Transfer.cleanName(name ?: uri.lastPathSegment ?: "upload.bin")
        return UploadFile(clean, size, modified, open)
    }
}
