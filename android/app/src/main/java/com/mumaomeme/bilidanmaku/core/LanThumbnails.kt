package com.mumaomeme.bilidanmaku.core

import android.graphics.*
import android.media.MediaMetadataRetriever
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.*
import kotlin.math.sqrt

internal class LanThumbnails(cache: File) {
    private val dir = File(cache, "lan_thumbs")
    private val workers = ThreadPoolExecutor(2, 2, 15, TimeUnit.SECONDS, ArrayBlockingQueue(4),
        ThreadFactory { work -> Thread(work, "library-thumb").apply { isDaemon = true } }
    ).apply { allowCoreThreadTimeOut(true) }

    fun close() { workers.shutdownNow() }

    fun get(item: PhoneIndex.Item): ByteArray? {
        if (!item.hasThumb) return null
        val file = File(dir, item.id + if (item.ext == "xml") ".png" else ".jpg")
        runCatching { cached(file) }.getOrNull()?.let { return it }
        // A stalled platform decoder cannot monopolize a LAN connection or spawn unlimited threads.
        val future = try {
            workers.submit<ByteArray?> {
                val bytes = render(item) ?: return@submit null
                if (!item.unchanged()) return@submit null
                runCatching { store(file, bytes) }
                bytes
            }
        } catch (_: RejectedExecutionException) { return null }
        return try { future.get(2, TimeUnit.SECONDS) }
        catch (_: Exception) { future.cancel(true); null }
    }

    @Synchronized private fun cached(file: File): ByteArray? {
        if (!file.isFile || file.length() !in 1..512_000L) return null
        file.setLastModified(System.currentTimeMillis())
        return file.readBytes()
    }

    @Synchronized private fun store(file: File, bytes: ByteArray) {
        dir.mkdirs()
        val tmp = File.createTempFile("thumb", ".tmp", dir)
        try {
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) return
        } finally { tmp.delete() }
        var size = 0L
        for (entry in dir.listFiles().orEmpty().sortedByDescending { it.lastModified() }) {
            size += entry.length()
            if (size > 32L * 1024 * 1024) entry.delete()
        }
    }

    private fun render(item: PhoneIndex.Item): ByteArray? {
        val bitmap = when (item.ext) {
            "xml" -> waveform(item.file)
            "png" -> recap(item.file)
            "flv", "mp4" -> frame(item.file)
            else -> null
        } ?: return null
        try {
            val scaled = Bitmap.createScaledBitmap(bitmap, 320, 180, true)
            try {
                val out = ByteArrayOutputStream()
                val format = if (item.ext == "xml") Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                return if (scaled.compress(format, 85, out)) out.toByteArray() else null
            } finally { if (scaled !== bitmap) scaled.recycle() }
        } finally { bitmap.recycle() }
    }

    private fun frame(file: File): Bitmap? {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.path)
            fun at(time: Long): Bitmap? {
                val option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                return if (Build.VERSION.SDK_INT >= 27) retriever.getScaledFrameAtTime(time, option, 320, 180)
                    else retriever.getFrameAtTime(time, option)
            }
            return at(1_000_000) ?: at(0)
        } finally { runCatching { retriever.release() } }
    }

    private fun recap(file: File): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true; inSampleSize = 1 }
        BitmapFactory.decodeFile(file.path, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        while (options.outWidth / options.inSampleSize > 640 || options.outHeight / options.inSampleSize > 1080)
            options.inSampleSize *= 2
        options.inJustDecodeBounds = false
        return BitmapFactory.decodeFile(file.path, options)
    }

    private fun waveform(file: File): Bitmap {
        val deadline = System.nanoTime() + 1_450_000_000L
        val bars = density(file) { System.nanoTime() < deadline && !Thread.currentThread().isInterrupted }
        val peak = maxOf(1, bars.maxOrNull() ?: 0)
        val bitmap = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(0xfffff7fa.toInt())
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        bars.forEachIndexed { i, n ->
            val height = sqrt(n.toFloat() / peak)
            val x = 16f + i * 4.5f
            paint.color = if (height > .62f) 0xffe13b72.toInt() else 0xfff595b5.toInt()
            canvas.drawRoundRect(x, 132f - height * 98, x + 3.2f, 135f, 1.6f, 1.6f, paint)
        }
        return bitmap
    }
}
