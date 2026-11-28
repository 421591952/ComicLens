package com.ehviewer.core.files

import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import java.io.File
import okio.Path
import okio.Path.Companion.toPath

/**
 * Resolve a SAF tree URI into a physical filesystem path, e.g.
 * content://com.android.externalstorage.documents/tree/primary%3AComics
 * → /storage/emulated/0/Comics.
 *
 * Returns null when the document provider does not map to local storage;
 * callers should keep using SAF-backed paths in that case.
 */
fun Uri.toPhysicalFile(): Path? {
    if (scheme != "content") return null
    return runCatching {
        val treeId = DocumentsContract.getTreeDocumentId(this) ?: return@runCatching null
        val parts = treeId.split(':', limit = 2)
        if (parts.size != 2) return@runCatching null
        val volume = parts[0]
        val rel = parts[1]
        val base = when (volume) {
            "primary" -> Environment.getExternalStorageDirectory()
            else -> File("/storage/$volume").takeIf { it.isDirectory } ?: return@runCatching null
        }
        val dir = if (rel.isBlank()) base else File(base, rel)
        if (!dir.isDirectory) return@runCatching null
        dir.absolutePath.toPath()
    }.getOrNull()
}
