package com.mumaomeme.bilidanmaku.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class VectorEmoteDrawPath(
    val rgb: Int,
    val alpha: Int,
    val dx: Int,
    val dy: Int,
    val path: String,
)

data class VectorEmoteAsset(
    val width: Int,
    val height: Int,
    val drawings: List<VectorEmoteDrawPath>,
)

object AssEmoteRenderer {
    const val DEFAULT_EMOTE_SIZE = 52
    const val MAX_EMOTE_COLORS = 36
    const val MAX_EMOTE_BYTES = 2 * 1024 * 1024
    const val MAX_UNIQUE_EMOTES_PER_EXPORT = 120

    fun isAllowedEmoteUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
        if (scheme != "https") return false
        val host = uri.host?.lowercase(Locale.US) ?: return false
        return host == "hdslb.com" || host.endsWith(".hdslb.com")
    }

    /**
     * Quantizes ARGB_8888 pixels into at most [maxColors] representative RGBA colors and
     * merges contiguous horizontal pixel runs per scanline into ASS `\p1` vector drawings.
     */
    fun encodeRgbaToVectorEmote(
        pixels: IntArray,
        width: Int,
        height: Int,
        maxColors: Int = MAX_EMOTE_COLORS,
    ): VectorEmoteAsset {
        if (width <= 0 || height <= 0 || pixels.size < width * height) {
            return VectorEmoteAsset(width = max(0, width) + 4, height = max(0, height), drawings = emptyList())
        }

        val total = width * height
        val bucketStats = HashMap<Int, BucketAccumulator>()
        val pixelBucketKey = IntArray(total) { -1 }

        for (i in 0 until total) {
            val argb = pixels[i]
            val a = (argb ushr 24) and 0xFF
            if (a < 24) continue
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF

            val key = ((r shr 4) shl 11) or ((g shr 4) shl 7) or ((b shr 4) shl 3) or (a shr 5)
            pixelBucketKey[i] = key
            val acc = bucketStats.getOrPut(key) { BucketAccumulator(key) }
            acc.sumR += r
            acc.sumG += g
            acc.sumB += b
            acc.sumA += a
            acc.count += 1
        }

        if (bucketStats.isEmpty()) {
            return VectorEmoteAsset(width = width + 4, height = height, drawings = emptyList())
        }

        val sortedBuckets = bucketStats.values.sortedByDescending { it.count }
        val paletteLimit = maxColors.coerceIn(1, 64)
        val paletteBuckets = sortedBuckets.take(paletteLimit)
        val paletteColors = Array(paletteBuckets.size) { idx ->
            val b = paletteBuckets[idx]
            PaletteColor(
                r = (b.sumR / b.count).toInt().coerceIn(0, 255),
                g = (b.sumG / b.count).toInt().coerceIn(0, 255),
                b = (b.sumB / b.count).toInt().coerceIn(0, 255),
                a = (b.sumA / b.count).toInt().coerceIn(0, 255),
            )
        }

        val bucketToPalette = HashMap<Int, Int>(sortedBuckets.size)
        for (idx in paletteBuckets.indices) {
            bucketToPalette[paletteBuckets[idx].key] = idx
        }
        for (idx in paletteBuckets.size until sortedBuckets.size) {
            val extra = sortedBuckets[idx]
            val er = (extra.sumR / extra.count).toInt()
            val eg = (extra.sumG / extra.count).toInt()
            val eb = (extra.sumB / extra.count).toInt()
            val ea = (extra.sumA / extra.count).toInt()
            var bestIdx = 0
            var bestDist = Long.MAX_VALUE
            for (pIdx in paletteColors.indices) {
                val p = paletteColors[pIdx]
                val dr = (er - p.r).toLong()
                val dg = (eg - p.g).toLong()
                val db = (eb - p.b).toLong()
                val da = (ea - p.a).toLong()
                val dist = dr * dr + dg * dg + db * db + da * da
                if (dist < bestDist) {
                    bestDist = dist
                    bestIdx = pIdx
                }
            }
            bucketToPalette[extra.key] = bestIdx
        }

        val runsByColor = Array(paletteColors.size) { ArrayList<PixelRun>() }
        for (y in 0 until height) {
            val rowStart = y * width
            var x = 0
            while (x < width) {
                val key = pixelBucketKey[rowStart + x]
                if (key < 0) {
                    x += 1
                    continue
                }
                val pIdx = bucketToPalette[key]!!
                var x1 = x + 1
                while (x1 < width) {
                    val nextKey = pixelBucketKey[rowStart + x1]
                    if (nextKey < 0 || bucketToPalette[nextKey] != pIdx) break
                    x1 += 1
                }
                runsByColor[pIdx].add(PixelRun(x, y, x1, y + 1))
                x = x1
            }
        }

        val drawings = ArrayList<VectorEmoteDrawPath>(paletteColors.size)
        for (pIdx in paletteColors.indices) {
            val rects = runsByColor[pIdx]
            if (rects.isEmpty()) continue
            var left = Int.MAX_VALUE
            var top = Int.MAX_VALUE
            for (r in rects) {
                if (r.x0 < left) left = r.x0
                if (r.y0 < top) top = r.y0
            }
            val sb = StringBuilder(rects.size * 24)
            for (i in rects.indices) {
                val rect = rects[i]
                if (i > 0) sb.append(' ')
                val rx0 = rect.x0 - left
                val rx1 = rect.x1 - left
                val ry0 = rect.y0 - top
                val ry1 = rect.y1 - top
                sb.append("m ").append(rx0).append(' ').append(ry0)
                    .append(" l ").append(rx1).append(' ').append(ry0)
                    .append(' ').append(rx1).append(' ').append(ry1)
                    .append(' ').append(rx0).append(' ').append(ry1)
                    .append(' ').append(rx0).append(' ').append(ry0)
            }
            val color = paletteColors[pIdx]
            val rgb = (color.r shl 16) or (color.g shl 8) or color.b
            val assAlpha = (255 - color.a).coerceIn(0, 255)
            drawings.add(
                VectorEmoteDrawPath(
                    rgb = rgb,
                    alpha = assAlpha,
                    dx = left,
                    dy = top,
                    path = sb.toString(),
                )
            )
        }

        return VectorEmoteAsset(width = width + 4, height = height, drawings = drawings)
    }

    private class BucketAccumulator(val key: Int) {
        var sumR: Long = 0L
        var sumG: Long = 0L
        var sumB: Long = 0L
        var sumA: Long = 0L
        var count: Int = 0
    }

    private data class PaletteColor(val r: Int, val g: Int, val b: Int, val a: Int)
    private data class PixelRun(val x0: Int, val y0: Int, val x1: Int, val y1: Int)
}

class AndroidEmoteFetcher(
    cacheRoot: File,
    private val client: OkHttpClient,
) {
    private val cacheDir = File(cacheRoot, "emote-cache")

    suspend fun fetchEmotes(
        urls: Collection<String>,
        emoteSize: Int = AssEmoteRenderer.DEFAULT_EMOTE_SIZE,
        onProgress: ((done: Int, total: Int) -> Unit)? = null,
    ): Map<String, VectorEmoteAsset> = withContext(Dispatchers.IO) {
        val allowedUrls = urls
            .asSequence()
            .map { it.trim() }
            .filter { AssEmoteRenderer.isAllowedEmoteUrl(it) }
            .distinct()
            .take(AssEmoteRenderer.MAX_UNIQUE_EMOTES_PER_EXPORT)
            .toList()

        if (allowedUrls.isEmpty()) return@withContext emptyMap()
        cacheDir.mkdirs()

        val total = allowedUrls.size
        val doneCounter = AtomicInteger(0)
        val semaphore = Semaphore(permits = 4)

        val pairs = coroutineScope {
            allowedUrls.map { url ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val asset = try {
                            loadOrDownloadEmote(url, emoteSize)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            null
                        }
                        val done = doneCounter.incrementAndGet()
                        onProgress?.invoke(done, total)
                        if (asset != null) url to asset else null
                    }
                }
            }.awaitAll()
        }

        val result = LinkedHashMap<String, VectorEmoteAsset>(pairs.size)
        for (pair in pairs) {
            if (pair != null) {
                result[pair.first] = pair.second
            }
        }
        result
    }

    private fun loadOrDownloadEmote(url: String, emoteSize: Int): VectorEmoteAsset? {
        val cacheFile = File(cacheDir, "${sha256Hex(url)}.img")
        val bytes = if (cacheFile.isFile && cacheFile.length() in 1L..AssEmoteRenderer.MAX_EMOTE_BYTES.toLong()) {
            cacheFile.readBytes()
        } else {
            val downloaded = downloadBounded(url) ?: return null
            runCatching { cacheFile.writeBytes(downloaded) }
            downloaded
        }
        return decodeAndEncodeBitmap(bytes, emoteSize)
    }

    private fun downloadBounded(url: String): ByteArray? {
        val req = Request.Builder()
            .url(url)
            .header("Referer", "https://live.bilibili.com/")
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36")
            .get()
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body ?: return null
            val declaredLen = body.contentLength()
            if (declaredLen > AssEmoteRenderer.MAX_EMOTE_BYTES) return null

            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            body.byteStream().use { ins ->
                var total = 0
                while (true) {
                    val read = ins.read(buf)
                    if (read < 0) break
                    total += read
                    if (total > AssEmoteRenderer.MAX_EMOTE_BYTES) return null
                    out.write(buf, 0, read)
                }
            }
            return out.toByteArray()
        }
    }

    private fun decodeAndEncodeBitmap(bytes: ByteArray, emoteSize: Int): VectorEmoteAsset? {
        val rawBitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        var argbBitmap: Bitmap? = null
        var scaledBitmap: Bitmap? = null
        return try {
            val ensured = if (rawBitmap.config == Bitmap.Config.ARGB_8888) {
                rawBitmap
            } else {
                rawBitmap.copy(Bitmap.Config.ARGB_8888, false).also { argbBitmap = it }
            } ?: return null

            val srcW = ensured.width
            val srcH = ensured.height
            if (srcW <= 0 || srcH <= 0) return null

            val targetSize = emoteSize.coerceIn(24, 96)
            val scale = min(1f, min(targetSize.toFloat() / srcW, targetSize.toFloat() / srcH))
            val dstW = max(1, (srcW * scale).roundToInt())
            val dstH = max(1, (srcH * scale).roundToInt())

            val finalBitmap = if (dstW != srcW || dstH != srcH) {
                Bitmap.createScaledBitmap(ensured, dstW, dstH, true).also { scaledBitmap = it }
            } else {
                ensured
            }

            val pixels = IntArray(dstW * dstH)
            finalBitmap.getPixels(pixels, 0, dstW, 0, 0, dstW, dstH)
            AssEmoteRenderer.encodeRgbaToVectorEmote(pixels, dstW, dstH)
        } finally {
            if (scaledBitmap != null && scaledBitmap !== argbBitmap && scaledBitmap !== rawBitmap) {
                scaledBitmap?.recycle()
            }
            if (argbBitmap != null && argbBitmap !== rawBitmap) {
                argbBitmap?.recycle()
            }
            rawBitmap.recycle()
        }
    }

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { b -> String.format(Locale.US, "%02x", b.toInt() and 0xFF) }
    }
}
