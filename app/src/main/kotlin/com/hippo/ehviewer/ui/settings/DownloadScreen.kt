package com.hippo.ehviewer.ui.settings

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
import android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import arrow.fx.coroutines.parMap
import arrow.fx.coroutines.parMapNotNull
import com.ehviewer.core.database.model.DownloadInfo
import com.ehviewer.core.files.delete
import com.ehviewer.core.files.find
import com.ehviewer.core.files.isDirectory
import com.ehviewer.core.files.list
import com.ehviewer.core.files.metadataOrNull
import com.ehviewer.core.files.mkdirs
import com.ehviewer.core.files.toOkioPath
import com.ehviewer.core.files.toPhysicalFile
import com.ehviewer.core.files.toUri
import com.ehviewer.core.i18n.R
import com.ehviewer.core.model.BaseGalleryInfo
import com.ehviewer.core.model.GalleryInfo
import com.ehviewer.core.util.isAtLeastQ
import com.ehviewer.core.util.isAtLeastR
import com.ehviewer.core.util.launch
import com.ehviewer.core.util.launchIO
import com.ehviewer.core.util.logcat
import com.hippo.ehviewer.EhDB
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.asMutableState
import com.hippo.ehviewer.client.EhEngine.fillGalleryListByApi
import com.hippo.ehviewer.client.EhUrl
import com.hippo.ehviewer.client.parser.GalleryDetailUrlParser
import com.hippo.ehviewer.client.parser.ParserUtils
import com.hippo.ehviewer.download.ComicScanner
import com.hippo.ehviewer.download.DownloadManager
import com.hippo.ehviewer.download.downloadDir
import com.hippo.ehviewer.download.downloadLocation
import com.hippo.ehviewer.download.setDownloadLocation
import com.hippo.ehviewer.spider.COMIC_INFO_FILE
import com.hippo.ehviewer.spider.MIN_SPEED_LEVEL
import com.hippo.ehviewer.spider.SpiderDen
import com.hippo.ehviewer.spider.SpiderQueen.Companion.SPIDER_INFO_FILENAME
import com.hippo.ehviewer.spider.readComicInfo
import com.hippo.ehviewer.spider.readCompatFromPath
import com.hippo.ehviewer.spider.speedLevelToSpeed
import com.hippo.ehviewer.ui.Screen
import com.hippo.ehviewer.ui.keepNoMediaFileStatus
import com.hippo.ehviewer.ui.main.NavigationIcon
import com.hippo.ehviewer.ui.tools.awaitConfirmationOrCancel
import com.hippo.ehviewer.ui.tools.dialog
import com.hippo.ehviewer.util.AppConfig
import com.hippo.ehviewer.util.displayPath
import com.hippo.ehviewer.util.displayString
import com.hippo.ehviewer.util.requestPermission
import com.ramcosta.composedestinations.annotation.Destination
import com.ramcosta.composedestinations.annotation.RootGraph
import com.ramcosta.composedestinations.navigation.DestinationsNavigator
import java.io.File
import kotlin.coroutines.resume
import moe.tarsin.coroutines.runSuspendCatching
import moe.tarsin.snackbar
import moe.tarsin.string
import okio.Path
import okio.Path.Companion.toOkioPath
import splitties.init.appCtx

private const val URI_FLAGS = FLAG_GRANT_READ_URI_PERMISSION or FLAG_GRANT_WRITE_URI_PERMISSION

internal fun File.hasDownloadContents(): Boolean = listFiles()?.any { it.name != ".nomedia" || !it.isFile } == true

@Destination<RootGraph>
@Composable
fun AnimatedVisibilityScope.DownloadScreen(navigator: DestinationsNavigator) = Screen(navigator) {
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    fun launchSnackbar(message: String) = launch { snackbar(message) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(text = stringResource(id = R.string.settings_cl)) },
                navigationIcon = { NavigationIcon() },
                scrollBehavior = scrollBehavior,
            )
        },
    ) { paddingValues ->
        Column(modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection).verticalScroll(rememberScrollState()).padding(paddingValues)) {
            SimpleMenuPreferenceInt(
                title = stringResource(id = R.string.dark_theme),
                entry = com.hippo.ehviewer.R.array.night_mode_entries,
                entryValueRes = com.hippo.ehviewer.R.array.night_mode_values,
                state = Settings.theme.asMutableState(),
            )
            SwitchPreference(
                title = stringResource(id = R.string.black_dark_theme),
                state = Settings.blackDarkTheme.asMutableState(),
            )
            var downloadLocationState by remember { mutableStateOf(runCatching { downloadLocation }.getOrNull()) }
            val cannotGetDownloadLocation = stringResource(id = R.string.settings_download_cant_get_download_location)
            suspend fun saveLocation(path: Path?) {
                val selected = path ?: AppConfig.defaultDownloadDir.toOkioPath()
                check(selected.isDirectory) { "Download location is unavailable" }
                keepNoMediaFileStatus(selected)
                setDownloadLocation(path)
                downloadLocationState = selected
            }
            val selectDownloadDirLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
                treeUri?.run {
                    launchIO {
                        val resolver = contextOf<Context>().contentResolver
                        var addedFlags = 0
                        runSuspendCatching {
                            val document = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
                            val previous = resolver.persistedUriPermissions.firstOrNull { it.uri == treeUri }
                            val read = if (previous?.isReadPermission == true) FLAG_GRANT_READ_URI_PERMISSION else 0
                            val write = if (previous?.isWritePermission == true) FLAG_GRANT_WRITE_URI_PERMISSION else 0
                            resolver.takePersistableUriPermission(treeUri, URI_FLAGS)
                            addedFlags = URI_FLAGS xor (read or write)
                            val writable = resolver.query(document, arrayOf(Document.COLUMN_FLAGS), null, null, null)?.use {
                                it.moveToFirst() && it.getInt(0) and Document.FLAG_DIR_SUPPORTS_CREATE != 0
                            } == true
                            check(writable) { "Download location does not support creating documents" }
                            saveLocation(document.toOkioPath())
                        }.onFailure { failure ->
                            if (addedFlags != 0) {
                                runCatching { resolver.releasePersistableUriPermission(treeUri, addedFlags) }.onFailure { logcat(it) }
                            }
                            logcat(failure)
                            launchSnackbar(cannotGetDownloadLocation)
                        }
                    }
                }
            }
            Preference(
                title = stringResource(id = R.string.settings_download_download_location),
                summary = downloadLocationState?.toUri()?.displayPath,
            ) {
                launchIO {
                    val defaultDownloadDir = AppConfig.defaultDownloadDir
                    val hasDownloads = defaultDownloadDir.hasDownloadContents()
                    val canReset = Settings.snapshot()[Settings.downloadScheme] != null
                    if (hasDownloads || canReset) {
                        val pickNew = dialog { result ->
                            AlertDialog(
                                onDismissRequest = { result.cancel() },
                                title = { Text(stringResource(if (hasDownloads) R.string.waring else R.string.settings_download_download_location)) },
                                text = if (hasDownloads) ({ Text(stringResource(R.string.default_download_dir_not_empty)) }) else null,
                                confirmButton = {
                                    TextButton(onClick = { result.resume(true) }, shapes = ButtonDefaults.shapes()) {
                                        Text(stringResource(R.string.pick_new_download_location))
                                    }
                                },
                                dismissButton = {
                                    TextButton(
                                        onClick = { if (canReset) result.resume(false) else result.cancel() },
                                        shapes = ButtonDefaults.shapes(),
                                    ) {
                                        Text(stringResource(if (canReset) R.string.reset_download_location else android.R.string.cancel))
                                    }
                                },
                            )
                        }
                        if (!pickNew) {
                            runSuspendCatching { saveLocation(null) }.onFailure {
                                logcat(it)
                                launchSnackbar(cannotGetDownloadLocation)
                            }
                            return@launchIO
                        }
                    }
                    try {
                        selectDownloadDirLauncher.launch(null)
                    } catch (_: ActivityNotFoundException) {
                        // Best effort for devices without DocumentsUI
                        if (!isAtLeastQ && requestPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
                            runSuspendCatching {
                                val path = Environment.getExternalStorageDirectory().toOkioPath() / AppConfig.APP_DIRNAME
                                path.mkdirs()
                                saveLocation(path)
                                return@launchIO
                            }.onFailure {
                                logcat(it)
                            }
                        }
                        launchSnackbar(cannotGetDownloadLocation)
                    }
                }
            }
            // ComicLens: scan roots for local comics. Physical folders under
            // "all files access" make scanning fast; SAF-only providers are rejected.
            val scanRootsState by Settings.scanRoots.asMutableState()
            val selectScanRootLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
                treeUri?.run {
                    launchIO {
                        val physical = toPhysicalFile()
                        if (physical == null) {
                            launchSnackbar(string(R.string.scan_root_unsupported))
                        } else {
                            Settings.scanRoots.value = scanRootsState + physical.toString()
                            launchSnackbar(string(R.string.scan_root_added))
                        }
                    }
                }
            }
            val grantAllFilesFirst = stringResource(id = R.string.grant_all_files_first)
            Preference(
                title = stringResource(id = R.string.settings_download_add_scan_dir),
                summary = stringResource(id = R.string.settings_download_add_scan_dir_summary),
            ) {
                launchIO {
                    if (isAtLeastR && !Environment.isExternalStorageManager()) {
                        val context = contextOf<Context>()
                        runCatching {
                            context.startActivity(
                                Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, "package:${context.packageName}".toUri()),
                            )
                        }.onFailure {
                            runCatching { context.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                        }
                        launchSnackbar(grantAllFilesFirst)
                        return@launchIO
                    }
                    try {
                        selectScanRootLauncher.launch(null)
                    } catch (_: ActivityNotFoundException) {
                        launchSnackbar(string(R.string.scan_root_unsupported))
                    }
                }
            }
            scanRootsState.sorted().forEach { root ->
                Preference(title = root) {
                    launchIO {
                        awaitConfirmationOrCancel(confirmText = R.string.delete, title = R.string.remove_scan_dir) {
                            Text(text = root)
                        }
                        Settings.scanRoots.value = scanRootsState - root
                        launchSnackbar(string(R.string.scan_root_removed))
                    }
                }
            }
            SwitchPreference(
                title = stringResource(id = R.string.settings_eh_show_reading_progress),
                summary = stringResource(id = R.string.settings_eh_show_reading_progress_summary),
                state = Settings.showReadingProgress.asMutableState(),
            )
            val mediaScan = Settings.mediaScan.asMutableState()
            SwitchPreference(
                title = stringResource(id = R.string.settings_download_media_scan),
                summary = if (mediaScan.value) stringResource(id = R.string.settings_download_media_scan_summary_on) else stringResource(id = R.string.settings_download_media_scan_summary_off),
                state = mediaScan,
            )
            WorkPreference(
                title = stringResource(id = R.string.settings_download_clean_redundancy),
                summary = stringResource(id = R.string.settings_download_clean_redundancy_summary),
            ) {
                fun isRedundant(file: Path): Boolean {
                    if (!file.isDirectory) return false
                    val name = file.name
                    val gid = name.substringBefore('-').toLongOrNull() ?: return false
                    return name != DownloadManager.getDownloadInfo(gid)?.dirname
                }
                val list = downloadLocation.list().filter(::isRedundant)
                if (list.isNotEmpty()) {
                    awaitConfirmationOrCancel(
                        confirmText = R.string.delete,
                        title = R.string.settings_download_clean_redundancy,
                    ) {
                        LazyColumn {
                            items(list) {
                                Text(it.name, modifier = Modifier.padding(vertical = 8.dp))
                            }
                        }
                    }
                }
                val cnt = list.count { runCatching { it.delete() }.getOrNull() != null }
                launchSnackbar(FINAL_CLEAR_REDUNDANCY_MSG(cnt))
            }
        }
    }
}

private val NO_REDUNDANCY = appCtx.getString(R.string.settings_download_clean_redundancy_no_redundancy)
private val CLEAR_REDUNDANCY_DONE = { cnt: Int -> appCtx.getString(R.string.settings_download_clean_redundancy_done, cnt) }
private val FINAL_CLEAR_REDUNDANCY_MSG = { cnt: Int -> if (cnt == 0) NO_REDUNDANCY else CLEAR_REDUNDANCY_DONE(cnt) }
