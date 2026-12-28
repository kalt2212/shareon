package app.shareon.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Article
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material.icons.outlined.Slideshow
import androidx.compose.material.icons.outlined.TableChart
import androidx.compose.material.icons.outlined.VideoFile
import androidx.compose.ui.graphics.vector.ImageVector
import android.webkit.MimeTypeMap
import java.text.DateFormat
import java.util.Date
import java.util.Locale

object Fmt {
    fun size(b: Long): String {
        if (b < 0) return ""
        if (b < 1024) return "$b B"
        val units = listOf("KB", "MB", "GB", "TB")
        var v = b / 1024.0; var i = 0
        while (v >= 1024 && i < units.lastIndex) { v /= 1024; i++ }
        return String.format(Locale.getDefault(), if (v < 10) "%.1f %s" else "%.0f %s", v, units[i])
    }

    /** Empty when the server gave no date (S3 folders, some FTP listings). */
    fun date(ms: Long): String = if (ms <= 0) "" else
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, Locale.getDefault()).format(Date(ms))
}

fun extensionOf(name: String) = name.substringAfterLast('.', "").lowercase()

fun mimeOf(name: String): String =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(extensionOf(name)) ?: when (extensionOf(name)) {
        "md", "log", "csv", "json", "xml", "txt", "ini", "conf", "yaml", "yml" -> "text/plain"
        else -> "application/octet-stream"
    }

enum class PreviewKind { IMAGE, TEXT, PDF, NONE }

fun previewKind(name: String): PreviewKind = when (extensionOf(name)) {
    "png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif" -> PreviewKind.IMAGE
    "pdf" -> PreviewKind.PDF
    "txt", "md", "log", "csv", "json", "xml", "ini", "conf", "yaml", "yml", "html", "htm", "kt", "java", "py", "js", "ts", "sh", "ps1", "bat", "sql" -> PreviewKind.TEXT
    else -> PreviewKind.NONE
}

/** File types the browser can filter by (ADR-58). Files that fit none show only under «All». */
enum class FileType { PDF, IMAGE, DOCUMENT, SPREADSHEET, VIDEO, AUDIO }

fun fileTypeOf(name: String): FileType? = when (extensionOf(name)) {
    "pdf" -> FileType.PDF
    "png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif" -> FileType.IMAGE
    "doc", "docx", "odt", "rtf", "pages", "txt", "md" -> FileType.DOCUMENT
    "xls", "xlsx", "csv", "ods", "numbers" -> FileType.SPREADSHEET
    "mp4", "mov", "mkv", "avi" -> FileType.VIDEO
    "mp3", "wav", "m4a", "aac", "flac" -> FileType.AUDIO
    else -> null
}

fun iconFor(name: String, isDir: Boolean): ImageVector = when {
    isDir -> Icons.Outlined.Folder
    else -> when (extensionOf(name)) {
        "pdf" -> Icons.Outlined.PictureAsPdf
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif" -> Icons.Outlined.Image
        "mp4", "mov", "mkv", "avi" -> Icons.Outlined.VideoFile
        "mp3", "wav", "m4a", "aac", "flac" -> Icons.Outlined.AudioFile
        "zip", "7z", "rar", "tar", "gz" -> Icons.Outlined.FolderZip
        "xls", "xlsx", "csv", "ods", "numbers" -> Icons.Outlined.TableChart
        "ppt", "pptx", "odp", "key" -> Icons.Outlined.Slideshow
        "doc", "docx", "odt", "rtf", "pages" -> Icons.Outlined.Description
        "txt", "md", "log", "json", "xml" -> Icons.Outlined.Article
        else -> Icons.Outlined.InsertDriveFile
    }
}
