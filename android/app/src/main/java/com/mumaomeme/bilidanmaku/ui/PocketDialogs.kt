package com.mumaomeme.bilidanmaku.ui

import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import androidx.core.widget.doAfterTextChanged
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.mumaomeme.bilidanmaku.R
import com.mumaomeme.bilidanmaku.core.*
import kotlinx.coroutines.*
import java.io.File

internal class PocketDialogs(
    private val a: AppCompatActivity, private val xml: File, private val doc: DanmakuDocument,
    private val report: HighlightReport, private val marks: List<ClipPoint>,
    private val fetcher: AndroidEmoteFetcher, private val save: (List<File>) -> Unit,
) {
    private fun toast(message: String) = Toast.makeText(a,message,Toast.LENGTH_SHORT).show()

    private fun folder(): File {
        val root = File(a.cacheDir,"pocket")
        root.listFiles().orEmpty().filter { it.isDirectory && it.lastModified() < System.currentTimeMillis()-86400000 }
            .forEach { it.deleteRecursively() }
        return File(root,"片段_${System.currentTimeMillis()}").also { check(it.mkdirs()) }
    }

    private fun share(files: List<File>) {
        try {
            require(files.isNotEmpty() && files.all { it.isFile }) { "文件已失效" }
            require(FileBatchHelper.canShareFileCount(files.size)) { "文件过多，请分批分享" }
            val uris = ArrayList(files.map { FileProvider.getUriForFile(a,"${a.packageName}.fileprovider",it) })
            require(FileBatchHelper.fitsSharePayload(uris.map { it.toString() })) { "文件过多，请分批分享" }
            val single = uris.size == 1
            val intent = Intent(if (single) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
                type = if (single) "image/png" else "*/*"
                clipData = ClipData.newUri(a.contentResolver,"BiliDanmaku",uris.first()).also { clip ->
                    uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
                }
                if (single) putExtra(Intent.EXTRA_STREAM,uris.first()) else putParcelableArrayListExtra(Intent.EXTRA_STREAM,uris)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            a.startActivity(Intent.createChooser(intent,"分享"))
        } catch (e: Exception) {
            toast("无法分享：${e.message}")
        }
    }

    private fun offer(files: List<File>, title: String, detail: String) {
        val actions = mutableListOf(
            SheetHelper.ActionItem(R.drawable.ic_export, "保存") { save(files) },
            SheetHelper.ActionItem(R.drawable.ic_share, "分享") { share(files) },
        )
        if (files.any { it.extension == "ass" }) {
            actions += SheetHelper.ActionItem(R.drawable.ic_lan_transfer, "扫码连电脑") { HandoffDialogs(a).relay() }
        }
        SheetHelper.showActionSheet(a, title, detail + "\n\n" + files.joinToString("\n") { it.name }, actions)
    }

    fun session() {
        val (videos, json) = runCatching {
            Timeline.files(xml) to PocketSession.exportJson(xml, folder())
        }.getOrElse {
            toast("无法准备场次文件")
            return
        }
        val files = listOf(json,xml)
        if (videos.isEmpty()) offer(files,"导出场次","将两个文件与同场视频放入同一文件夹。")
        else {
            fun export(selected: List<File>) = offer(selected,"桌面接力","电脑端将文件放在同一目录，打开 JSON。")
            SheetHelper.showActionSheet(a, "导出场次", items = listOf(
                SheetHelper.ActionItem(R.drawable.ic_export, "XML + 场次 JSON") { export(files) },
                SheetHelper.ActionItem(R.drawable.ic_video, "同时带上视频", "${videos.sumOf { it.length() }/1048576} MB") { export(files + videos) },
            ))
        }
    }

    private fun work(title: String, task: suspend () -> Unit) {
        val wait = SheetHelper.pocket(a, R.layout.sheet_pocket_progress)
        wait.child<TextView>(R.id.sheetHeading).text = title
        wait.setCancelable(false)
        wait.show()
        a.lifecycleScope.launch {
            try { task() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { toast(e.message ?: "生成失败") }
            finally { wait.dismiss() }
        }
    }

    fun recap() = work("正在绘制战报…") {
        val (bitmap,file) = withContext(Dispatchers.IO) {
            val current = PocketSession.bookmarks(org.json.JSONObject(PocketSession.sidecar(xml).readText()))
            val image = RecapCanvas(doc,report,current,Timeline.chapters(Timeline.read(xml))).render()
            val file = File(folder(),"弹幕战报_${System.currentTimeMillis()}.png")
            file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG,100,it)) }
            image to file
        }
        val dialog = SheetHelper.pocket(a, R.layout.sheet_recap_preview)
        dialog.child<ImageView>(R.id.recapImage).setImageBitmap(bitmap)
        dialog.child<View>(R.id.mainAction).setOnClickListener { dialog.dismiss(); save(listOf(file)) }
        dialog.child<View>(R.id.secondaryAction).setOnClickListener { dialog.dismiss(); share(listOf(file)) }
        dialog.show()
    }

    fun bind(view: View, initial: ClipPoint) {
        var point = initial
        val manual = marks.any { it === initial }
        view.findViewById<View>(R.id.btnComment).setOnClickListener {
            if (a.copyClip(ClipData.newPlainText("空降评论",ClipPoint.clock(point.time)+" "+(if (manual) "【打点】" else "【高能】")+point.title))) toast("已复制空降评论")
        }
        view.findViewById<View>(R.id.btnClip).setOnClickListener {
            configure(point, manual) { updated ->
                point = updated
                view.findViewById<TextView>(R.id.tvMomentHotwords).text = updated.title
                view.findViewById<TextView>(R.id.tvMomentStats).text =
                    "${ClipPoint.clock(updated.start)} – ${ClipPoint.clock(updated.end)}  ·  可微调"
            }
        }
    }

    fun configure(point: ClipPoint, manual: Boolean, changed: (ClipPoint) -> Unit) {
        val data = runCatching { Timeline.read(xml) }.getOrElse {
            toast("场次信息不可用，请检查场次 JSON")
            return
        }
        if (!point.start.isFinite() || !point.end.isFinite()) {
            toast("场次时间无效")
            return
        }
        val dialog = SheetHelper.pocket(a, R.layout.sheet_clip_config)
        val label = if (manual) {
            dialog.child<View>(R.id.labelBox).visibility = View.VISIBLE
            dialog.child<TextInputEditText>(R.id.clipLabel).apply { setText(point.title) }
        } else null
        val start = dialog.child<TextInputEditText>(R.id.clipStart)
        val end = dialog.child<TextInputEditText>(R.id.clipEnd)
        val duration = dialog.child<TextView>(R.id.clipDuration)
        val info = dialog.child<TextView>(R.id.clipRoute)
        val vector = dialog.child<MaterialSwitch>(R.id.vectorSwitch)
        start.setText(point.start.toBigDecimal().stripTrailingZeros().toPlainString())
        end.setText(point.end.toBigDecimal().stripTrailingZeros().toPlainString())
        var preview: Job? = null
        fun updatePreview() {
            preview?.cancel()
            val left = start.text.toString().toDoubleOrNull()
            val right = end.text.toString().toDoubleOrNull()
            if (left == null || right == null || !left.isFinite() || left < 0 || right <= left || !right.isFinite() || right > 360000) {
                duration.text = "待调整"
                info.text = "结束时间需晚于开始时间"
                return
            }
            val seconds = java.math.BigDecimal.valueOf(right-left).setScale(3, java.math.RoundingMode.HALF_UP)
                .stripTrailingZeros().toPlainString()
            duration.text = a.getString(R.string.pocket_seconds, seconds)
            preview = a.lifecycleScope.launch {
                delay(120)
                val route = withContext(Dispatchers.IO) { Timeline.route(xml,data,left,right,report.recordOffsetSec) }
                info.text = when {
                    route.warning.isNotEmpty() -> route.warning
                    route.file == null -> "未找到同场视频，仍可切出 XML 和 ASS。"
                    else -> "起点自动回退到关键帧，字幕同步归零。\n" + route.file.name
                }
            }
        }
        start.doAfterTextChanged { updatePreview() }
        end.doAfterTextChanged { updatePreview() }
        dialog.setOnDismissListener { preview?.cancel() }
        dialog.child<View>(R.id.secondaryAction).setOnClickListener { dialog.dismiss() }
        dialog.show()
        updatePreview()
        dialog.child<View>(R.id.mainAction).setOnClickListener {
            val s = start.text.toString().toDoubleOrNull()
            val e = end.text.toString().toDoubleOrNull()
            if (s == null || e == null || !s.isFinite() || s < 0 || e <= s || !e.isFinite() || e > 360000) {
                toast("请输入有效起止秒数")
            } else {
                val selected = Timeline.route(xml,data,s,e,report.recordOffsetSec)
                if (selected.warning.isNotEmpty()) { toast(selected.warning); return@setOnClickListener }
                val clipLabel = label?.text?.toString()?.trim()?.ifBlank { point.title } ?: point.title
                if (label != null) {
                    val updated = point.copy(title = clipLabel, start = s, end = e)
                    runCatching { PocketSession.updateMark(xml, updated) }.onFailure {
                        toast("无法保存打点调整")
                        return@setOnClickListener
                    }
                    changed(updated)
                }
                val delta = report.recordOffsetSec-selected.origin
                dialog.dismiss()
                generate(selected.file, maxOf(0,Math.round((s+delta)*1000)), Math.round((e+delta)*1000), vector.isChecked, clipLabel,selected.origin)
            }
        }
    }

    private fun clipStem(startMs: Long, title: String): String {
        val clock = ClipPoint.clock(startMs / 1000.0).replace(":", "")
        val safeTitle = title.replace("热词：", "").replace(Regex("""[\\/:*?"<>|\p{Cntrl}]+"""), "_").trim('_', ' ').take(24)
        return if (safeTitle.isNotBlank()) "片段_${clock}_$safeTitle" else "片段_$clock"
    }

    private fun generate(video: File?, start: Long, end: Long, vector: Boolean, title: String, offset: Double) = work("正在生成切片包…") {
        val (files,detail) = withContext(Dispatchers.IO) {
            val dir = folder()
            val stem = clipStem(start+Math.round((offset-report.recordOffsetSec)*1000), title)
            val mp4 = File(dir, "$stem.mp4")
            val cut = when (video?.extension?.lowercase()) {
                "mp4" -> Mp4Clipper.clip(video,mp4,start,end)
                "flv" -> FlvToMp4Remuxer.clip(video,dir,start,end).also { check(it.file.renameTo(mp4)) }
                else -> null
            }
            val origin = (cut?.startMs ?: start)/1000.0
            val xmlFile = File(dir, "$stem.xml")
            val assFile = File(dir, "$stem.ass")
            ClipXml.write(doc,xmlFile,origin+offset,(cut?.endMs ?: end)/1000.0+offset)
            val sliced = DanmakuXmlReader.parse(xmlFile)
            val assets = if (vector) fetcher.fetchEmotes(sliced.danmakus.flatMap { d ->
                DanmakuXmlReader.IMAGE_EMOTE_REGEX.findAll(d.body).map { it.groupValues[1] }.toList()
            }) else emptyMap()
            val mode = if (vector) AssEmoteMode.VECTOR_DRAWING else AssEmoteMode.PLACEHOLDER
            val result = XmlToAssConverter.convert(sliced,AssConvertOptions(emoteMode=mode),assets)
            XmlToAssConverter.writeAssFile(assFile,result.assContent)
            val info = if (cut == null) "未关联视频 · 已导出字幕" else "实际起点 $origin 秒 · 已同步字幕"
            listOfNotNull(mp4.takeIf { it.isFile },xmlFile,assFile) to info
        }
        offer(files,"切片包已就绪",detail)
    }
}
