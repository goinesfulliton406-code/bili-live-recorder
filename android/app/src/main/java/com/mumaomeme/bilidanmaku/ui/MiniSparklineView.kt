package com.mumaomeme.bilidanmaku.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.util.LruCache
import com.mumaomeme.bilidanmaku.core.density
import android.view.View
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.mumaomeme.bilidanmaku.R
import java.io.File
import kotlin.math.sqrt
import kotlinx.coroutines.*

/** Cache only density bins. Do not retain chat contents, views, or activities. */
class MiniSparklineView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private data class Key(val file: File, val bytes: Long, val modified: Long)
    private companion object {
        val cache = LruCache<Key, IntArray>(160)
        @OptIn(ExperimentalCoroutinesApi::class)
        val workers = Dispatchers.IO.limitedParallelism(2)
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val accent = context.getColor(R.color.color_primary)
    private val muted = context.getColor(R.color.curve_bar)
    private var key: Key? = null
    private var job: Job? = null
    private var bars: IntArray? = null
    internal val hasData get() = bars?.any { it > 0 } == true

    fun bind(file: File, bytes: Long, modified: Long) {
        job?.cancel()
        key = Key(file, bytes, modified)
        bars = cache.get(key)
        invalidate()
        if (isAttachedToWindow) load()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        load()
    }

    private fun load() {
        val current = key ?: return
        if (bars != null) return
        job = findViewTreeLifecycleOwner()?.lifecycleScope?.launch {
            val result = try {
                withContext(workers) {
                    cache.get(current) ?: density(current.file) { ensureActive(); true }.also { cache.put(current, it) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@launch
            }
            if (current == key) {
                bars = result
                invalidate()
            }
        }
    }

    override fun onDetachedFromWindow() {
        job?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val values = bars ?: return
        val peak = (values.maxOrNull() ?: 0).coerceAtLeast(1)
        val stride = width.toFloat() / values.size
        val bottom = height * .8f
        val radius = stride * .33f
        values.forEachIndexed { i, count ->
            val ratio = sqrt(count.toFloat() / peak)
            paint.color = if (ratio > .65f) accent else muted
            val center = (i + .5f) * stride
            canvas.drawRoundRect(center - radius, bottom - maxOf(2f, height * .62f * ratio),
                center + radius, bottom, radius, radius, paint)
        }
    }
}
