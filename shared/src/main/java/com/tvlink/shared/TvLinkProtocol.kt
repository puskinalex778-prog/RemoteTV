package com.tvlink.shared

import android.webkit.MimeTypeMap
import java.util.Locale

object TvLinkProtocol {
    const val UDP_DISCOVERY_PORT = 45890
    const val TCP_CONTROL_PORT = 45891
    const val HTTP_FILE_PORT = 45892
    const val PHONE_CAST_PORT = 45895
    const val PHONE_H264_PORT = 45896

    const val QR_SCHEME = "remotetv://connect"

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
        if (ext == "webp") return "image/webp"
        if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        }
        return "application/octet-stream"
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
