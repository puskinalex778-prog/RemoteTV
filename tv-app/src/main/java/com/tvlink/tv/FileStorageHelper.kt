package com.tvlink.tv

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

data class StoredFileInfo(
    val name: String,
    val size: Long,
    val lastModified: Long,
    val mimeType: String,
    val contentUri: Uri?,
    val file: File?
)

object FileStorageHelper {

    private const val SUBFOLDER = "TV-Link"

    fun sanitizeFileName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        val cleaned = base.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
        return cleaned.ifBlank { "file_${System.currentTimeMillis()}" }
    }

    fun guessMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext == "apk") return "application/vnd.android.package-archive"
        if (ext == "m3u" || ext == "m3u8") return "audio/x-mpegurl"
        if (ext == "mkv") return "video/x-matroska"
        if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        }
        return "application/octet-stream"
    }

    private fun getLegacyDir(context: Context): File {
        val publicDownloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val publicTarget = File(publicDownloads, SUBFOLDER)
        if (publicTarget.exists() || publicTarget.mkdirs()) {
            if (publicTarget.canWrite()) return publicTarget
        }
        val fallback = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, SUBFOLDER)
        if (!fallback.exists()) fallback.mkdirs()
        return fallback
    }

    data class WriteSession(
        val finalName: String,
        val outputStream: OutputStream,
        val finish: (Boolean) -> Unit
    )

    fun openForWrite(context: Context, requestedName: String): WriteSession {
        val safeName = sanitizeFileName(requestedName)
        val mime = guessMimeType(safeName)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$SUBFOLDER/")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                val os = resolver.openOutputStream(uri)
                if (os != null) {
                    // Query actual display name assigned by MediaStore (handles duplicates automatically)
                    val assignedName = queryDisplayName(context, uri) ?: safeName
                    return WriteSession(
                        finalName = assignedName,
                        outputStream = os,
                        finish = { success ->
                            try {
                                os.flush()
                                os.close()
                            } catch (_: Exception) {
                            }
                            if (success) {
                                val done = ContentValues().apply {
                                    put(MediaStore.Downloads.IS_PENDING, 0)
                                }
                                try {
                                    resolver.update(uri, done, null, null)
                                } catch (_: Exception) {
                                }
                            } else {
                                try {
                                    resolver.delete(uri, null, null)
                                } catch (_: Exception) {
                                }
                            }
                        }
                    )
                } else {
                    try {
                        resolver.delete(uri, null, null)
                    } catch (_: Exception) {
                    }
                }
            }
        }

        // Legacy / fallback file write
        val dir = getLegacyDir(context)
        var target = File(dir, safeName)
        if (target.exists()) {
            val dot = safeName.lastIndexOf('.')
            val stem = if (dot > 0) safeName.substring(0, dot) else safeName
            val ext = if (dot > 0) safeName.substring(dot) else ""
            var idx = 1
            while (target.exists() && idx < 1000) {
                target = File(dir, "${stem}_$idx$ext")
                idx++
            }
        }
        val fos = FileOutputStream(target)
        return WriteSession(
            finalName = target.name,
            outputStream = fos,
            finish = { success ->
                try {
                    fos.flush()
                    fos.close()
                } catch (_: Exception) {
                }
                if (success) {
                    try {
                        MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), null, null)
                    } catch (_: Exception) {
                    }
                } else {
                    try {
                        target.delete()
                    } catch (_: Exception) {
                    }
                }
            }
        )
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun listFiles(context: Context): List<StoredFileInfo> {
        val result = mutableListOf<StoredFileInfo>()
        val seenNames = HashSet<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val projection = arrayOf(
                    MediaStore.Downloads._ID,
                    MediaStore.Downloads.DISPLAY_NAME,
                    MediaStore.Downloads.SIZE,
                    MediaStore.Downloads.DATE_MODIFIED,
                    MediaStore.Downloads.MIME_TYPE,
                    MediaStore.Downloads.RELATIVE_PATH
                )
                val selection = "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?"
                val selectionArgs = arrayOf("%$SUBFOLDER%")
                val sortOrder = "${MediaStore.Downloads.DATE_MODIFIED} DESC"
                context.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    sortOrder
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
                    val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.SIZE)
                    val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DATE_MODIFIED)
                    val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.MIME_TYPE)
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idCol)
                        val name = cursor.getString(nameCol) ?: continue
                        val size = cursor.getLong(sizeCol)
                        val mod = cursor.getLong(dateCol) * 1000L
                        val mime = cursor.getString(mimeCol) ?: guessMimeType(name)
                        val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                        if (seenNames.add(name)) {
                            result.add(StoredFileInfo(name, size, mod, mime, uri, null))
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        // Also check legacy / app folder
        try {
            val dir = getLegacyDir(context)
            dir.listFiles()
                ?.filter { it.isFile }
                ?.sortedByDescending { it.lastModified() }
                ?.forEach { file ->
                    if (seenNames.add(file.name)) {
                        result.add(
                            StoredFileInfo(
                                name = file.name,
                                size = file.length(),
                                lastModified = file.lastModified(),
                                mimeType = guessMimeType(file.name),
                                contentUri = null,
                                file = file
                            )
                        )
                    }
                }
        } catch (_: Exception) {
        }

        return result.sortedByDescending { it.lastModified }
    }

    fun findFile(context: Context, name: String): StoredFileInfo? {
        val safe = sanitizeFileName(name)
        return listFiles(context).firstOrNull { it.name == safe || it.name == name }
    }

    fun openInputStream(context: Context, info: StoredFileInfo): InputStream? {
        return try {
            when {
                info.contentUri != null -> context.contentResolver.openInputStream(info.contentUri)
                info.file != null && info.file.exists() -> FileInputStream(info.file)
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun deleteFile(context: Context, name: String): Boolean {
        val info = findFile(context, name) ?: return false
        return try {
            when {
                info.contentUri != null -> context.contentResolver.delete(info.contentUri, null, null) > 0
                info.file != null -> info.file.delete()
                else -> false
            }
        } catch (_: Exception) {
            false
        }
    }

    fun openFileOnTv(context: Context, name: String): Boolean {
        val info = findFile(context, name) ?: return false
        return try {
            val uri: Uri = when {
                info.contentUri != null -> info.contentUri
                info.file != null -> FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    info.file
                )
                else -> return false
            }
            val mime = guessMimeType(info.name)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun formatSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes Б"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f КБ", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f МБ", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f ГБ", gb)
    }
}
