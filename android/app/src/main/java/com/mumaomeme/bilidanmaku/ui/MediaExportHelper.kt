package com.mumaomeme.bilidanmaku.ui

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.io.File

object MediaExportHelper {

    fun generateQrBitmap(content: String, sizePx: Int = 560): Bitmap {
        val hints = mapOf(
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L,
            EncodeHintType.MARGIN to 3,
        )
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val pixels = IntArray(sizePx * sizePx)
        for (y in 0 until sizePx) {
            val rowOffset = y * sizePx
            for (x in 0 until sizePx) {
                pixels[rowOffset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
        }
    }

    fun saveQrBitmapToGallery(context: Context, bitmap: Bitmap): Uri? {
        val filename = "bilibili_login_qr_${System.currentTimeMillis() / 1000}.png"
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/BiliDanmaku")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            return try {
                resolver.openOutputStream(uri)?.use { out ->
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                        throw IllegalStateException("Bitmap PNG compress returned false")
                    }
                } ?: throw IllegalStateException("Unable to open image MediaStore output stream")
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                uri
            } catch (_: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                null
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "BiliDanmaku")
            return runCatching {
                val outFile = LegacyFileExport.write(dir, filename) { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                        "Bitmap PNG compress returned false"
                    }
                }
                MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), arrayOf("image/png"), null)
                Uri.fromFile(outFile)
            }.getOrNull()
        }
    }

    const val FLV_MIME_TYPE = "video/x-flv"
    const val MP4_MIME_TYPE = "video/mp4"
    const val ASS_EXPORT_MIME_TYPE = "application/octet-stream"
    const val ASS_SHARE_MIME_TYPE = "text/x-ssa"

    fun videoMimeType(source: File): String =
        if (source.extension.equals("mp4", ignoreCase = true)) MP4_MIME_TYPE else FLV_MIME_TYPE

    fun exportXmlToDownloads(context: Context, sourceXml: File): String =
        exportToDownloads(context, sourceXml, "application/xml", "BiliDanmaku")

    fun exportAssToDownloads(context: Context, sourceAss: File): String =
        exportToDownloads(context, sourceAss, ASS_EXPORT_MIME_TYPE, "BiliDanmaku")

    fun exportVideoToDownloads(context: Context, sourceVideo: File): String =
        if (videoMimeType(sourceVideo) == MP4_MIME_TYPE) {
            exportToDownloads(context, sourceVideo, MP4_MIME_TYPE, "BiliDanmaku", toGallery = true)
        } else {
            exportToDownloads(context, sourceVideo, FLV_MIME_TYPE, "BiliDanmaku/video")
        }

    fun savePocket(context: Context, files: List<File>): String {
        val session = files.any { it.extension == "json" }
        val folder = "BiliDanmaku/${files.first().parentFile!!.name.replace("片段_", if (session) "场次_" else "片段_")}"
        for (file in files) when (file.extension.lowercase()) {
            "png" -> exportToDownloads(context, file, "image/png", "BiliDanmaku", picture = true)
            "mp4" -> exportToDownloads(context, file, MP4_MIME_TYPE, folder, toGallery = !session)
            "flv" -> exportToDownloads(context, file, FLV_MIME_TYPE, folder)
            "xml" -> exportToDownloads(context, file, "application/xml", folder)
            "json" -> exportToDownloads(context, file, "application/json", folder)
            "ass" -> exportToDownloads(context, file, ASS_EXPORT_MIME_TYPE, folder)
        }
        return if (files.first().extension == "png") "已保存到相册 · BiliDanmaku"
        else "已导出 ${files.size} 个文件 · 相册或下载 / $folder"
    }

    private fun exportToDownloads(
        context: Context,
        source: File,
        mimeType: String,
        subdir: String,
        toGallery: Boolean = false,
        picture: Boolean = false,
    ): String {
        val directory = if (picture) Environment.DIRECTORY_PICTURES else if (toGallery) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_DOWNLOADS
        val relativePath = "$directory/$subdir"
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, source.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$relativePath/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val collection = if (picture) MediaStore.Images.Media.EXTERNAL_CONTENT_URI else if (toGallery) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                else MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val uri = resolver.insert(collection, values) ?: throw IllegalStateException("无法创建导出文件")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    source.inputStream().use { ins ->
                        ins.copyTo(out, 64 * 1024)
                    }
                } ?: throw IllegalStateException("无法写入导出文件")
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                check(resolver.update(uri, values, null, null) == 1) { "无法发布导出文件" }
                val savedName = runCatching {
                    resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    }
                }.getOrNull() ?: source.name
                return "$relativePath/$savedName"
            } catch (err: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw err
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(directory), subdir)
            val dest = LegacyFileExport.copy(source, dir)
            if (toGallery || picture) MediaScannerConnection.scanFile(context, arrayOf(dest.absolutePath), arrayOf(mimeType), null)
            return dest.absolutePath
        }
    }
}
