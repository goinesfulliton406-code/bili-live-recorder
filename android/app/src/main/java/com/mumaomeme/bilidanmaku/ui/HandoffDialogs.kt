package com.mumaomeme.bilidanmaku.ui

import android.text.*
import android.text.style.ForegroundColorSpan
import android.view.*
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.textfield.TextInputEditText
import com.mumaomeme.bilidanmaku.R
import com.mumaomeme.bilidanmaku.core.*
import java.io.File
import kotlinx.coroutines.*

internal class HandoffDialogs(private val a: AppCompatActivity) {
    private fun toast(msg: String) = Toast.makeText(a,msg,Toast.LENGTH_LONG).show()

    fun relay() = a.startActivity(android.content.Intent(a, ConnectActivity::class.java))

    fun search(files: List<File>, fetcher: AndroidEmoteFetcher, save: (List<File>) -> Unit) {
        val dialog = SheetHelper.pocket(a, R.layout.sheet_chat_search)
        val q = dialog.child<TextInputEditText>(R.id.chatQuery)
        val filters = dialog.child<ChipGroup>(R.id.chatFilters)
        val status = dialog.child<TextView>(R.id.searchSummary)
        val list = dialog.child<RecyclerView>(R.id.searchResults)
        list.layoutManager = LinearLayoutManager(a)
        val hint = "共 " + files.size + " 场 · 输入关键词或选择 SC"
        status.text = hint
        var scan: Job? = null
        var opening: Job? = null
        fun open(hit: ChatSearch.Hit) {
            if (opening?.isActive == true) return
            opening = a.lifecycleScope.launch {
                try {
                    val (doc,report) = withContext(Dispatchers.IO) {
                        val doc = DanmakuXmlReader.parse(hit.file)
                        doc to DanmakuHighlightAnalyzer.analyze(doc)
                    }
                    PocketDialogs(a,hit.file,doc,report,emptyList(),fetcher,save)
                        .configure(ClipPoint.mark(maxOf(0.0,hit.line.sec),hit.line.body),false) {}
                } catch (e: Exception) { if (isActive) toast("场次文件不可用") }
            }
        }
        fun runSearch() {
            val term = q.text.toString().trim()
            val field = when (filters.checkedChipId) {
                R.id.filterText -> "text"
                R.id.filterUser -> "user"
                R.id.filterSc -> "sc"
                else -> "all"
            }
            scan?.cancel()
            list.adapter = null
            if (term.isEmpty() && field != "sc") {
                status.text = hint
                return
            }
            status.text = "正在搜索…"
            scan = a.lifecycleScope.launch {
                val hits = withContext(Dispatchers.IO) { ChatSearch.scan(files,term,field) { isActive } }
                status.text = when (hits.size) {
                    0 -> "没有找到匹配的弹幕，试试其他关键词"
                    200 -> "显示前 200 条 · 可细化关键词"
                    else -> "命中 " + hits.size + " 条"
                }
                list.adapter = HitAdapter(hits, ::open)
                list.scrollToPosition(0)
            }
        }
        dialog.child<View>(R.id.mainAction).setOnClickListener { runSearch() }
        q.setOnEditorActionListener { _,_,_ ->
            dialog.window?.let { window ->
                androidx.core.view.WindowCompat.getInsetsController(window,q).hide(androidx.core.view.WindowInsetsCompat.Type.ime())
            }
            runSearch()
            true
        }
        filters.setOnCheckedStateChangeListener { _,_ -> runSearch() }
        q.doAfterTextChanged { if (it.isNullOrEmpty()) runSearch() }
        dialog.setOnDismissListener { scan?.cancel(); opening?.cancel() }
        dialog.show()
    }

    private class HitHolder(view: View) : RecyclerView.ViewHolder(view) {
        val session = view.findViewById<TextView>(R.id.hitSession)
        val time = view.findViewById<TextView>(R.id.hitTime)
        val contextLines = view.findViewById<TextView>(R.id.hitContext)
    }

    private class HitAdapter(
        val hits: List<ChatSearch.Hit>, val open: (ChatSearch.Hit) -> Unit
    ) : RecyclerView.Adapter<HitHolder>() {
        override fun getItemCount() = hits.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            HitHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_chat_hit,parent,false))

        override fun onBindViewHolder(holder: HitHolder, position: Int) {
            val hit = hits[position]
            holder.session.text = hit.file.nameWithoutExtension
            holder.time.text = ClipPoint.clock(hit.line.sec)
            val label = SpannableStringBuilder()
            fun appendLine(row: ChatSearch.Line) {
                if (label.isNotEmpty()) label.append("\n")
                val begin = label.length
                label.append(ClipPoint.clock(row.sec)+"  "+(if (row.sc) "SC · " else "")+row.user+"  "+row.body)
                if (row === hit.line) {
                    val color = holder.itemView.context.getColor(R.color.color_primary)
                    label.setSpan(ForegroundColorSpan(color),begin,label.length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    label.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD),begin,label.length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            hit.before.forEach(::appendLine)
            appendLine(hit.line)
            hit.after.forEach(::appendLine)
            holder.contextLines.text = label
            holder.itemView.setOnClickListener { open(hit) }
        }
    }
}
