package com.mumaomeme.bilidanmaku.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.mumaomeme.bilidanmaku.R
import com.mumaomeme.bilidanmaku.core.HighlightReport
import kotlin.math.abs
import kotlin.math.max

class DanmakuCurveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var report: HighlightReport? = null
    private var selectedHighlightIndex: Int = -1
    var chapters: List<Double> = emptyList()
    var gaps: List<Pair<Double,Double>> = emptyList()
    var bookmarks: List<Double> = emptyList()
        set(value) { field = value; invalidate() }
    private val marker = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.bookmark_accent)
        strokeWidth = resources.displayMetrics.density * 1.4f
    }

    var onHighlightSelected: ((Int) -> Unit)? = null

    private val primaryColor = ContextCompat.getColor(context, R.color.color_primary)
    private val haloColor = ContextCompat.getColor(context, R.color.curve_halo)
    private val secondaryColor = ContextCompat.getColor(context, R.color.color_secondary)
    private val scDotColor = ContextCompat.getColor(context, R.color.curve_sc)
    private val baselineColor = ContextCompat.getColor(context, R.color.border_outline)
    private val emptyTextColor = ContextCompat.getColor(context, R.color.text_muted)

    private val normalBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.curve_bar)
        style = Paint.Style.FILL
    }
    private val peakBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = primaryColor
        style = Paint.Style.FILL
    }
    private val selectedBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = secondaryColor
        style = Paint.Style.FILL
    }
    private val selectedHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = haloColor
        style = Paint.Style.FILL
    }
    private val scDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = scDotColor
        style = Paint.Style.FILL
    }
    private val baselinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = baselineColor
        strokeWidth = context.resources.displayMetrics.density.coerceAtLeast(1f)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = emptyTextColor
        textAlign = Paint.Align.CENTER
        textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            12f,
            context.resources.displayMetrics,
        )
    }

    private val hatch = Paint(baselinePaint).apply { color = context.getColor(R.color.curve_gap) }
    private val violet = Paint(marker).apply {
        val density = resources.displayMetrics.density
        color = ColorUtils.setAlphaComponent(context.getColor(R.color.chapter_accent), 195)
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(4 * density, 2 * density), 0f)
    }
    private val barRect = RectF()
    private var barCentersX = FloatArray(0)
    private var highlightSet = emptySet<Int>()

    fun setReport(newReport: HighlightReport?, selectedIndex: Int = -1) {
        val count = newReport?.curveBins?.size ?: 0
        if (barCentersX.size != count) barCentersX = FloatArray(count)
        highlightSet = newReport?.highlightBinIndices?.toSet().orEmpty()
        report = newReport
        selectedHighlightIndex = selectedIndex
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredHeight = (88f * resources.displayMetrics.density).toInt()
        val w = resolveSize(suggestedMinimumWidth, widthMeasureSpec)
        val h = resolveSize(desiredHeight, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val density = resources.displayMetrics.density
        val padH = 8f * density
        val padTop = 10f * density
        val padBottom = 6f * density
        val baselineY = h - padBottom

        canvas.drawLine(padH, baselineY, w - padH, baselineY, baselinePaint)

        val current = report
        val bins = current?.curveBins.orEmpty()

        val duration = max(current?.durationSec ?: 0.0, bookmarks.maxOrNull() ?: 0.0).coerceAtLeast(1.0)
        fun xOf(sec: Double) = padH+(sec/duration).coerceIn(0.0,1.0).toFloat()*(w-2*padH)
        for ((left,right) in gaps) {
            val x = xOf(left)
            val end = maxOf(x+5*density,xOf(right))
            canvas.save()
            canvas.clipRect(x,padTop,end,baselineY)
            var line = x-h
            while (line < end) {
                canvas.drawLine(line,baselineY,line+h,0f,hatch)
                line += 5*density
            }
            canvas.restore()
        }
        fun drawMarks() {
            for (time in chapters) canvas.drawLine(xOf(time),padTop,xOf(time),baselineY,violet)
            for (time in bookmarks) {
                val x = xOf(time)
                canvas.drawLine(x,6*density,x,baselineY,marker)
                canvas.drawCircle(x,6*density,4*density,marker)
            }
        }
        if (bins.isEmpty()) {
            drawMarks()
            val y = h / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText("暂无弹幕密度数据", w / 2f, y, textPaint)
            return
        }

        val chartW = (w - 2f * padH).coerceAtLeast(1f)
        val maxBarH = (baselineY - padTop - 2f * density).coerceAtLeast(6f)
        val count = bins.size
        val step = chartW / count.toFloat()
        val gap = (step * 0.22f).coerceIn(1f * density, 4f * density)
        val barW = (step - gap).coerceAtLeast(step * .65f)
        val radius = (barW / 2f).coerceAtMost(4f * density)

        val selectedBinIndex = current?.highlightBinIndices?.getOrNull(selectedHighlightIndex) ?: -1

        for (i in 0 until count) {
            val bin = bins[i]
            val left = padH + i * step + (step - barW) / 2f
            val right = left + barW
            barCentersX[i] = (left + right) / 2f

            val minVisibleH = if (bin.danmakuCount > 0 || bin.hasSuperChat) 3.5f * density else 1.5f * density
            val barH = max(minVisibleH, bin.normalizedIntensity * maxBarH)
            val top = baselineY - barH

            if (i == selectedBinIndex) {
                barRect.set(left - 2f * density, padTop - 2f * density, right + 2f * density, baselineY)
                canvas.drawRoundRect(barRect, radius + density, radius + density, selectedHaloPaint)
            }

            barRect.set(left, top, right, baselineY)
            val paint = when {
                i == selectedBinIndex -> selectedBarPaint
                i in highlightSet -> peakBarPaint
                else -> normalBarPaint
            }
            canvas.drawRoundRect(barRect, radius, radius, paint)

            if (bin.hasSuperChat) {
                val dotY = (top - 4.5f * density).coerceAtLeast(3.5f * density)
                canvas.drawCircle((left + right) / 2f, dotY, 3f * density, scDotPaint)
            }
        }
        drawMarks()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val current = report ?: return super.onTouchEvent(event)
        val peaks = current.highlightBinIndices
        if (peaks.isEmpty() || barCentersX.isEmpty()) return super.onTouchEvent(event)

        if (event.action == MotionEvent.ACTION_UP) {
            val tapX = event.x
            var bestIdx = -1
            var bestDist = Float.MAX_VALUE
            for (hIdx in peaks.indices) {
                val binIdx = peaks[hIdx]
                val cx = barCentersX.getOrNull(binIdx) ?: continue
                val dist = abs(tapX - cx)
                if (dist < bestDist) {
                    bestDist = dist
                    bestIdx = hIdx
                }
            }
            val threshold = 32f * resources.displayMetrics.density
            if (bestIdx >= 0 && bestDist <= threshold) {
                selectedHighlightIndex = bestIdx
                invalidate()
                onHighlightSelected?.invoke(bestIdx)
                performClick()
                return true
            }
        }
        return event.action == MotionEvent.ACTION_DOWN || super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }
}
