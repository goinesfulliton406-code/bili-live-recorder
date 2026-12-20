package com.mumaomeme.bilidanmaku.ui

import android.graphics.Paint
import com.mumaomeme.bilidanmaku.core.ClipPoint
import com.mumaomeme.bilidanmaku.core.Timeline
import com.mumaomeme.bilidanmaku.core.rows
import com.mumaomeme.bilidanmaku.core.PocketSession
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.mumaomeme.bilidanmaku.R
import com.mumaomeme.bilidanmaku.core.AndroidEmoteFetcher
import com.mumaomeme.bilidanmaku.core.AssConvertOptions
import com.mumaomeme.bilidanmaku.core.AssConvertResult
import com.mumaomeme.bilidanmaku.core.AssEmoteMode
import com.mumaomeme.bilidanmaku.core.DanmakuDocument
import com.mumaomeme.bilidanmaku.core.DanmakuHighlightAnalyzer
import com.mumaomeme.bilidanmaku.core.DanmakuXmlReader
import com.mumaomeme.bilidanmaku.core.HighlightMoment
import com.mumaomeme.bilidanmaku.core.VectorEmoteAsset
import com.mumaomeme.bilidanmaku.core.XmlToAssConverter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

object DanmakuSheets {

    fun showXmlAnalysisSheet(
        openClip: Boolean = false,
        openRecap: Boolean = false,
        activity: AppCompatActivity,
        file: File,
        savePocket: (List<File>) -> Unit,
        fetcher: AndroidEmoteFetcher,
        rawSnippetLoader: () -> String,
        onCopySummary: (String) -> Unit,
        onOpenAssExport: (doc: DanmakuDocument, clipMoment: HighlightMoment?) -> Unit,
        onDialogTracked: (BottomSheetDialog) -> Unit,
        onDialogClosed: (BottomSheetDialog) -> Unit,
    ) {
        val dialog = BottomSheetDialog(activity, R.style.ThemeOverlay_Bili_BottomSheetDialog)
        val view = LayoutInflater.from(activity).inflate(R.layout.sheet_xml_preview, null)
        dialog.setContentView(view)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true

        val tvTitle = view.findViewById<TextView>(R.id.tvXmlPreviewTitle)
        val tvSubtitle = view.findViewById<TextView>(R.id.tvXmlPreviewSubtitle)
        val segTab = view.findViewById<MaterialButtonToggleGroup>(R.id.segXmlPreviewTab)
        val panelHighlight = view.findViewById<View>(R.id.layoutXmlHighlightPanel)
        val svRaw = view.findViewById<NestedScrollView>(R.id.svXmlRawPanel)
        val tvRawBody = view.findViewById<TextView>(R.id.tvXmlPreviewBody)
        val curveView = view.findViewById<DanmakuCurveView>(R.id.viewDanmakuCurve)
        val svHighlight = view.findViewById<NestedScrollView>(R.id.svXmlHighlightScroll)
        val pbLoading = view.findViewById<LinearProgressIndicator>(R.id.pbXmlHighlightLoading)
        val tvEmpty = view.findViewById<TextView>(R.id.tvXmlHighlightEmpty)
        val momentsContainer = view.findViewById<LinearLayout>(R.id.layoutHighlightMoments)
        val tvScHeader = view.findViewById<TextView>(R.id.tvSuperChatSectionHeader)
        val scContainer = view.findViewById<LinearLayout>(R.id.layoutSuperChatList)
        val btnClose = view.findViewById<MaterialButton>(R.id.btnXmlPreviewClose)
        val btnCopy = view.findViewById<MaterialButton>(R.id.btnXmlCopyHighlights)
        val btnExportAss = view.findViewById<MaterialButton>(R.id.btnXmlExportAss)

        tvTitle.text = file.name
        tvSubtitle.text = "正在解析弹幕文件…"
        btnCopy.isEnabled = false
        btnExportAss.isEnabled = false
        btnClose.setOnClickListener { dialog.dismiss() }

        segTab.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val showRaw = checkedId == R.id.btnXmlTabRaw
            panelHighlight.visibility = if (showRaw) View.GONE else View.VISIBLE
            svRaw.visibility = if (showRaw) View.VISIBLE else View.GONE
        }

        val presets = view.findViewById<MaterialButtonToggleGroup>(R.id.segPreset)
        val initial = runCatching { Timeline.read(file).optString("analysis_preset") }.getOrNull()
        presets.check(if (initial=="singing") R.id.btnSinging else R.id.btnStandard)
        view.findViewById<MaterialButton>(R.id.btnRelay).setOnClickListener { HandoffDialogs(activity).relay() }
        var shortcutPending = openClip || openRecap
        fun load(): Job = activity.lifecycleScope.launch {
            val preset = if (presets.checkedButtonId == R.id.btnSinging) "singing" else "standard"
            pbLoading.visibility = View.VISIBLE
            try {
                val loaded = withContext(Dispatchers.IO) {
                    val rawSnippet = runCatching { rawSnippetLoader() }
                        .getOrElse { "读取失败: ${it.message}" }
                    val doc = DanmakuXmlReader.parse(file)
                    val report = DanmakuHighlightAnalyzer.analyze(doc, useRecordOffset = true, topN = 5, preset = preset)
                    ensureActive()
                    val marks = PocketSession.refresh(file,doc,report,preset)
                    Triple(rawSnippet,doc,report) to (marks to Timeline.read(file))
                }

                val (rawSnippet, doc, report) = loaded.first
                val (marks,data) = loaded.second
                val chapters = Timeline.chapters(data)
                curveView.chapters = chapters.map { it.time+report.recordOffsetSec }
                curveView.gaps = data.rows("gaps").map { it.getDouble("start_sec") to it.getDouble("end_sec") }
                curveView.bookmarks = marks.map { it.time + report.recordOffsetSec }
                val pocket = PocketDialogs(activity, file, doc, report, marks, fetcher, savePocket)
                if (shortcutPending) {
                    shortcutPending = false
                    if (openRecap) {
                        dialog.dismiss()
                        pocket.recap()
                        return@launch
                    }
                    val point = report.moments.firstOrNull()?.let { ClipPoint.peak(it, report.recordOffsetSec) }
                        ?: marks.firstOrNull() ?: ClipPoint.mark(0.0, "自选片段")
                    pocket.configure(point, false) {}
                }
                view.findViewById<MaterialButton>(R.id.btnRecap).setOnClickListener { pocket.recap() }
                view.findViewById<MaterialButton>(R.id.btnSession).setOnClickListener { pocket.session() }
                pbLoading.visibility = View.GONE
                tvRawBody.text = rawSnippet

                tvSubtitle.text = buildString {
                    append("时长 ").append(DanmakuXmlReader.formatClockSec(report.durationSec))
                    append(" · 弹幕 ").append(report.totalDanmaku)
                    if (report.totalSuperChat > 0) append(" · SC ").append(report.totalSuperChat)
                    if (report.totalGifts > 0) append(" · 礼物 ").append(report.totalGifts)
                    if (report.recordOffsetSec > 0.5) {
                        append(" · 对齐 -").append(report.recordOffsetSec.roundToInt()).append("s")
                    }
                }

                val momentCards = ArrayList<MaterialCardView>(report.moments.size)
                val density = activity.resources.displayMetrics.density
                val primaryStroke = ContextCompat.getColor(activity, R.color.color_primary)
                val normalStroke = ContextCompat.getColor(activity, R.color.border_subtle)
                val selectedBg = ContextCompat.getColor(activity, R.color.bg_surface_3)
                val normalBg = ContextCompat.getColor(activity, R.color.bg_surface_2)

                fun highlightMomentCard(selectedIdx: Int, scrollToCard: Boolean) {
                    for (i in momentCards.indices) {
                        val card = momentCards[i]
                        val selected = i == selectedIdx
                        card.strokeColor = if (selected) primaryStroke else normalStroke
                        card.strokeWidth = ((if (selected) 1.8f else 1f) * density).roundToInt().coerceAtLeast(1)
                        card.setCardBackgroundColor(if (selected) selectedBg else normalBg)
                    }
                    curveView.setReport(report, selectedIdx)
                    if (scrollToCard) {
                        momentCards.getOrNull(selectedIdx)?.let { target ->
                            svHighlight.post {
                                svHighlight.smoothScrollTo(0, momentsContainer.top + target.top)
                            }
                        }
                    }
                }

                curveView.setReport(report, if (report.moments.isNotEmpty()) 0 else -1)
                curveView.onHighlightSelected = { idx ->
                    highlightMomentCard(idx, scrollToCard = true)
                }

                momentsContainer.removeAllViews()
                fun heading(label: String, colorId: Int) {
                    momentsContainer.addView(TextView(activity).apply {
                        text = label
                        val icon = when (colorId) {
                            R.color.bookmark_accent -> R.drawable.ic_bookmark_pin
                            R.color.color_primary -> R.drawable.ic_heatmap
                            else -> R.drawable.ic_recap
                        }
                        setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
                        androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(this,
                            android.content.res.ColorStateList.valueOf(activity.getColor(colorId)))
                        compoundDrawablePadding = (6 * density).toInt()
                        textSize = 13.5f
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                        setTextColor(ContextCompat.getColor(activity, colorId))
                        setPadding(0, (10 * density).toInt(), 0, (6 * density).toInt())
                    })
                }
                if (chapters.isNotEmpty()) {
                    heading("直播章节",R.color.chapter_accent)
                    for (chapter in chapters) momentsContainer.addView(TextView(activity).apply {
                        text = ClipPoint.clock(chapter.time)+"    "+chapter.title
                        textSize = 13f
                        setPadding(0,(6*density).toInt(),0,(6*density).toInt())
                        setTextColor(activity.getColor(R.color.chapter_accent))
                        setOnClickListener { onCopySummary(ClipPoint.clock(chapter.time)+" 【章节】"+chapter.title) }
                    })
                }
                if (marks.isNotEmpty()) heading("手动打点", R.color.bookmark_accent)
                val bookmarkColor = ContextCompat.getColor(activity, R.color.bookmark_accent)
                val bookmarkPillBg = androidx.core.graphics.ColorUtils.setAlphaComponent(bookmarkColor, 34)
                for ((i, mark) in marks.withIndex()) {
                    val card = LayoutInflater.from(activity).inflate(R.layout.item_highlight_moment, momentsContainer, false)
                    card.findViewById<TextView>(R.id.tvMomentRank).apply {
                        text = "打点 ${i + 1}"
                        backgroundTintList = android.content.res.ColorStateList.valueOf(bookmarkPillBg)
                        setTextColor(bookmarkColor)
                    }
                    card.findViewById<TextView>(R.id.tvMomentRange).apply {
                        text = ClipPoint.clock(mark.time)
                        setTextColor(bookmarkColor)
                    }
                    card.findViewById<TextView>(R.id.tvMomentHotwords).text = mark.title
                    card.findViewById<TextView>(R.id.tvMomentStats).text =
                        "${ClipPoint.clock(mark.start)} – ${ClipPoint.clock(mark.end)}  ·  可微调"
                    card.findViewById<View>(R.id.btnMomentAss).visibility = View.GONE
                    pocket.bind(card, mark)
                    momentsContainer.addView(card)
                }
                if (report.moments.isNotEmpty()) heading("Top 5 高能时刻", R.color.color_primary)
                if (report.moments.isEmpty() && marks.isEmpty() && chapters.isEmpty()) {
                    tvEmpty.visibility = View.VISIBLE
                } else {
                    tvEmpty.visibility = View.GONE
                    val inflater = LayoutInflater.from(activity)
                    report.moments.forEachIndexed { idx, moment ->
                        val card = inflater.inflate(R.layout.item_highlight_moment, momentsContainer, false) as MaterialCardView
                        card.findViewById<TextView>(R.id.tvMomentRank).text = "#${moment.rank}"
                        card.findViewById<TextView>(R.id.tvMomentRange).text =
                            "${DanmakuXmlReader.formatClockSec(moment.displayStartSec)} - ${DanmakuXmlReader.formatClockSec(moment.displayEndSec)}"
                        card.findViewById<TextView>(R.id.tvMomentStats).text = buildString {
                            append("${moment.danmakuCount}条")
                            if (moment.scCount > 0) append(" · ${moment.scCount} SC")
                            append(" · ${moment.peakRatePerMin.roundToInt()}条/分")
                        }
                        card.findViewById<TextView>(R.id.tvMomentHotwords).text =
                            if (moment.hotwords.isNotEmpty()) "热词：${moment.hotwords.joinToString(" / ")}"
                            else "热词：实时聊天互动"

                        card.setOnClickListener {
                            highlightMomentCard(idx, scrollToCard = false)
                        }
                        card.findViewById<MaterialButton>(R.id.btnMomentAss).setOnClickListener {
                            dialog.dismiss()
                            onOpenAssExport(doc, moment)
                        }
                        pocket.bind(card, ClipPoint.peak(moment, report.recordOffsetSec))
                        momentCards.add(card)
                        momentsContainer.addView(card)
                    }
                    if (momentCards.isNotEmpty()) highlightMomentCard(0, scrollToCard = false)
                }

                scContainer.removeAllViews()
                if (report.topSuperChats.isNotEmpty()) {
                    tvScHeader.visibility = View.VISIBLE
                    scContainer.visibility = View.VISIBLE
                    for (sc in report.topSuperChats) {
                        val tv = TextView(activity).apply {
                            val ts = DanmakuXmlReader.formatClockSec(max(0.0, sc.timeSec - report.recordOffsetSec))
                            val user = sc.user.ifBlank { "观众" }
                            text = "[$ts] ¥${sc.priceRaw} $user：${sc.message}"
                            setTextColor(ContextCompat.getColor(activity, R.color.text_secondary))
                            textSize = 12f
                            maxLines = 2
                            ellipsize = TextUtils.TruncateAt.END
                            setPadding(0, (3 * density).roundToInt(), 0, (3 * density).roundToInt())
                        }
                        scContainer.addView(tv)
                    }
                } else {
                    tvScHeader.visibility = View.GONE
                    scContainer.visibility = View.GONE
                }

                btnCopy.isEnabled = true
                btnCopy.setOnClickListener {
                    val summary = DanmakuHighlightAnalyzer.formatClipboardSummary(
                        report,
                        title = doc.metadata.roomTitle.ifBlank { file.nameWithoutExtension },
                    )
                    val points = chapters.map { it to "章节" } + marks.map { it to "打点" } +
                        report.moments.map { ClipPoint.peak(it,report.recordOffsetSec) to "高能" }
                    onCopySummary(points.sortedBy { it.first.time }.joinToString("\n") { (point,kind) ->
                        ClipPoint.clock(point.time)+" 【"+kind+"】"+point.title
                    }.ifEmpty { summary })
                }

                btnExportAss.isEnabled = report.totalDanmaku > 0 || report.totalSuperChat > 0
                btnExportAss.setOnClickListener {
                    dialog.dismiss()
                    onOpenAssExport(doc, null)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Exception) {
                pbLoading.visibility = View.GONE
                tvSubtitle.text = "解析失败：${err.message ?: err.javaClass.simpleName}"
                tvEmpty.visibility = View.VISIBLE
                tvEmpty.text = "无法解析弹幕 XML，可切换到「原始 XML」查看内容"
            }
        }

        var loadJob = load()
        presets.addOnButtonCheckedListener { _,_,checked ->
            if (checked) { loadJob.cancel(); loadJob = load() }
        }
        dialog.setOnDismissListener {
            loadJob.cancel()
            onDialogClosed(dialog)
        }
        onDialogTracked(dialog)
        dialog.show()
    }

    fun showAssExportSheet(
        activity: AppCompatActivity,
        file: File,
        preloadedDoc: DanmakuDocument?,
        clipMoment: HighlightMoment?,
        emoteFetcher: AndroidEmoteFetcher,
        onExportFile: (File, AssConvertResult) -> Unit,
        onShareFile: (File, AssConvertResult) -> Unit,
        onFeedback: (String) -> Unit,
        onDialogTracked: (BottomSheetDialog) -> Unit,
        onDialogClosed: (BottomSheetDialog) -> Unit,
    ) {
        val dialog = BottomSheetDialog(activity, R.style.ThemeOverlay_Bili_BottomSheetDialog)
        val view = LayoutInflater.from(activity).inflate(R.layout.sheet_ass_export, null)
        dialog.setContentView(view)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true

        val tvTitle = view.findViewById<TextView>(R.id.tvAssSheetTitle)
        val tvSubtitle = view.findViewById<TextView>(R.id.tvAssSheetSubtitle)
        val segFont = view.findViewById<MaterialButtonToggleGroup>(R.id.segAssFontSize)
        val segLanes = view.findViewById<MaterialButtonToggleGroup>(R.id.segAssLanes)
        val tilOffset = view.findViewById<TextInputLayout>(R.id.tilAssTimeOffset)
        val etOffset = view.findViewById<TextInputEditText>(R.id.etAssTimeOffset)
        val tvOffsetHint = view.findViewById<TextView>(R.id.tvAssOffsetHint)
        val swIncludeSc = view.findViewById<MaterialSwitch>(R.id.swAssIncludeSc)
        val swVectorEmotes = view.findViewById<MaterialSwitch>(R.id.swAssVectorEmotes)
        val layoutHidePure = view.findViewById<View>(R.id.layoutAssHidePureEmote)
        val swHidePure = view.findViewById<MaterialSwitch>(R.id.swAssHidePureEmote)
        val layoutProgress = view.findViewById<View>(R.id.layoutAssProgress)
        val pbProgress = view.findViewById<LinearProgressIndicator>(R.id.pbAssExport)
        val tvStatus = view.findViewById<TextView>(R.id.tvAssExportStatus)
        val btnCancel = view.findViewById<MaterialButton>(R.id.btnAssCancel)
        val btnShare = view.findViewById<MaterialButton>(R.id.btnAssShare)
        val btnExport = view.findViewById<MaterialButton>(R.id.btnAssExport)

        var currentDoc: DanmakuDocument? = preloadedDoc
        var activeJob: Job? = null

        fun setControlsEnabled(enabled: Boolean) {
            segFont.isEnabled = enabled
            segLanes.isEnabled = enabled
            tilOffset.isEnabled = enabled && clipMoment == null
            etOffset.isEnabled = enabled && clipMoment == null
            swIncludeSc.isEnabled = enabled
            swVectorEmotes.isEnabled = enabled
            swHidePure.isEnabled = enabled
            btnShare.isEnabled = enabled && currentDoc != null
            btnExport.isEnabled = enabled && currentDoc != null
        }

        fun bindDocument(doc: DanmakuDocument) {
            currentDoc = doc
            if (clipMoment != null) {
                tvTitle.text = "导出高能片段 ASS"
                tvSubtitle.text = "${file.name} · #${clipMoment.rank} [${DanmakuXmlReader.formatClockSec(clipMoment.displayStartSec)} - ${DanmakuXmlReader.formatClockSec(clipMoment.displayEndSec)}] (${clipMoment.danmakuCount}条)"
                etOffset.setText("0")
                tilOffset.isEnabled = false
                etOffset.isEnabled = false
                tvOffsetHint.text = "片段模式已将高能起点自动对齐为视频 00:00"
            } else {
                tvTitle.text = "导出整场 ASS 字幕"
                tvSubtitle.text = "${file.name} · 共 ${doc.danmakus.size} 条弹幕 / ${doc.superChats.size} 条 SC"
                val autoOffset = doc.metadata.autoRecordOffsetSec
                val formatted = if (autoOffset < 0.05) {
                    "0"
                } else {
                    String.format(Locale.US, "%.1f", autoOffset).trimEnd('0').trimEnd('.')
                }
                etOffset.setText(formatted)
                tilOffset.isEnabled = true
                etOffset.isEnabled = true
                tvOffsetHint.text = if (autoOffset > 0.5) {
                    "已自动扣掉开播到开录的 ${formatted}s 偏移，可微调"
                } else {
                    "开播与开录起点一致，默认偏移 0 秒（支持正负微调）"
                }
            }
            setControlsEnabled(true)
        }

        swVectorEmotes.setOnCheckedChangeListener { _, checked ->
            layoutHidePure.visibility = if (checked) View.GONE else View.VISIBLE
        }
        btnCancel.setOnClickListener { dialog.dismiss() }

        if (preloadedDoc != null) {
            bindDocument(preloadedDoc)
        } else {
            tvTitle.text = "导出 ASS 弹幕字幕"
            tvSubtitle.text = file.name
            setControlsEnabled(false)
            layoutProgress.visibility = View.VISIBLE
            pbProgress.isIndeterminate = true
            tvStatus.text = "正在读取弹幕 XML…"
            activeJob = activity.lifecycleScope.launch {
                try {
                    val doc = withContext(Dispatchers.IO) { DanmakuXmlReader.parse(file) }
                    layoutProgress.visibility = View.GONE
                    bindDocument(doc)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Exception) {
                    layoutProgress.visibility = View.GONE
                    tvSubtitle.text = "读取失败：${err.message ?: err.javaClass.simpleName}"
                    onFeedback("读取 XML 失败：${err.message}")
                    dialog.dismiss()
                }
            }
        }

        fun startConversion(shareAfter: Boolean) {
            val doc = currentDoc ?: return
            val offsetRaw = etOffset.text?.toString()?.trim().orEmpty()
            val offsetSec = if (offsetRaw.isEmpty()) 0.0 else offsetRaw.toDoubleOrNull()
            if (offsetSec == null || !offsetSec.isFinite()) {
                onFeedback("请输入有效的时间偏移秒数")
                return
            }

            val fontSize = when (segFont.checkedButtonId) {
                R.id.btnAssFontSmall -> 44
                R.id.btnAssFontLarge -> 64
                else -> 56
            }
            val lanes = when (segLanes.checkedButtonId) {
                R.id.btnAssLane6 -> 6
                R.id.btnAssLane10 -> 10
                else -> 8
            }
            val vectorMode = swVectorEmotes.isChecked
            val emoteMode = when {
                vectorMode -> AssEmoteMode.VECTOR_DRAWING
                swHidePure.isChecked -> AssEmoteMode.HIDE_PURE_EMOTE
                else -> AssEmoteMode.PLACEHOLDER
            }

            val options = AssConvertOptions(
                fontSize = fontSize,
                lanes = lanes,
                timeOffsetSec = if (clipMoment == null) offsetSec else 0.0,
                clipStartXmlSec = clipMoment?.xmlStartSec,
                clipEndXmlSec = clipMoment?.xmlEndSec,
                includeSuperChat = swIncludeSc.isChecked,
                emoteMode = emoteMode,
            )

            setControlsEnabled(false)
            layoutProgress.visibility = View.VISIBLE
            pbProgress.isIndeterminate = true
            tvStatus.text = if (vectorMode) "正在准备表情列表…" else "正在生成 ASS 字幕…"

            activeJob = activity.lifecycleScope.launch {
                try {
                    val emoteAssets: Map<String, VectorEmoteAsset> = if (vectorMode) {
                        val urls = withContext(Dispatchers.Default) {
                            collectEmoteUrls(doc, clipMoment)
                        }
                        if (urls.isNotEmpty()) {
                            pbProgress.isIndeterminate = false
                            pbProgress.max = urls.size
                            pbProgress.progress = 0
                            tvStatus.text = "正在下载并矢量化表情 (0/${urls.size})…"
                            val emoteSize = max(36, (fontSize * 0.88).roundToInt())
                            emoteFetcher.fetchEmotes(urls, emoteSize = emoteSize) { done, total ->
                                activity.runOnUiThread {
                                    if (dialog.isShowing) {
                                        pbProgress.progress = done
                                        tvStatus.text = "正在下载并矢量化表情 ($done/$total)…"
                                    }
                                }
                            }
                        } else {
                            emptyMap()
                        }
                    } else {
                        emptyMap()
                    }

                    pbProgress.isIndeterminate = true
                    tvStatus.text = "正在排版并写入 ASS 文件…"

                    val pair = withContext(Dispatchers.IO) {
                        val paintCache = HashMap<Int, Paint>()
                        val measurePx: (String, Int) -> Int = { text, pxSize ->
                            val paint = paintCache.getOrPut(pxSize) {
                                Paint().apply {
                                    textSize = pxSize.toFloat()
                                    isAntiAlias = true
                                }
                            }
                            ceil(paint.measureText(text).toDouble()).toInt()
                        }
                        val result = XmlToAssConverter.convert(doc, options, emoteAssets, measurePx)
                        if (result.commentCount + result.scCount == 0) {
                            return@withContext result to null
                        }
                        val assDir = File(activity.cacheDir, "ass").apply { mkdirs() }
                        pruneCachedAssFiles(assDir, keepMax = 10)
                        val outName = XmlToAssConverter.buildAssOutputFilename(
                            file,
                            clipMoment?.xmlStartSec,
                            clipMoment?.xmlEndSec,
                        )
                        val outFile = File(assDir, outName)
                        XmlToAssConverter.writeAssFile(outFile, result.assContent)
                        result to outFile
                    }

                    val (result, outFile) = pair
                    if (outFile == null) {
                        layoutProgress.visibility = View.GONE
                        setControlsEnabled(true)
                        onFeedback("当前时间段内没有可导出的弹幕")
                        return@launch
                    }

                    dialog.dismiss()
                    if (shareAfter) onShareFile(outFile, result) else onExportFile(outFile, result)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Exception) {
                    layoutProgress.visibility = View.GONE
                    setControlsEnabled(true)
                    onFeedback("生成 ASS 失败：${err.message ?: err.javaClass.simpleName}")
                }
            }
        }

        btnShare.setOnClickListener { startConversion(shareAfter = true) }
        btnExport.setOnClickListener { startConversion(shareAfter = false) }

        dialog.setOnDismissListener {
            activeJob?.cancel()
            onDialogClosed(dialog)
        }
        onDialogTracked(dialog)
        dialog.show()
    }

    private fun collectEmoteUrls(doc: DanmakuDocument, clipMoment: HighlightMoment?): List<String> {
        val start = clipMoment?.xmlStartSec
        val end = clipMoment?.xmlEndSec
        val seen = LinkedHashSet<String>()
        for (d in doc.danmakus) {
            if (start != null && d.timeSec < start) continue
            if (end != null && d.timeSec > end) continue
            for (m in DanmakuXmlReader.IMAGE_EMOTE_REGEX.findAll(d.body)) {
                seen.add(m.groupValues[1])
            }
        }
        return seen.toList()
    }

    private fun pruneCachedAssFiles(assDir: File, keepMax: Int) {
        val existing = assDir.listFiles { f -> f.isFile && f.extension.equals("ass", ignoreCase = true) } ?: return
        if (existing.size <= keepMax) return
        existing.sortedByDescending { it.lastModified() }
            .drop(keepMax)
            .forEach { runCatching { it.delete() } }
    }
}
