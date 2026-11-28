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
import com.ehviewer.core.database.model.DownloadArtist
import com.ehviewer.core.files.find
import com.ehviewer.core.files.isDirectory
import com.ehviewer.core.files.isFile
import com.ehviewer.core.files.list
import com.ehviewer.core.files.sendTo
import com.ehviewer.core.model.BaseGalleryInfo
import com.ehviewer.core.util.logcat
import com.hippo.ehviewer.EhDB
import com.hippo.ehviewer.spider.COMIC_INFO_FILE
import com.hippo.ehviewer.spider.ComicInfo
import com.hippo.ehviewer.spider.SpiderInfo
import com.hippo.ehviewer.spider.SpiderQueen.Companion.SPIDER_INFO_FILENAME
import com.hippo.ehviewer.spider.readComicInfo
import com.hippo.ehviewer.spider.readCompatFromPath
import com.hippo.ehviewer.spider.toSimpleTags
import com.hippo.ehviewer.spider.write
import com.hippo.ehviewer.spider.writeComicInfo
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okio.Path

private const val TAG = "ComicScanner"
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
            repeat(MAX_DIGITS - (j - i)) { append('0') }
            append(name, i, j)
            i = j
        } else {
            append(c)
            i++
        }
    }
}

private const val MAX_DIGITS = 10

private fun stableGid(relPath: String): Long {
    val digest = MessageDigest.getInstance("SHA-256").digest(relPath.toByteArray(Charsets.UTF_8))
    var result = 0L
    for (i in 0 until 8) result = (result shl 8) or (digest[i].toLong() and 0xFF)
    return result and Long.MAX_VALUE
}

data class ScanResult(val imported: Int, val updated: Int)

sealed interface ScanState {
    data object Discovering : ScanState
    data class Importing(val done: Int, val total: Int) : ScanState
}

/**
 * Scans the scan root (the download location) for local comics and imports them
 * in place, without copying any file: every folder that directly contains image
 * files is registered as a finished download whose [DownloadInfo.downloadDir]
 * is the folder itself (dirname is the path relative to the scan root).
 *
 * Only directory structure is enumerated (file names and counts); image data is
 * never parsed during the scan.
 *
 * The stable gid is derived from the folder's relative path so repeated scans
 * are idempotent, unless the folder carries a `.ehviewer` spider info from a
 * previous EhViewer download, whose original gid/token is adopted so reading
 * progress keeps working. Reading progress itself persists in that file.
 *
 * ComicInfo.xml is the metadata source of truth: series = title, Penciller =
 * author, plus tags. A missing one is generated with the folder name as series.
 *
 * Scan logic is adapted from Ehviewer_CN_SXJ's local album importer (image
 * extension list, natural page ordering) onto EhViewer's own download storage
 * chain (SpiderDen/SpiderInfo).
 */
object ComicScanner {

    private val mutableState = MutableStateFlow<ScanState?>(null)

    /** Non-null while a scan is running, for the downloads page progress bar. */
    val state: StateFlow<ScanState?> = mutableState.asStateFlow()

    suspend fun scan(root: Path): ScanResult {
        check(mutableState.value == null) { "A scan is already running" }
        mutableState.value = ScanState.Discovering
        try {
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

            val done = AtomicInteger()
            val results = comics.parMapNotNull(concurrency = 8) { (dir, rel) ->
                processComic(dir, rel).also {
                    mutableState.value = ScanState.Importing(done.incrementAndGet(), comics.size)
                }
            }
            val newDownloads = results.mapNotNull { it.first }
            val updated = results.count { it.second }
            if (newDownloads.isNotEmpty()) {
                DownloadManager.addDownload(newDownloads)
            }
            logcat(TAG) { "Scan done: ${newDownloads.size} imported, $updated updated" }
            return ScanResult(newDownloads.size, updated)
        } finally {
            mutableState.value = null
        }
    }

    /**
     * @return first: DownloadInfo for a newly imported comic, null otherwise;
     * second: whether an already-imported comic had its metadata refreshed.
     */
    private suspend fun processComic(dir: Path, rel: String): Pair<DownloadInfo, Boolean>? {
        return try {
            val images = dir.list().filter { it.isFile && it.isImageFile() }.sortedBy { naturalOrderKey(it.name) }
            val filePages = images.size
            if (filePages == 0) return null

            val existing = dir.find(SPIDER_INFO_FILENAME)?.let { readCompatFromPath(it) }
            val gid = existing?.gid ?: stableGid(rel)
            val token = existing?.token ?: LOCAL_TOKEN
            if (existing == null) {
                SpiderInfo(gid, LOCAL_TOKEN, filePages).write(dir / SPIDER_INFO_FILENAME)
            }

            // ComicInfo.xml is the metadata source of truth; generate one when missing
            val infoFile = dir / COMIC_INFO_FILE
            val comicInfo = readComicInfo(infoFile) ?: ComicInfo(
                series = dir.name,
                alternateSeries = null,
                writer = null,
                penciller = null,
                genre = null,
                web = null,
                pageCount = filePages,
                languageISO = null,
                characters = null,
                teams = null,
                communityRating = null,
            ).also {
                runCatching { writeComicInfo(it, infoFile) }.onFailure { logcat(TAG, it) }
            }

            // Cover for the download list: copy the first page, never decode it
            if (dir.find(THUMB_NAME) == null) {
                runCatching { images.first() sendTo (dir / THUMB_NAME) }.onFailure { logcat(TAG, it) }
            }

            // SpiderDen resolves the folder from DOWNLOAD_DIRNAME, not from DOWNLOADS
            if (EhDB.getDownloadDirname(gid) == null) {
                EhDB.putDownloadDirname(gid, rel)
            }

            val title = comicInfo.series?.takeIf { it.isNotBlank() } ?: dir.name
            val pages = comicInfo.pageCount.takeIf { it > 0 } ?: filePages
            val artistList = comicInfo.penciller?.let { DownloadArtist.from(gid, it) }.orEmpty()
            val tags = comicInfo.toSimpleTags()

            val current = DownloadManager.getDownloadInfo(gid)
            if (current == null) {
                val galleryInfo = BaseGalleryInfo(
                    gid = gid,
                    token = token,
                    title = title,
                    thumbKey = "$gid.jpg",
                    pages = pages,
                    simpleTags = tags,
                )
                val info = DownloadInfo(galleryInfo.asEntity(), rel).apply {
                    state = DownloadInfo.STATE_FINISH
                    artistInfoList = artistList
                }
                info to false
            } else {
                // Refresh metadata of an already-imported comic
                var dirty = false
                if (title != current.title) {
                    current.title = title
                    dirty = true
                }
                if (pages != current.pages) {
                    current.pages = pages
                    dirty = true
                }
                if (tags != null && tags != current.simpleTags) {
                    current.simpleTags = tags
                    dirty = true
                }
                if (artistList.isNotEmpty() && current.artistInfoList.isEmpty()) {
                    current.artistInfoList = artistList
                    EhDB.putDownloadArtist(gid, artistList)
                    dirty = true
                }
                if (dirty) {
                    EhDB.updateGalleryInfo(listOf(current.galleryInfo))
                }
                if (dirty) current to true else null
            }
        } catch (e: Exception) {
            logcat(TAG, e)
            null
        }
    }
}
