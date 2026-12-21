package com.boogie.agent

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.ExifInterface
import android.net.Uri
import android.provider.OpenableColumns
import android.text.TextUtils
import android.util.Base64
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import android.os.Build
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.UUID

data class ChatAttachment(
    val id: String,
    val name: String,
    val mimeType: String,
    val localPath: String,
    val sizeBytes: Long,
    val isImage: Boolean
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("mimeType", mimeType)
        put("localPath", localPath)
        put("sizeBytes", sizeBytes)
        put("isImage", isImage)
    }

    companion object {
        fun fromJson(obj: JSONObject): ChatAttachment? {
            val path = obj.optString("localPath", "").trim()
            if (path.isEmpty()) return null
            val mime = obj.optString("mimeType", "application/octet-stream").ifBlank { "application/octet-stream" }
            val name = obj.optString("name", File(path).name).ifBlank { "file" }
            return ChatAttachment(
                id = obj.optString("id", "").ifBlank { UUID.randomUUID().toString() },
                name = name,
                mimeType = mime,
                localPath = path,
                sizeBytes = obj.optLong("sizeBytes", 0L),
                isImage = obj.optBoolean("isImage", mime.startsWith("image/"))
            )
        }
    }
}

object AttachmentManager {
    private const val MAX_RAW_IMPORT_BYTES = 18L * 1024L * 1024L
    private const val MAX_INLINE_BINARY_BYTES = 8L * 1024L * 1024L
    private const val MAX_TEXT_CHARS_CHAT = 42_000
    private const val MAX_TEXT_CHARS_AGENT = 10_000

    private val textExtensions = setOf(
        "txt", "md", "markdown", "log", "csv", "tsv", "json", "jsonl", "xml", "yaml", "yml",
        "toml", "ini", "cfg", "conf", "properties", "env", "html", "htm", "css", "scss",
        "js", "jsx", "ts", "tsx", "py", "kt", "kts", "java", "c", "cpp", "cc", "h", "hpp",
        "cs", "go", "rs", "rb", "php", "sh", "bash", "zsh", "bat", "ps1", "sql", "gradle",
        "dockerfile", "gitignore", "tex", "rtf"
    )

    private fun attachmentsDir(context: Context): File {
        return File(context.applicationContext.filesDir, "attachments").apply { mkdirs() }
    }

    private fun cameraDir(context: Context): File {
        return File(context.applicationContext.cacheDir, "camera").apply { mkdirs() }
    }

    fun cleanupStaleTempCaches(context: Context, maxAgeMs: Long = 2 * 60 * 60 * 1000L) {
        val appCtx = context.applicationContext
        val now = System.currentTimeMillis()
        try {
            File(appCtx.cacheDir, "camera").listFiles()?.forEach { f ->
                if (f.isFile && now - f.lastModified() > maxAgeMs) f.delete()
            }
        } catch (_: Exception) {}
        try {
            appCtx.cacheDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith("assist_crop_") && now - f.lastModified() > maxAgeMs) f.delete()
            }
        } catch (_: Exception) {}
        try {
            File(appCtx.filesDir, "attachments").listFiles()?.forEach { f ->
                if (f.isFile && f.name.endsWith("_raw.tmp") && now - f.lastModified() > maxAgeMs) f.delete()
            }
        } catch (_: Exception) {}
        try {
            File(appCtx.cacheDir, "backup_tmp").listFiles()?.forEach { f ->
                if (f.isFile && now - f.lastModified() > maxAgeMs) f.delete()
            }
        } catch (_: Exception) {}
    }

    private fun readTextPrefix(file: File, maxChars: Int): Pair<String, Boolean> {
        return try {
            file.bufferedReader(Charsets.UTF_8).use { br ->
                val buf = CharArray(4096)
                val sb = StringBuilder(minOf(maxChars + 1, 8192))
                while (sb.length <= maxChars) {
                    val want = minOf(buf.size, maxChars + 1 - sb.length)
                    val n = br.read(buf, 0, want)
                    if (n <= 0) break
                    sb.append(buf, 0, n)
                }
                val truncated = sb.length > maxChars
                if (truncated) sb.setLength(maxChars)
                sb.toString() to truncated
            }
        } catch (_: Throwable) {
            "" to false
        }
    }

    fun createTempCameraTarget(context: Context): Pair<Uri, File> {
        val f = File(cameraDir(context), "cam_${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
        return Pair(uri, f)
    }

    fun formatSize(bytes: Long): String {
        return when {
            bytes < 1024L -> "$bytes Б"
            bytes < 1024L * 1024L -> "${(bytes / 1024L).coerceAtLeast(1)} КБ"
            else -> String.format(Locale.US, "%.1f МБ", bytes / (1024.0 * 1024.0))
        }
    }

    fun isTextLike(mimeType: String, fileName: String): Boolean {
        val m = mimeType.lowercase(Locale.US)
        if (m.startsWith("text/") || m == "application/json" || m == "application/xml" ||
            m == "application/javascript" || m == "application/x-javascript" || m == "application/csv"
        ) return true
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in textExtensions
    }

    fun isInlineBinarySupported(mimeType: String): Boolean {
        val m = mimeType.lowercase(Locale.US)
        return m.startsWith("image/") ||
            m == "application/pdf" ||
            m.startsWith("audio/") ||
            m.startsWith("video/")
    }

    private fun guessMimeType(context: Context, uri: Uri, name: String): String {
        val direct = try { context.contentResolver.getType(uri) } catch (_: Exception) { null }
        if (!direct.isNullOrBlank() && direct != "application/octet-stream") return direct
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext.isNotEmpty()) {
            val mapped = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            if (!mapped.isNullOrBlank()) return mapped
            if (ext in textExtensions) return "text/plain"
        }
        return direct ?: "application/octet-stream"
    }

    private fun queryDisplayName(context: Context, uri: Uri): String {
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val n = c.getString(idx)?.trim().orEmpty()
                        if (n.isNotEmpty()) return n
                    }
                }
            }
        } catch (_: Exception) {}
        return uri.lastPathSegment?.substringAfterLast('/')?.trim()?.ifEmpty { null }
            ?: "file_${System.currentTimeMillis()}"
    }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw.replace(Regex("[^a-zA-Z0-9а-яА-ЯёЁ._\\- ]"), "_").trim()
        return cleaned.take(64).ifEmpty { "file" }
    }

    fun importFromUri(context: Context, uri: Uri): ChatAttachment? {
        return try {
            val origName = queryDisplayName(context, uri)
            val mime = guessMimeType(context, uri, origName)
            val isImg = mime.startsWith("image/")
            val id = UUID.randomUUID().toString()
            val dir = attachmentsDir(context)

            val rawTmp = File(dir, "${id}_raw.tmp")
            try {
                var copied = 0L
                context.contentResolver.openInputStream(uri)?.use { inp ->
                    rawTmp.outputStream().use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = inp.read(buf)
                            if (n <= 0) break
                            copied += n
                            if (copied > MAX_RAW_IMPORT_BYTES) return null
                            out.write(buf, 0, n)
                        }
                    }
                } ?: return null

                if (isImg) {
                    val destName = sanitizeFileName(origName.substringBeforeLast('.') + ".jpg")
                    val dest = File(dir, "${id}_$destName")
                    val savedOk = compressImageFile(rawTmp, dest, maxSide = 1600, quality = 86)
                    if (!savedOk || !dest.exists()) return null
                    ChatAttachment(
                        id = id,
                        name = origName,
                        mimeType = "image/jpeg",
                        localPath = dest.absolutePath,
                        sizeBytes = dest.length(),
                        isImage = true
                    )
                } else {
                    val safe = sanitizeFileName(origName)
                    val dest = File(dir, "${id}_$safe")
                    if (!rawTmp.renameTo(dest)) {
                        rawTmp.copyTo(dest, overwrite = true)
                    }
                    ChatAttachment(
                        id = id,
                        name = origName,
                        mimeType = mime,
                        localPath = dest.absolutePath,
                        sizeBytes = dest.length(),
                        isImage = false
                    )
                }
            } finally {
                if (rawTmp.exists()) rawTmp.delete()
            }
        } catch (_: Exception) {
            null
        }
    }

    fun importCameraFile(context: Context, rawFile: File): ChatAttachment? {
        return try {
            if (!rawFile.exists() || rawFile.length() <= 0L) return null
            val id = UUID.randomUUID().toString()
            val stamp = java.text.SimpleDateFormat("HHmmss", Locale.US).format(java.util.Date())
            val displayName = "Фото_$stamp.jpg"
            val dest = File(attachmentsDir(context), "${id}_$displayName")
            val ok = try {
                compressImageFile(rawFile, dest, maxSide = 1600, quality = 86)
            } finally {
                if (rawFile.exists()) rawFile.delete()
            }
            if (!ok || !dest.exists()) return null
            ChatAttachment(
                id = id,
                name = displayName,
                mimeType = "image/jpeg",
                localPath = dest.absolutePath,
                sizeBytes = dest.length(),
                isImage = true
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun compressImageFile(src: File, dst: File, maxSide: Int, quality: Int): Boolean {
        var bmp: Bitmap? = null
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(src.absolutePath, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return false
            var sample = 1
            while (opts.outWidth / sample > maxSide * 2 || opts.outHeight / sample > maxSide * 2) {
                sample *= 2
            }
            val decOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            var cur = BitmapFactory.decodeFile(src.absolutePath, decOpts) ?: return false
            bmp = cur

            val orient = try {
                ExifInterface(src.absolutePath).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } catch (_: Exception) {
                ExifInterface.ORIENTATION_NORMAL
            }
            val rotDeg = when (orient) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            if (rotDeg != 0f) {
                val m = Matrix().apply { postRotate(rotDeg) }
                val rotated = Bitmap.createBitmap(cur, 0, 0, cur.width, cur.height, m, true)
                if (rotated !== cur) cur.recycle()
                cur = rotated
                bmp = cur
            }

            val maxDim = maxOf(cur.width, cur.height)
            if (maxDim > maxSide) {
                val scale = maxSide.toFloat() / maxDim.toFloat()
                val nw = (cur.width * scale).toInt().coerceAtLeast(1)
                val nh = (cur.height * scale).toInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(cur, nw, nh, true)
                if (scaled !== cur) cur.recycle()
                cur = scaled
                bmp = cur
            }

            val ok = dst.outputStream().use { out ->
                cur.compress(Bitmap.CompressFormat.JPEG, quality, out)
            }
            if (!ok) {
                dst.delete()
                false
            } else true
        } catch (_: Throwable) {
            if (dst.exists()) dst.delete()
            false
        } finally {
            bmp?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    fun loadThumbnail(localPath: String, maxSizePx: Int = 360): Bitmap? {
        return try {
            val f = File(localPath)
            if (!f.exists()) return null
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(localPath, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
            var sample = 1
            while (opts.outWidth / sample > maxSizePx * 2 || opts.outHeight / sample > maxSizePx * 2) {
                sample *= 2
            }
            BitmapFactory.decodeFile(localPath, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (_: Throwable) {
            null
        }
    }

    private fun encodeImageBase64(file: File, maxSide: Int, quality: Int): String? {
        var bmp: Bitmap? = null
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
            if (opts.outMimeType == "image/jpeg" && opts.outWidth <= maxSide && opts.outHeight <= maxSide && file.length() <= 900_000L) {
                return Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
            }
            var sample = 1
            while (opts.outWidth / sample > maxSide * 2 || opts.outHeight / sample > maxSide * 2) {
                sample *= 2
            }
            var cur = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return null
            bmp = cur
            val maxDim = maxOf(cur.width, cur.height)
            if (maxDim > maxSide) {
                val scale = maxSide.toFloat() / maxDim.toFloat()
                val scaled = Bitmap.createScaledBitmap(
                    cur,
                    (cur.width * scale).toInt().coerceAtLeast(1),
                    (cur.height * scale).toInt().coerceAtLeast(1),
                    true
                )
                if (scaled !== cur) cur.recycle()
                cur = scaled
                bmp = cur
            }
            val bos = ByteArrayOutputStream()
            cur.compress(Bitmap.CompressFormat.JPEG, quality, bos)
            Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
        } catch (_: Throwable) {
            null
        } finally {
            bmp?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    fun buildGeminiParts(
        attachments: List<ChatAttachment>,
        includeInlineBinary: Boolean = true
    ): List<JSONObject> {
        val parts = mutableListOf<JSONObject>()
        for (att in attachments) {
            val f = File(att.localPath)
            if (!f.exists()) {
                parts.add(JSONObject().put("text", "[Вложение «${att.name}» недоступно на устройстве]"))
                continue
            }
            if (att.isImage) {
                if (includeInlineBinary) {
                    val b64 = encodeImageBase64(f, maxSide = 1400, quality = 82)
                    if (!b64.isNullOrEmpty()) {
                        parts.add(JSONObject().put("text", "[Изображение: ${att.name}]"))
                        parts.add(JSONObject().put("inlineData", JSONObject().apply {
                            put("mimeType", "image/jpeg")
                            put("data", b64)
                        }))
                        continue
                    }
                }
                parts.add(JSONObject().put("text", "[Ранее прикреплённое изображение: ${att.name}]"))
            } else if (isTextLike(att.mimeType, att.name)) {
                val (rawText, truncated) = readTextPrefix(f, MAX_TEXT_CHARS_CHAT)
                val clipped = if (truncated) "$rawText\n...[обрезано до $MAX_TEXT_CHARS_CHAT симв.]" else rawText
                val ext = att.name.substringAfterLast('.', "").lowercase(Locale.US)
                parts.add(
                    JSONObject().put(
                        "text",
                        "[Прикреплённый файл: ${att.name} (${formatSize(att.sizeBytes)})]\n```$ext\n$clipped\n```"
                    )
                )
            } else if (includeInlineBinary && isInlineBinarySupported(att.mimeType) && f.length() <= MAX_INLINE_BINARY_BYTES) {
                val b64 = try { Base64.encodeToString(f.readBytes(), Base64.NO_WRAP) } catch (_: Throwable) { null }
                if (!b64.isNullOrEmpty()) {
                    parts.add(JSONObject().put("text", "[Прикреплённый документ/медиа: ${att.name} (${att.mimeType})]"))
                    parts.add(JSONObject().put("inlineData", JSONObject().apply {
                        put("mimeType", att.mimeType)
                        put("data", b64)
                    }))
                }
            } else {
                parts.add(
                    JSONObject().put(
                        "text",
                        "[Прикреплённый файл: ${att.name}, тип=${att.mimeType}, размер=${formatSize(att.sizeBytes)} — бинарный формат не поддерживается напрямую]"
                    )
                )
            }
        }
        return parts
    }

    fun buildAgentPayload(attachments: List<ChatAttachment>): Pair<String, List<Pair<String, String>>> {
        val textBuf = StringBuilder()
        val media = mutableListOf<Pair<String, String>>()
        for (att in attachments) {
            val f = File(att.localPath)
            if (!f.exists()) continue
            if (att.isImage && media.size < 3) {
                val b64 = encodeImageBase64(f, maxSide = 1024, quality = 74)
                if (!b64.isNullOrEmpty()) {
                    media.add("image/jpeg" to b64)
                    textBuf.appendLine("- Изображение «${att.name}» (приложено выше как справочное фото)")
                }
            } else if (isTextLike(att.mimeType, att.name)) {
                val (raw, truncated) = readTextPrefix(f, MAX_TEXT_CHARS_AGENT)
                val clipped = if (truncated) "$raw\n...[обрезано]" else raw
                textBuf.appendLine("- Файл «${att.name}» (${formatSize(att.sizeBytes)}):")
                textBuf.appendLine(clipped)
            } else if (att.mimeType.equals("application/pdf", ignoreCase = true) &&
                f.length() <= 4L * 1024L * 1024L &&
                media.size < 3
            ) {
                val b64 = try { Base64.encodeToString(f.readBytes(), Base64.NO_WRAP) } catch (_: Throwable) { null }
                if (!b64.isNullOrEmpty()) {
                    media.add("application/pdf" to b64)
                    textBuf.appendLine("- PDF-документ «${att.name}» (приложен выше)")
                }
            } else {
                textBuf.appendLine("- Файл «${att.name}» (${att.mimeType}, ${formatSize(att.sizeBytes)})")
            }
        }
        return Pair(textBuf.toString().trim(), media)
    }

    fun createGeneratedTextFile(context: Context, rawFileName: String, content: String): ChatAttachment? {
        return try {
            val cleanName = rawFileName.trim().substringAfterLast('/').substringAfterLast('\\').ifBlank { "file.txt" }
            val safe = sanitizeFileName(cleanName)
            val id = UUID.randomUUID().toString()
            val dest = File(attachmentsDir(context), "${id}_$safe")
            dest.writeText(content, Charsets.UTF_8)
            val ext = cleanName.substringAfterLast('.', "").lowercase(Locale.US)
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?: if (ext in textExtensions) "text/plain" else "text/plain"
            ChatAttachment(
                id = id,
                name = cleanName,
                mimeType = mime,
                localPath = dest.absolutePath,
                sizeBytes = dest.length(),
                isImage = false
            )
        } catch (_: Exception) {
            null
        }
    }

    fun createGeneratedImageFile(context: Context, base64Data: String, mimeType: String): ChatAttachment? {
        return try {
            val bytes = Base64.decode(base64Data, Base64.DEFAULT)
            if (bytes.isEmpty()) return null
            val ext = when {
                mimeType.contains("png", ignoreCase = true) -> "png"
                mimeType.contains("webp", ignoreCase = true) -> "webp"
                else -> "jpg"
            }
            val id = UUID.randomUUID().toString()
            val stamp = java.text.SimpleDateFormat("HHmmss", Locale.US).format(java.util.Date())
            val displayName = "Niobi_$stamp.$ext"
            val dest = File(attachmentsDir(context), "${id}_$displayName")
            dest.writeBytes(bytes)
            ChatAttachment(
                id = id,
                name = displayName,
                mimeType = mimeType.ifBlank { "image/$ext" },
                localPath = dest.absolutePath,
                sizeBytes = dest.length(),
                isImage = true
            )
        } catch (_: Exception) {
            null
        }
    }

    fun saveToPublicStorage(context: Context, att: ChatAttachment): String? {
        return try {
            val src = File(att.localPath)
            if (!src.exists()) return null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val folder = if (att.isImage) "${Environment.DIRECTORY_PICTURES}/Niobi" else "${Environment.DIRECTORY_DOWNLOADS}/Niobi"
                val collection = if (att.isImage) {
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                } else {
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI
                }
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, att.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, att.mimeType)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(collection, values) ?: return null
                try {
                    val out = resolver.openOutputStream(uri) ?: throw java.io.IOException("openOutputStream null")
                    out.use { o -> src.inputStream().use { inp -> inp.copyTo(o) } }
                    val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    resolver.update(uri, done, null, null)
                    "$folder/${att.name}"
                } catch (_: Exception) {
                    try { resolver.delete(uri, null, null) } catch (_: Exception) {}
                    null
                }
            } else {
                val baseDir = context.getExternalFilesDir(
                    if (att.isImage) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_DOWNLOADS
                ) ?: context.filesDir
                val outDir = File(baseDir, "Niobi").apply { mkdirs() }
                val dest = File(outDir, sanitizeFileName(att.name))
                src.copyTo(dest, overwrite = true)
                dest.absolutePath
            }
        } catch (_: Exception) {
            null
        }
    }

    fun openAttachment(activity: AppCompatActivity, att: ChatAttachment, pal: ExpressivePalette) {
        val file = File(att.localPath)
        if (!file.exists()) {
            Toast.makeText(activity, "Файл не найден на устройстве", Toast.LENGTH_SHORT).show()
            return
        }
        val d = activity.resources.displayMetrics.density
        val dp: (Int) -> Int = { (it * d).toInt() }

        fun shareFile() {
            try {
                val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = att.mimeType
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, att.name)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                activity.startActivity(Intent.createChooser(share, att.name))
            } catch (_: Exception) {
                Toast.makeText(activity, "Не удалось поделиться файлом", Toast.LENGTH_SHORT).show()
            }
        }

        if (att.isImage) {
            activity.lifecycleScope.launch {
                val bmp = withContext(Dispatchers.IO) { loadThumbnail(att.localPath, maxSizePx = 1400) }
                if (activity.isFinishing || activity.isDestroyed) { bmp?.recycle(); return@launch }
                if (bmp == null) {
                    shareFile()
                    return@launch
                }
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), dp(14), dp(16), dp(14))
                    background = GradientDrawable().apply {
                        setColor(pal.bgSurface)
                        cornerRadius = dp(24).toFloat()
                        setStroke(dp(1), pal.outlineVariant)
                    }
                }
                card.addView(TextView(activity).apply {
                    text = "${att.name} • ${formatSize(att.sizeBytes)}"
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(pal.onSurface)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    setPadding(0, 0, 0, dp(10))
                })
                card.addView(ImageView(activity).apply {
                    setImageBitmap(bmp)
                    adjustViewBounds = true
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    maxHeight = (activity.resources.displayMetrics.heightPixels * 0.62f).toInt()
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                })
                var dlg: AlertDialog? = null
                val btnRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                    setPadding(0, dp(12), 0, 0)
                }
                btnRow.addView(makeActionBtn(activity, "Сохранить", pal.secondaryContainer, pal.onSecondaryContainer, dp) {
                    activity.lifecycleScope.launch {
                        val saved = withContext(Dispatchers.IO) { saveToPublicStorage(activity, att) }
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            Toast.makeText(
                                activity,
                                if (saved != null) "Сохранено: $saved" else "Не удалось сохранить файл",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }.apply {
                    (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
                })
                btnRow.addView(makeActionBtn(activity, "Поделиться", pal.secondaryContainer, pal.onSecondaryContainer, dp) {
                    shareFile()
                }.apply {
                    (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
                })
                btnRow.addView(makeActionBtn(activity, "Закрыть", pal.primary, pal.onPrimary, dp) {
                    dlg?.dismiss()
                })
                card.addView(btnRow)
                val created = AlertDialog.Builder(activity).setView(card).create()
                dlg = created
                created.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                created.show()
            }
            return
        }

        if (isTextLike(att.mimeType, att.name)) {
            activity.lifecycleScope.launch {
                val previewText = withContext(Dispatchers.IO) {
                    val (txt, truncated) = readTextPrefix(file, 30_000)
                    when {
                        txt.isEmpty() && file.length() > 0L -> "Не удалось прочитать текст файла"
                        truncated -> "$txt\n\n... [показаны первые 30 000 симв.]"
                        else -> txt
                    }
                }
                if (activity.isFinishing || activity.isDestroyed) return@launch
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), dp(14), dp(16), dp(14))
                    background = GradientDrawable().apply {
                        setColor(pal.bgSurface)
                        cornerRadius = dp(24).toFloat()
                        setStroke(dp(1), pal.outlineVariant)
                    }
                }
                card.addView(TextView(activity).apply {
                    text = "${att.name} • ${formatSize(att.sizeBytes)}"
                    textSize = 14f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(pal.primary)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    setPadding(0, 0, 0, dp(10))
                })
                val sv = ScrollView(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        (activity.resources.displayMetrics.heightPixels * 0.52f).toInt()
                    )
                    background = GradientDrawable().apply {
                        setColor(pal.surfaceContainer)
                        cornerRadius = dp(16).toFloat()
                    }
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                }
                sv.addView(TextView(activity).apply {
                    text = previewText
                    textSize = 12.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(pal.onSurface)
                    setTextIsSelectable(true)
                })
                card.addView(sv)
                var dlg: AlertDialog? = null
                val btnRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                    setPadding(0, dp(12), 0, 0)
                }
                btnRow.addView(makeActionBtn(activity, "Сохранить", pal.secondaryContainer, pal.onSecondaryContainer, dp) {
                    activity.lifecycleScope.launch {
                        val saved = withContext(Dispatchers.IO) { saveToPublicStorage(activity, att) }
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            Toast.makeText(
                                activity,
                                if (saved != null) "Сохранено: $saved" else "Не удалось сохранить файл",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }.apply {
                    (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
                })
                btnRow.addView(makeActionBtn(activity, "Поделиться", pal.secondaryContainer, pal.onSecondaryContainer, dp) {
                    shareFile()
                }.apply {
                    (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
                })
                btnRow.addView(makeActionBtn(activity, "Закрыть", pal.primary, pal.onPrimary, dp) {
                    dlg?.dismiss()
                })
                card.addView(btnRow)
                val created = AlertDialog.Builder(activity).setView(card).create()
                dlg = created
                created.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                created.show()
            }
            return
        }

        try {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, att.mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(viewIntent)
        } catch (_: Exception) {
            shareFile()
        }
    }

    private fun makeActionBtn(
        ctx: Context,
        label: String,
        bg: Int,
        fg: Int,
        dp: (Int) -> Int,
        onClick: () -> Unit
    ): TextView {
        return TextView(ctx).apply {
            text = label
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(fg)
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = GradientDrawable().apply {
                setColor(bg)
                cornerRadius = dp(18).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { onClick() }
        }
    }
}
