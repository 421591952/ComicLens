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

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import arrow.fx.coroutines.parMapNotNull
import com.ehviewer.core.data.model.asEntity
import com.ehviewer.core.database.model.DownloadArtist
import com.ehviewer.core.database.model.DownloadInfo
import com.ehviewer.core.files.find
import com.ehviewer.core.files.isDirectory
import com.ehviewer.core.files.isFile
import com.ehviewer.core.files.list
import com.ehviewer.core.files.openOutputStream
import com.ehviewer.core.files.openFileDescriptor
import com.ehviewer.core.files.sendTo
import com.ehviewer.core.model.BaseGalleryInfo
import com.ehviewer.core.util.logcat
import com.hippo.ehviewer.EhDB
import com.hippo.ehviewer.client.EhUtils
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
private const val THUMB_PREFIX = "thumb."
private const val THUMB_TARGET_WIDTH = 512

// With dot, same list as Ehviewer_CN_SXJ's GalleryProvider2.SUPPORT_IMAGE_EXTENSIONS
private val IMAGE_EXTENSIONS = arrayOf(".jpg", ".jpeg", ".png", ".gif", ".webp")

private fun Path.isImageFile(): Boolean {
    val lower = name.lowercase()
    return IMAGE_EXTENSIONS.any { lower.endsWith(it) }
}

private fun Path.isThumbFile(): Boolean = name.startsWith(THUMB_PREFIX) && isImageFile()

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
 * Scans the given roots for local comics and imports them in place, without
 * copying any file: every folder that directly contains image files is
 * registered as a finished download. Each comic's folder path is registered as
 * an absolute dirname, so scan roots may live anywhere; plain downloads keep
 * using dirnames relative to the download location (see [downloadDirFor]).
 *
 * Only directory structure is enumerated (file names and counts); image data
 * is decoded solely to shrink the cover of comics that have no thumbnail yet.
 *
 * The stable gid comes from the folder's `.ehviewer` spider info when present
 * (folders downloaded by EhViewer/SXJ keep their original gid and reading
 * progress), otherwise from the folder path relative to its root, so repeated
 * scans are idempotent.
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

    suspend fun scan(roots: Collection<Path>): ScanResult {
        check(mutableState.value == null) { "A scan is already running" }
        mutableState.value = ScanState.Discovering
        try {
            val comics = mutableListOf<Pair<Path, String>>() // album dir to path relative to its root
            for (root in roots) {
                logcat(TAG) { "Scan start: root=$root" }
                fun walk(dir: Path, rel: String) {
                    val children = runCatching { dir.list() }.getOrDefault(emptyList())
                    if (children.any { it.isFile && it.isImageFile() && !it.isThumbFile() }) {
                        comics += dir to rel
                    }
                    for (child in children) {
                        if (child.isDirectory) {
                            walk(child, if (rel.isEmpty()) child.name else "$rel/${child.name}")
                        }
                    }
                }
                walk(root, "")
            }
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
            val children = dir.list()
            val images = children
                .filter { it.isFile && it.isImageFile() && !it.isThumbFile() }
                .sortedBy { naturalOrderKey(it.name) }
            val filePages = images.size
            if (filePages == 0) return null

            val existing = dir.find(SPIDER_INFO_FILENAME)?.let { readCompatFromPath(it) }
            val gid = existing?.gid ?: stableGid(rel)
            val token = existing?.token ?: LOCAL_TOKEN
            if (existing == null) {
                SpiderInfo(gid, LOCAL_TOKEN, filePages).write(dir / SPIDER_INFO_FILENAME)
            }

            val comicInfo = readOrGenerateComicInfo(dir, series = dir.name, pageCount = filePages)

            // Cover: reuse any existing thumb.<ext>; otherwise shrink the first
            // page into thumb.jpg (reading image data only for this purpose)
            val existingThumb = children.firstOrNull { it.isThumbFile() }
            val thumbKey = if (existingThumb != null) {
                "$gid.${existingThumb.name.substringAfterLast('.').lowercase()}"
            } else {
                runCatching { generateThumb(images.first(), dir / "thumb.jpg") }.onFailure { logcat(TAG, it) }
                "$gid.jpg"
            }

            // Comic folder paths are absolute so scan roots may live anywhere;
            // SAF-backed roots without a physical mapping are skipped
            if (!dir.isAbsolute) {
                logcat(TAG) { "Skip non-physical root folder: $dir" }
                return null
            }
            val dirname = dir.toString()

            // SpiderDen resolves the folder from DOWNLOAD_DIRNAME, not from DOWNLOADS
            val registeredDirname = EhDB.getDownloadDirname(gid)
            if (registeredDirname != dirname) {
                EhDB.putDownloadDirname(gid, dirname)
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
                    thumbKey = thumbKey,
                    category = EhUtils.MISC,
                    pages = pages,
                    simpleTags = tags,
                )
                val info = DownloadInfo(galleryInfo.asEntity(), dirname).apply {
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
                if (current.category == 0) {
                    current.category = EhUtils.MISC
                    dirty = true
                }
                if (thumbKey != current.thumbKey) {
                    current.thumbKey = thumbKey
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
                    DownloadManager.notifyDownloadInfoChanged(current)
                }
                if (dirty) current to true else null
            }
        } catch (e: Exception) {
            logcat(TAG, e)
            null
        }
    }

    private suspend fun readOrGenerateComicInfo(dir: Path, series: String, pageCount: Int): ComicInfo {
        val infoFile = dir / COMIC_INFO_FILE
        return readComicInfo(infoFile) ?: ComicInfo(
            series = series,
            alternateSeries = null,
            writer = null,
            penciller = null,
            genre = null,
            web = null,
            pageCount = pageCount,
            languageISO = null,
            characters = null,
            teams = null,
            communityRating = null,
        ).also {
            runCatching { writeComicInfo(it, infoFile) }.onFailure { logcat(TAG, it) }
        }
    }

    /**
     * Shrink [firstPage] into a small [target] (thumb.jpg) with BitmapFactory,
     * reading image data only for cover generation.
     */
    private fun generateThumb(firstPage: Path, target: Path) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        firstPage.openFileDescriptor("r").use { pfd ->
            BitmapFactory.decodeFileDescriptor(pfd.fileDescriptor, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= THUMB_TARGET_WIDTH) sample *= 2
        val bitmap = firstPage.openFileDescriptor("r").use { pfd ->
            BitmapFactory.decodeFileDescriptor(pfd.fileDescriptor, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return
        bitmap.use {
            target.openOutputStream().use { out ->
                it.compress(Bitmap.CompressFormat.JPEG, 85, out)
            }
        }
    }

    private inline fun <T : Bitmap, R> T.use(block: (T) -> R): R = try {
        block(this)
    } finally {
        recycle()
    }
}
