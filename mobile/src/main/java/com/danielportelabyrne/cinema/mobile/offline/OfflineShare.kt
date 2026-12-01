package com.danielportelabyrne.cinema.mobile.offline

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException

class OfflineShareProvider : FileProvider() {
    override fun getType(uri: Uri): String? =
        VideoContainer.entries.firstOrNull { it.extension == uri.getQueryParameter("container") }?.mimeType
            ?: super.getType(uri)
}

internal class OfflineShare private constructor(
    private val file: File,
    private val uri: Uri,
    val filename: String,
    private val format: VideoContainer,
) {
    val exceedsWhatsAppLimit: Boolean get() = file.length() > 2_000_000_000L
    val containerKnown: Boolean get() = format != VideoContainer.UNKNOWN

    fun shareIntent(context: Context): Intent {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = format.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newUri(context.contentResolver, filename, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "Share download")
    }

    // On Android 8 and 9 the system picker grants access to the selected file without storage permission.
    fun createDocumentIntent(): Intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = format.mimeType
        putExtra(Intent.EXTRA_TITLE, filename)
        putExtra(DocumentsContract.EXTRA_INITIAL_URI,
            DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download"))
    }

    @RequiresApi(29)
    fun exportToDownloads(context: Context) {
        val resolver = context.contentResolver
        val target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, filename)
            put(MediaStore.Downloads.MIME_TYPE, format.mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }) ?: throw IOException("Couldn't create the Download")
        var done = false
        try {
            copyTo(context, target)
            done = resolver.update(target, ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }, null, null) == 1
            if (!done) throw IOException("Couldn't publish the Download")
        } finally {
            if (!done) resolver.delete(target, null, null)
        }
    }

    private fun copyTo(context: Context, target: Uri) {
        file.inputStream().use { input ->
            val output = context.contentResolver.openOutputStream(target)
                ?: throw IOException("Couldn't open the export")
            output.use { input.copyTo(it, bufferSize = 128 * 1024) }
        }
    }

    companion object {
        fun from(context: Context, copy: OfflineCopy): OfflineShare {
            val file = File(copy.file)
            if (!copy.complete || !file.isFile || file.length() == 0L) throw IOException("Download unavailable")
            val format = VideoContainer.detect(file)
            val filename = shareFilename(copy.name, copy.subtitle, format)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.offline", file, filename)
                .buildUpon().appendQueryParameter("container", format.extension).build()
            return OfflineShare(file, uri, filename, format)
        }

        fun exportToDocument(context: Context, copy: OfflineCopy?, target: Uri) {
            var done = false
            try {
                from(context, copy ?: throw IOException("Download unavailable")).copyTo(context, target)
                done = true
            } finally {
                if (!done) runCatching { DocumentsContract.deleteDocument(context.contentResolver, target) }
            }
        }
    }
}

private val episodeSubtitle = Regex("""^S(\d+)\s*E(\d+)(?:\s*·\s*(.*))?$""")
private val unsafeFilename = Regex("""[\p{Cc}\p{Cf}<>:"/\\|?*]""")
private val whitespace = Regex("""\s+""")

internal fun shareFilename(title: String, subtitle: String?, format: VideoContainer): String {
    fun clean(text: String) = text.replace(unsafeFilename, " ").replace(whitespace, " ").trim(' ', '.')
    // Bound the UTF-8 filename length and leave room for episode numbers even with long titles.
    fun trimTo(text: String, length: Int) = text.take(length).trimEnd { it == ' ' || it == '.' || it.isHighSurrogate() }

    val name = clean(title).ifBlank { "Cinema download" }
    val episode = subtitle?.let(episodeSubtitle::matchEntire)
    val stem = if (episode != null) {
        val (season, number, episodeName) = episode.destructured
        val code = "S${season.padStart(2, '0')}E${number.padStart(2, '0')}"
        val prefix = "${trimTo(name, 54)} - $code"
        val detail = trimTo(clean(episodeName), (78 - prefix.length - 3).coerceAtLeast(0))
        if (detail.isBlank()) prefix else "$prefix - $detail"
    } else {
        val year = subtitle?.takeIf { it.length == 4 && it.all(Char::isDigit) }
        if (year == null) trimTo(name, 78) else "${trimTo(name, 71)} ($year)"
    }
    return "$stem.${format.extension}"
}
