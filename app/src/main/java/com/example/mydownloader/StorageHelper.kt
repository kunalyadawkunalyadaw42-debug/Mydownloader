package com.example.mydownloader

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

object StorageHelper {

    data class FinalizedFile(
        val uriString: String,
        val displayPath: String,
        val finalFileName: String,
        val localFilePath: String? = null
    )

    fun getTempFile(context: Context, id: String): File {
        val dir = File(context.filesDir, "downloads_tmp")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "$id.part")
    }

    fun deleteTempFile(path: String?) {
        if (path.isNullOrBlank()) return
        runCatching { File(path).delete() }
    }

    fun hasValidSafFolder(context: Context): Boolean {
        if (AppPreferences.getStorageMode(context) != AppPreferences.STORAGE_SAF) return false
        val uri = AppPreferences.getSafTreeUri(context) ?: return false
        val doc = runCatching { DocumentFile.fromTreeUri(context, uri) }.getOrNull() ?: return false
        return doc.exists() && doc.isDirectory && doc.canWrite()
    }

    fun getSaveLocationLabel(context: Context): String {
        if (AppPreferences.getStorageMode(context) == AppPreferences.STORAGE_SAF) {
            val uri = AppPreferences.getSafTreeUri(context)
            if (uri != null) {
                val doc = runCatching { DocumentFile.fromTreeUri(context, uri) }.getOrNull()
                if (doc != null && doc.exists() && doc.canWrite()) {
                    return "SD Card / Custom: ${doc.name ?: "Selected Folder"}"
                }
            }
        }
        return "Phone Storage (Download/MyDownloader)"
    }

    fun getAvailableSpaceBytes(context: Context): Long {
        if (hasValidSafFolder(context)) {
            val uri = AppPreferences.getSafTreeUri(context)
            if (uri != null) {
                runCatching {
                    val doc = DocumentFile.fromTreeUri(context, uri)
                    val targetUri = doc?.uri ?: uri
                    context.contentResolver.openFileDescriptor(targetUri, "r")?.use { pfd ->
                        val stat = android.system.Os.fstatvfs(pfd.fileDescriptor)
                        return stat.f_bavail * stat.f_frsize
                    }
                }
            }
        }
        return runCatching {
            val target = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                ?: context.filesDir
            val stat = StatFs(target.absolutePath)
            stat.availableBytes
        }.getOrElse {
            val stat = StatFs(context.filesDir.absolutePath)
            stat.availableBytes
        }
    }

    fun finalizeDownload(
        context: Context,
        tempFile: File,
        desiredFileName: String,
        mimeType: String
    ): FinalizedFile {
        val cleanName = FormatUtils.sanitizeFileName(desiredFileName)
        val effectiveMime = FormatUtils.guessMimeType(cleanName, mimeType)

        if (hasValidSafFolder(context)) {
            val treeUri = AppPreferences.getSafTreeUri(context)!!
            val rootDoc = DocumentFile.fromTreeUri(context, treeUri)
            if (rootDoc != null && rootDoc.canWrite()) {
                val uniqueName = resolveUniqueDocName(rootDoc, cleanName)
                val created = rootDoc.createFile(effectiveMime, uniqueName)
                    ?: throw IllegalStateException("Cannot create file in selected folder")
                context.contentResolver.openOutputStream(created.uri)?.use { out ->
                    FileInputStream(tempFile).use { input ->
                        input.copyTo(out, bufferSize = 32 * 1024)
                    }
                } ?: throw IllegalStateException("Cannot open output stream for selected folder")
                tempFile.delete()
                val folderLabel = rootDoc.name ?: "Custom Folder"
                val actualName = created.name ?: uniqueName
                return FinalizedFile(
                    uriString = created.uri.toString(),
                    displayPath = "$folderLabel/$actualName",
                    finalFileName = actualName
                )
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, cleanName)
                put(MediaStore.Downloads.MIME_TYPE, effectiveMime)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/MyDownloader")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Failed to create MediaStore download entry")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(tempFile).use { input ->
                        input.copyTo(out, bufferSize = 32 * 1024)
                    }
                } ?: throw IllegalStateException("Failed to open MediaStore output stream")

                val doneValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(uri, doneValues, null, null)
                tempFile.delete()
                val mediaPath = runCatching {
                    resolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    }
                }.getOrNull()
                if (!mediaPath.isNullOrBlank()) {
                    MediaScannerConnection.scanFile(context, arrayOf(mediaPath), arrayOf(effectiveMime), null)
                }
                return FinalizedFile(
                    uriString = uri.toString(),
                    displayPath = "Download/MyDownloader/$cleanName",
                    finalFileName = cleanName,
                    localFilePath = mediaPath
                )
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
        }

        // Android 8.0 - 9 (API 26 - 28)
        val hasWritePerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED

        val baseDir = if (hasWritePerm) {
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "MyDownloader")
        } else {
            File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "MyDownloader")
        }
        if (!baseDir.exists()) baseDir.mkdirs()

        val destFile = resolveUniqueLocalFile(baseDir, cleanName)
        FileInputStream(tempFile).use { input ->
            FileOutputStream(destFile).use { out ->
                input.copyTo(out, bufferSize = 32 * 1024)
            }
        }
        tempFile.delete()
        MediaScannerConnection.scanFile(
            context,
            arrayOf(destFile.absolutePath),
            arrayOf(effectiveMime),
            null
        )
        val providerUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            destFile
        )
        return FinalizedFile(
            uriString = providerUri.toString(),
            displayPath = "Download/MyDownloader/${destFile.name}",
            finalFileName = destFile.name,
            localFilePath = destFile.absolutePath
        )
    }

    private fun resolveUniqueDocName(parent: DocumentFile, fileName: String): String {
        if (parent.findFile(fileName) == null) return fileName
        val dotIndex = fileName.lastIndexOf('.')
        val base = if (dotIndex > 0) fileName.substring(0, dotIndex) else fileName
        val ext = if (dotIndex > 0) fileName.substring(dotIndex) else ""
        var counter = 1
        while (counter < 1000) {
            val candidate = "$base ($counter)$ext"
            if (parent.findFile(candidate) == null) return candidate
            counter++
        }
        return "${base}_${System.currentTimeMillis()}$ext"
    }

    private fun resolveUniqueLocalFile(dir: File, fileName: String): File {
        var candidate = File(dir, fileName)
        if (!candidate.exists()) return candidate
        val dotIndex = fileName.lastIndexOf('.')
        val base = if (dotIndex > 0) fileName.substring(0, dotIndex) else fileName
        val ext = if (dotIndex > 0) fileName.substring(dotIndex) else ""
        var counter = 1
        while (counter < 1000) {
            candidate = File(dir, "$base ($counter)$ext")
            if (!candidate.exists()) return candidate
            counter++
        }
        return File(dir, "${base}_${System.currentTimeMillis()}$ext")
    }

    fun deleteSavedFile(context: Context, uriString: String?): Boolean {
        if (uriString.isNullOrBlank()) return false
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return false
        return runCatching {
            val doc = DocumentFile.fromSingleUri(context, uri)
            if (doc != null && doc.exists() && doc.delete()) {
                return true
            }
            context.contentResolver.delete(uri, null, null) > 0
        }.getOrDefault(false)
    }

    fun fileExists(context: Context, uriString: String?): Boolean {
        if (uriString.isNullOrBlank()) return false
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return false
        return runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
        }.getOrDefault(false)
    }
}
