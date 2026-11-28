/*
 * Copyright 2016 Hippo Seven
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.hippo.ehviewer.download

import arrow.fx.coroutines.parMapNotNull
import com.ehviewer.core.data.model.asEntity
import com.ehviewer.core.database.model.DownloadInfo
import com.ehviewer.core.files.find
import com.ehviewer.core.files.isDirectory
import com.ehviewer.core.files.isFile
import com.ehviewer.core.files.list
import com.ehviewer.core.files.sendTo
import com.ehviewer.core.model.BaseGalleryInfo
import com.ehviewer.core.util.logcat
import com.hippo.ehviewer.spider.SpiderInfo
import com.hippo.ehviewer.spider.SpiderQueen.Companion.SPIDER_INFO_FILENAME
import com.hippo.ehviewer.spider.readCompatFromPath
import com.hippo.ehviewer.spider.write
import java.security.MessageDigest
import okio.Path

private const val TAG = "LocalComicsScanner"

/**
 * Scan the scan root (the download location) for local comics and import them
 * in place, without copying any file: every folder that directly contains image
 * files is registered as a finished download whose [DownloadInfo.downloadDir]
 * is the folder itself (dirname is the path relative to the scan root).
 *
 * Only directory structure is enumerated (file names and counts); image data is
 * never parsed during the scan.
 *
 * The stable gid is derived from the folder's relative path so repeated scans
 * are idempotent, and reading progress persists in the comic folder's
 * `.spiderinfo` file, which is only written when missing.
 *
 * The scan logic is adapted from Ehviewer_CN_SXJ's local album importer
 * (image extension list and natural page ordering) onto EhViewer's own
 * download storage chain (SpiderDen/SpiderInfo).
 */

private const val LOCAL_TOKEN = "local"
private const val THUMB_NAME = "thumb.jpg"

// With dot, same list as Ehviewer_CN_SXJ's GalleryProvider2.SUPPORT_IMAGE_EXTENSIONS
private val IMAGE_EXTENSIONS = arrayOf(".jpg", ".jpeg", ".png", ".gif", ".webp")

private fun Path.isImageFile(): Boolean {
    val lower = name.lowercase()
    return IMAGE_EXTENSIONS.any { lower.endsWith(it) }
}

private fun naturalOrderKey(name: String): String = buildString {
    var i = 0
    while (i < name.length) {
        val c = name[i]
        if (c.isDigit()) {
            // Pad digit runs so that "2" sorts before "10"
            var j = i
            while (j < name.length && name[j].isDigit()) j++
            appendZeroes(MAX_DIGITS - (j - i))
            append(name, i, j)
            i = j
        } else {
            append(c)
            i++
        }
    }
}

private const val MAX_DIGITS = 10

private fun StringBuilder.appendZeroes(count: Int) {
    repeat(count.coerceAtLeast(0)) { append('0') }
}

private fun stableGid(relPath: String): Long {
    val digest = MessageDigest.getInstance("SHA-256").digest(relPath.toByteArray(Charsets.UTF_8))
    var result = 0L
    for (i in 0 until 8) result = (result shl 8) or (digest[i].toLong() and 0xFF)
    return result and Long.MAX_VALUE
}

/**
 * Scan [root] recursively and import newly found comics. Returns the number of
 * newly imported comics.
 */
suspend fun scanLocalComics(root: Path): Int {
    logcat(TAG) { "Scan start: root=$root" }
    val comics = mutableListOf<Pair<Path, String>>() // album dir to path relative to root
    fun walk(dir: Path, rel: String) {
        val children = runCatching { dir.list() }.getOrDefault(emptyList())
        if (children.any { it.isFile && it.isImageFile() }) {
            comics += dir to rel
        }
        for (child in children) {
            if (child.isDirectory) {
                walk(child, if (rel.isEmpty()) child.name else "$rel/${child.name}")
            }
        }
    }
    walk(root, "")
    logcat(TAG) { "Walk done: ${comics.size} comic folders found" }

    val newDownloads = comics.parMapNotNull(concurrency = 8) { (dir, rel) ->
        try {
            val images = dir.list().filter { it.isFile && it.isImageFile() }.sortedBy { naturalOrderKey(it.name) }
            val pages = images.size
            if (pages == 0) return@parMapNotNull null

            // Folders downloaded by EhViewer/SXJ already carry a .spiderinfo with the
            // original gid/token; adopting it keeps those comics fully compatible
            // (reading, progress). Fresh folders get a stable gid from their path.
            val existing = dir.find(SPIDER_INFO_FILENAME)?.let { readCompatFromPath(it) }
            val gid = existing?.gid ?: stableGid(rel)
            val token = existing?.token ?: LOCAL_TOKEN
            if (existing == null) {
                SpiderInfo(gid, LOCAL_TOKEN, pages).write(dir / SPIDER_INFO_FILENAME)
            }

            // Cover for the download list: copy the first page, never decode it
            if (dir.find(THUMB_NAME) == null) {
                runCatching { images.first() sendTo (dir / THUMB_NAME) }.onFailure { logcat(TAG, it) }
            }

            val galleryInfo = BaseGalleryInfo(
                gid = gid,
                token = token,
                title = dir.name,
                thumbKey = "$gid.jpg",
                pages = existing?.pages?.takeIf { it > 0 } ?: pages,
            )
            DownloadInfo(galleryInfo.asEntity(), rel).apply {
                state = DownloadInfo.STATE_FINISH
            }
        } catch (e: Exception) {
            logcat(TAG, e)
            null
        }
    }
    if (newDownloads.isNotEmpty()) {
        DownloadManager.addDownload(newDownloads)
    }
    logcat(TAG) { "Scan done: ${newDownloads.size} imported" }
    return newDownloads.size
}
