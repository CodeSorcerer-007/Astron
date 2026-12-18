package com.astron.app.core.storage

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.astron.app.core.model.TransferItem
import com.astron.app.core.util.AppFileManager
import com.astron.app.core.util.InstalledAppItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import dagger.hilt.android.qualifiers.ApplicationContext

enum class FileCategory(val displayName: String) {
    RECENT("Recent"),
    PHOTOS("Photos"),
    VIDEOS("Videos"),
    AUDIO("Audio"),
    DOCS("Documents"),
    APKS("Apps"),
    DOWNLOADS("Downloads"),
    LARGE("Large Files")
}

enum class FileSortOrder {
    DATE_DESC,
    DATE_ASC,
    SIZE_DESC,
    SIZE_ASC,
    NAME_ASC
}

data class BrowserFileItem(
    val id: String,
    val name: String,
    val size: Long,
    val mimeType: String,
    val uri: Uri,
    val dateModified: Long,
    val category: FileCategory,
    val isAppPackage: Boolean = false,
    val packageName: String? = null,
    val appVersion: String? = null,
    val splitPaths: List<String> = emptyList()
) {
    val isSplitBundle: Boolean get() = splitPaths.isNotEmpty()

    fun toTransferItem(cacheDir: File? = null): TransferItem {
        if (isAppPackage && cacheDir != null && splitPaths.isNotEmpty() && uri.scheme == "file") {
            val baseFile = uri.path?.let { File(it) }
            if (baseFile != null && baseFile.exists()) {
                val installedItem = InstalledAppItem(
                    packageName = packageName ?: id,
                    appName = name.substringBeforeLast("."),
                    apkFile = baseFile,
                    size = size,
                    icon = null,
                    versionName = appVersion ?: "1.0",
                    splitApkFiles = splitPaths.map { File(it) }.filter { it.exists() }
                )
                return AppFileManager.appToTransferItem(installedItem, cacheDir)
            }
        }
        return TransferItem(
            id = id,
            name = if (isSplitBundle) name.replace(".apks", ".apk") else name,
            size = if (isSplitBundle && uri.scheme == "file") uri.path?.let { File(it).length() } ?: size else size,
            mimeType = if (isSplitBundle) "application/vnd.android.package-archive" else mimeType,
            uri = uri,
            realFilePath = if (uri.scheme == "file") uri.path else null
        )
    }
}

@Singleton
class FileBrowserManager @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "FileBrowserManager"
        private const val LARGE_FILE_THRESHOLD_BYTES = 100 * 1024 * 1024L // 100 MB
        private val DOC_EXTENSIONS = setOf(
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
            "txt", "csv", "md", "json", "xml", "zip", "vcf", "log"
        )
    }

    /**
     * Query files by category with optional search filter and sorting.
     */
    suspend fun loadCategoryFiles(
        category: FileCategory,
        searchQuery: String = "",
        sortOrder: FileSortOrder = FileSortOrder.DATE_DESC
    ): List<BrowserFileItem> = withContext(Dispatchers.IO) {
        val rawList = when (category) {
            FileCategory.RECENT -> queryRecentFiles()
            FileCategory.PHOTOS -> queryImages()
            FileCategory.VIDEOS -> queryVideos()
            FileCategory.AUDIO -> queryAudio()
            FileCategory.DOCS -> queryDocuments()
            FileCategory.APKS -> queryApksAndInstalledApps()
            FileCategory.DOWNLOADS -> queryDownloads()
            FileCategory.LARGE -> queryLargeFiles()
        }

        val filtered = if (searchQuery.isNotBlank()) {
            rawList.filter { it.name.contains(searchQuery, ignoreCase = true) }
        } else {
            rawList
        }

        when (sortOrder) {
            FileSortOrder.DATE_DESC -> filtered.sortedByDescending { it.dateModified }
            FileSortOrder.DATE_ASC -> filtered.sortedBy { it.dateModified }
            FileSortOrder.SIZE_DESC -> filtered.sortedByDescending { it.size }
            FileSortOrder.SIZE_ASC -> filtered.sortedBy { it.size }
            FileSortOrder.NAME_ASC -> filtered.sortedBy { it.name.lowercase() }
        }
    }

    private fun queryImages(): List<BrowserFileItem> {
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.DATE_MODIFIED
        )
        return queryMediaStore(
            contentUri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection = projection,
            category = FileCategory.PHOTOS
        )
    }

    private fun queryVideos(): List<BrowserFileItem> {
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.MIME_TYPE,
            MediaStore.Video.Media.DATE_MODIFIED
        )
        return queryMediaStore(
            contentUri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            projection = projection,
            category = FileCategory.VIDEOS
        )
    }

    private fun queryAudio(): List<BrowserFileItem> {
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.MIME_TYPE,
            MediaStore.Audio.Media.DATE_MODIFIED
        )
        return queryMediaStore(
            contentUri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            projection = projection,
            category = FileCategory.AUDIO
        )
    }

    private fun queryDocuments(): List<BrowserFileItem> {
        val docMimeTypes = arrayOf(
            "application/pdf",
            "application/msword",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.ms-excel",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.ms-powerpoint",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "text/plain",
            "application/zip"
        )
        val selection = "${MediaStore.Files.FileColumns.MIME_TYPE} IN (${docMimeTypes.joinToString { "'$it'" }})"
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.MIME_TYPE,
            MediaStore.Files.FileColumns.DATE_MODIFIED
        )

        val items = mutableListOf<BrowserFileItem>()
        val seenKeys = HashSet<String>()
        queryMediaStore(
            contentUri = MediaStore.Files.getContentUri("external"),
            projection = projection,
            selection = selection,
            category = FileCategory.DOCS
        ).forEach { mediaItem ->
            if (seenKeys.add("${mediaItem.name}:${mediaItem.size}")) {
                items.add(mediaItem)
            }
        }

        // Also scan Astron-owned download directory & readable Download/Documents folders for non-indexed docs
        val candidateRoots = listOfNotNull(
            runCatching { StorageManager(context).getAstronDownloadDirectory() }.getOrNull(),
            runCatching { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) }.getOrNull(),
            runCatching { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS) }.getOrNull()
        )
        collectLocalFiles(
            roots = candidateRoots,
            category = FileCategory.DOCS,
            seenKeys = seenKeys,
            destination = items,
            predicate = { file -> file.extension.lowercase() in DOC_EXTENSIONS }
        )
        return items
    }

    private fun queryDownloads(): List<BrowserFileItem> {
        val items = mutableListOf<BrowserFileItem>()
        val seenKeys = HashSet<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads.MIME_TYPE,
                MediaStore.Downloads.DATE_MODIFIED
            )
            queryMediaStore(
                contentUri = MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection = projection,
                category = FileCategory.DOWNLOADS
            ).forEach { mediaItem ->
                if (seenKeys.add("${mediaItem.name}:${mediaItem.size}")) {
                    items.add(mediaItem)
                }
            }
        }

        val candidateRoots = listOfNotNull(
            runCatching { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) }.getOrNull(),
            runCatching { StorageManager(context).getAstronDownloadDirectory() }.getOrNull()
        )
        collectLocalFiles(
            roots = candidateRoots,
            category = FileCategory.DOWNLOADS,
            seenKeys = seenKeys,
            destination = items
        )
        return items
    }

    private fun collectLocalFiles(
        roots: List<File>,
        category: FileCategory,
        seenKeys: MutableSet<String>,
        destination: MutableList<BrowserFileItem>,
        maxDepth: Int = 2,
        predicate: (File) -> Boolean = { true }
    ) {
        val visitedDirs = HashSet<String>()
        fun scanDir(dir: File, depth: Int) {
            if (depth > maxDepth || !dir.exists() || !dir.isDirectory) return
            val canonical = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
            if (!visitedDirs.add(canonical)) return
            val children = try { dir.listFiles() } catch (_: SecurityException) { null } ?: return
            for (child in children) {
                if (child.name.startsWith(".")) continue
                if (child.isDirectory) {
                    scanDir(child, depth + 1)
                } else if (
                    child.isFile &&
                    !child.name.endsWith(".astron_tmp") &&
                    !child.name.endsWith(".partial") &&
                    child.length() > 0L &&
                    predicate(child) &&
                    seenKeys.add("${child.name}:${child.length()}")
                ) {
                    destination.add(
                        BrowserFileItem(
                            id = child.absolutePath,
                            name = child.name,
                            size = child.length(),
                            mimeType = getMimeType(child.extension),
                            uri = Uri.fromFile(child),
                            dateModified = child.lastModified(),
                            category = category
                        )
                    )
                }
            }
        }
        roots.forEach { scanDir(it, 0) }
    }

    private fun queryLargeFiles(): List<BrowserFileItem> {
        val selection = "${MediaStore.Files.FileColumns.SIZE} >= $LARGE_FILE_THRESHOLD_BYTES"
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.MIME_TYPE,
            MediaStore.Files.FileColumns.DATE_MODIFIED
        )

        return queryMediaStore(
            contentUri = MediaStore.Files.getContentUri("external"),
            projection = projection,
            selection = selection,
            category = FileCategory.LARGE
        )
    }

    private fun queryRecentFiles(): List<BrowserFileItem> {
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.MIME_TYPE,
            MediaStore.Files.FileColumns.DATE_MODIFIED
        )
        return queryMediaStore(
            contentUri = MediaStore.Files.getContentUri("external"),
            projection = projection,
            selection = "${MediaStore.Files.FileColumns.SIZE} > 0",
            sortOrder = "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC",
            category = FileCategory.RECENT,
            maxResults = 50
        )
    }

    private fun queryApksAndInstalledApps(): List<BrowserFileItem> {
        val list = mutableListOf<BrowserFileItem>()
        val pm = context.packageManager

        // 1. Launchable non-system apps (uses <queries> LAUNCHER intent cleanly on Android 11+)
        try {
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolvedActivities = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcherIntent, 0)
            }
            val seenPackages = HashSet<String>()

            for (resolveInfo in resolvedActivities) {
                val appInfo = resolveInfo.activityInfo?.applicationInfo ?: continue
                val packageName = appInfo.packageName
                if (!seenPackages.add(packageName)) continue

                // Exclude system apps unless updated
                val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                    (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
                if (isSystem) continue

                val sourceDir = appInfo.sourceDir ?: continue
                val apkFile = File(sourceDir)
                if (apkFile.exists()) {
                    val pkgInfo = try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
                        } else {
                            @Suppress("DEPRECATION")
                            pm.getPackageInfo(packageName, 0)
                        }
                    } catch (_: Throwable) { null }
                    val splitFiles = appInfo.splitSourceDirs
                        ?.map { File(it) }
                        ?.filter { it.exists() }
                        ?: emptyList()
                    val splitPathList = splitFiles.map { it.absolutePath }
                    val totalSize = apkFile.length() + splitFiles.sumOf { it.length() }
                    val appLabel = pm.getApplicationLabel(appInfo).toString()
                    val versionName = pkgInfo?.versionName ?: "1.0"
                    val isSplit = splitPathList.isNotEmpty()
                    list.add(
                        BrowserFileItem(
                            id = packageName,
                            name = if (isSplit) "$appLabel-$versionName.apks" else "$appLabel-$versionName.apk",
                            size = totalSize,
                            mimeType = if (isSplit) "application/zip" else "application/vnd.android.package-archive",
                            uri = Uri.fromFile(apkFile),
                            dateModified = apkFile.lastModified(),
                            category = FileCategory.APKS,
                            isAppPackage = true,
                            packageName = packageName,
                            appVersion = versionName,
                            splitPaths = splitPathList
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error querying installed apps", e)
        }

        return list
    }

    private fun queryMediaStore(
        contentUri: Uri,
        projection: Array<String>,
        selection: String? = null,
        selectionArgs: Array<String>? = null,
        sortOrder: String? = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC",
        category: FileCategory,
        maxResults: Int = Int.MAX_VALUE
    ): List<BrowserFileItem> {
        val results = mutableListOf<BrowserFileItem>()
        try {
            val cursor: Cursor? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val queryArgs = android.os.Bundle().apply {
                    if (!selection.isNullOrBlank()) {
                        putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                    }
                    if (selectionArgs != null) {
                        putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
                    }
                    if (!sortOrder.isNullOrBlank()) {
                        putString(android.content.ContentResolver.QUERY_ARG_SQL_SORT_ORDER, sortOrder)
                    }
                    if (maxResults in 1 until Int.MAX_VALUE) {
                        putInt(android.content.ContentResolver.QUERY_ARG_LIMIT, maxResults)
                    }
                }
                context.contentResolver.query(contentUri, projection, queryArgs, null)
            } else {
                context.contentResolver.query(
                    contentUri,
                    projection,
                    selection,
                    selectionArgs,
                    sortOrder
                )
            }

            cursor?.use {
                val idCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val mimeCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                val dateCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)

                while (it.moveToNext() && results.size < maxResults) {
                    val id = it.getLong(idCol)
                    val name = it.getString(nameCol) ?: "Unknown"
                    val size = it.getLong(sizeCol)
                    val mime = it.getString(mimeCol) ?: "application/octet-stream"
                    val date = it.getLong(dateCol) * 1000L // convert sec to ms
                    val itemUri = ContentUris.withAppendedId(contentUri, id)

                    if (size > 0) {
                        results.add(
                            BrowserFileItem(
                                id = id.toString(),
                                name = name,
                                size = size,
                                mimeType = mime,
                                uri = itemUri,
                                dateModified = date,
                                category = category
                            )
                        )
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error querying media store: $contentUri", e)
        }
        return results
    }

    suspend fun prepareTransferItems(items: Collection<BrowserFileItem>): List<TransferItem> =
        withContext(Dispatchers.IO) {
            items.map { it.toTransferItem(context.cacheDir) }
        }

    private fun getMimeType(extension: String): String {
        return android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension.lowercase())
            ?: "application/octet-stream"
    }
}
