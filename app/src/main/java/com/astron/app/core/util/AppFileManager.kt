package com.astron.app.core.util

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.util.Log
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.content.FileProvider
import com.astron.app.core.model.TransferItem
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class InstalledAppItem(
    val packageName: String,
    val appName: String,
    val apkFile: File,
    val size: Long,
    val icon: Drawable?,
    val versionName: String = "1.0",
    val splitApkFiles: List<File> = emptyList()
) {
    val isSplitBundle: Boolean get() = splitApkFiles.isNotEmpty()
}

object AppFileManager {

    private const val TAG = "AppFileManager"
    private const val COPY_BUFFER_SIZE = 65_536

    fun formatFileSize(bytes: Long): String = NetworkUtils.formatBytes(bytes)

    /**
     * Lists all user-installed applications that can be shared as APK or Split-APK bundles.
     */
    fun getInstalledApps(context: Context): List<InstalledAppItem> {
        val pm = context.packageManager
        val result = mutableListOf<InstalledAppItem>()
        try {
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolvedActivities = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    launcherIntent,
                    PackageManager.ResolveInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcherIntent, 0)
            }
            val seenPackages = HashSet<String>()
            for (resolveInfo in resolvedActivities) {
                val appInfo = resolveInfo.activityInfo?.applicationInfo ?: continue
                val packageName = appInfo.packageName
                if (!seenPackages.add(packageName) || packageName == context.packageName) continue

                val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val isUpdatedSystem = (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                if (!isSystem || isUpdatedSystem) {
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
                        val totalSize = apkFile.length() + splitFiles.sumOf { it.length() }
                        val appName = appInfo.loadLabel(pm).toString()
                        result.add(
                            InstalledAppItem(
                                packageName = packageName,
                                appName = appName,
                                apkFile = apkFile,
                                size = totalSize,
                                icon = try { appInfo.loadIcon(pm) } catch (_: Throwable) { null },
                                versionName = pkgInfo?.versionName ?: "1.0",
                                splitApkFiles = splitFiles
                            )
                        )
                    }
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to query installed applications", e)
        }
        return result.sortedBy { it.appName.lowercase() }
    }

    /**
     * Bundles a base APK and its split config APKs into a single `.apks` ZIP archive so
     * modern Play-delivered split-APK apps install cleanly on the receiving device.
     */
    fun buildSplitApkBundle(
        outputZipFile: File,
        baseApk: File,
        splitApks: List<File>
    ): File {
        outputZipFile.parentFile?.mkdirs()
        if (outputZipFile.exists() && outputZipFile.length() > 0L) {
            return outputZipFile
        }
        val tempFile = File(outputZipFile.parentFile, "${outputZipFile.name}.tmp")
        val usedNames = HashSet<String>()
        ZipOutputStream(BufferedOutputStream(FileOutputStream(tempFile))).use { zos ->
            val filesToPack = buildList {
                add("base.apk" to baseApk)
                splitApks.forEachIndexed { idx, file ->
                    val candidate = file.name.ifBlank { "split_$idx.apk" }
                    val uniqueName = if (usedNames.add(candidate)) candidate else "split_${idx}_$candidate"
                    add(uniqueName to file)
                }
            }
            usedNames.add("base.apk")
            val buffer = ByteArray(COPY_BUFFER_SIZE)
            for ((entryName, source) in filesToPack) {
                if (!source.exists()) continue
                zos.putNextEntry(ZipEntry(entryName).apply { time = source.lastModified() })
                BufferedInputStream(FileInputStream(source)).use { bis ->
                    var read: Int
                    while (bis.read(buffer).also { read = it } != -1) {
                        zos.write(buffer, 0, read)
                    }
                }
                zos.closeEntry()
            }
        }
        if (outputZipFile.exists()) outputZipFile.delete()
        if (!tempFile.renameTo(outputZipFile)) {
            tempFile.copyTo(outputZipFile, overwrite = true)
            tempFile.delete()
        }
        return outputZipFile
    }

    /**
     * Converts an InstalledAppItem into a TransferItem for sending over socket.
     * When [cacheDir] is supplied and the app uses split APKs, packs all splits into `.apks`.
     */
    fun appToTransferItem(app: InstalledAppItem, cacheDir: File? = null): TransferItem {
        val safeBase = app.appName.replace("[^a-zA-Z0-9_.-]".toRegex(), "_")
        if (cacheDir != null && app.isSplitBundle) {
            val exportDir = File(cacheDir, "apks_export")
            val bundleName = "$safeBase-${app.versionName}.apks".replace("[^a-zA-Z0-9_.-]".toRegex(), "_")
            val cachedBundle = File(exportDir, "${app.packageName}-${app.apkFile.lastModified()}.apks")
            val bundled = runCatching {
                buildSplitApkBundle(cachedBundle, app.apkFile, app.splitApkFiles)
            }.getOrNull()
            if (bundled != null && bundled.exists()) {
                return TransferItem(
                    id = "app-${app.packageName}",
                    name = bundleName,
                    size = bundled.length(),
                    mimeType = "application/zip",
                    uriString = Uri.fromFile(bundled).toString(),
                    relativePath = "Apps"
                )
            }
        }
        val safeName = "$safeBase.apk"
        return TransferItem(
            id = "app-${app.packageName}",
            name = safeName,
            size = app.apkFile.length(),
            mimeType = "application/vnd.android.package-archive",
            uriString = Uri.fromFile(app.apkFile).toString(),
            relativePath = "Apps"
        )
    }

    /**
     * Safely opens a received file in the default Android viewer using FileProvider.
     */
    fun openFile(context: Context, file: File) {
        if (!file.exists()) {
            Toast.makeText(context, "File does not exist: ${file.name}", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val authority = "${context.packageName}.fileprovider"
            val uri = FileProvider.getUriForFile(context, authority, file)
            val ext = file.extension.lowercase()
            val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"

            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (e: Throwable) {
            Log.e(TAG, "Cannot open file: ${file.name}", e)
            Toast.makeText(context, "No app available to open this file", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Safely shares a received file to external apps via the Android Sharesheet.
     */
    fun shareFile(context: Context, file: File) {
        if (!file.exists()) return
        try {
            val authority = "${context.packageName}.fileprovider"
            val uri = FileProvider.getUriForFile(context, authority, file)
            val ext = file.extension.lowercase()
            val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"

            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(intent, "Share ${file.name} via")
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
        } catch (e: Throwable) {
            Log.e(TAG, "Cannot share file: ${file.name}", e)
        }
    }

    /**
     * Returns total and free internal storage bytes on the primary volume.
     */
    fun getStorageInfo(): Pair<Long, Long> {
        return try {
            val path = Environment.getDataDirectory()
            val stat = StatFs(path.path)
            val blockSize = stat.blockSizeLong
            val total = stat.blockCountLong * blockSize
            val free = stat.availableBlocksLong * blockSize
            Pair(total, free)
        } catch (_: Throwable) {
            Pair(128L * 1024 * 1024 * 1024, 64L * 1024 * 1024 * 1024)
        }
    }

    /**
     * Opens the system Downloads folder where Astron saves received files.
     */
    fun openDownloadsFolder(context: Context) {
        try {
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val astronFolder = File(downloads, "Astron")
            if (!astronFolder.exists()) astronFolder.mkdirs()

            val authority = "${context.packageName}.fileprovider"
            val uri = FileProvider.getUriForFile(context, authority, astronFolder)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "*/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Throwable) {
            try {
                val intent = Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            } catch (e: Throwable) {
                Toast.makeText(context, "Downloads folder accessed via Files app", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Finds the latest received file in the Astron downloads directory safely.
     */
    fun getLatestReceivedFile(): File? {
        return try {
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val astronFolder = File(downloads, "Astron")
            if (!astronFolder.exists() || !astronFolder.isDirectory) return null
            astronFolder.listFiles()
                ?.filter { it.isFile && !it.name.endsWith(".partial") && !it.name.endsWith(".tmp") }
                ?.maxByOrNull { it.lastModified() }
        } catch (t: Throwable) {
            Log.w(TAG, "Storage access unavailable for latest file check: ${t.message}")
            null
        }
    }
}
