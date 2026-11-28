package com.hippo.ehviewer.spider

import okio.Path

/** Owned by SpiderDen's index lock. Retain alternate extensions until their files are removed. */
internal class PageFileIndex {
    private data class Key(val index: Int, val temporary: Boolean)

    private val files = mutableMapOf<Key, LinkedHashSet<Path>>()

    fun refresh(paths: Sequence<Path>) {
        files.clear()
        paths.forEach(::add)
    }

    fun add(path: Path) {
        val key = key(path) ?: return
        files.getOrPut(key) { linkedSetOf() }.add(path)
    }

    fun remove(path: Path) {
        val key = key(path) ?: return
        files[key]?.let {
            it.remove(path)
            if (it.isEmpty()) files.remove(key)
        }
    }

    fun candidates(index: Int, temporary: Boolean) = files[Key(index, temporary)]?.toList().orEmpty()

    fun finalPathsFrom(index: Int): List<Path> = files.filterKeys { !it.temporary && it.index >= index }.values.flatten()

    private fun key(path: Path): Key? {
        val name = path.name
        // Accept page files with a 1-8 digit prefix (00000001.jpg as written by
        // the downloader, plus plain local files like 1.jpg or 00001.jpg)
        val dot = name.indexOf('.')
        if (dot == -1 || dot > MAX_PAGE_DIGITS) return null
        val page = name.take(dot).toIntOrNull()?.takeIf { it > 0 } ?: return null
        return Key(page - 1, name.endsWith(TEMP_SUFFIX))
    }

    private companion object {
        const val MAX_PAGE_DIGITS = 8
    }
}
