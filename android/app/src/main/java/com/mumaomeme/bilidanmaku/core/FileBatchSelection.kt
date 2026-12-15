package com.mumaomeme.bilidanmaku.core

import java.io.File

data class BatchFileEntry(
    val absolutePath: String,
    val name: String,
    val sizeBytes: Long,
    val isVideo: Boolean,
    val videoFormat: String? = null,
) {
    val isMp4: Boolean
        get() = isVideo && (videoFormat.equals("mp4", ignoreCase = true) || name.endsWith(".mp4", ignoreCase = true))

    val isFlv: Boolean
        get() = isVideo && !isMp4
}

object FileBatchHelper {
    private const val MAX_SHARE_FILES = 50
    private const val MAX_SHARE_BYTES = 128 * 1024
    private const val MAX_SAVED_SELECTION = 100

    fun canShareFileCount(count: Int): Boolean = count <= MAX_SHARE_FILES

    // The URI is sent in both ClipData and EXTRA_STREAM. Allow for UTF-16 and Parcel metadata.
    fun fitsSharePayload(uriStrings: Collection<String>): Boolean =
        canShareFileCount(uriStrings.size) && uriStrings.sumOf { 256L + it.length * 4L } <= MAX_SHARE_BYTES

    fun selectionKey(name: String, isVideo: Boolean): String =
        (if (isVideo) "v/" else "x/") + name

    internal fun entryForKey(key: String, videoDir: File, xmlDir: File): BatchFileEntry? {
        val isVideo = key.startsWith("v/")
        if (!isVideo && !key.startsWith("x/")) return null
        val name = key.drop(2)
        if (name.isEmpty() || name == "." || name == ".." || name.any { it == '/' || it == '\\' }) return null
        return BatchFileEntry(File(if (isVideo) videoDir else xmlDir, name).absolutePath, name, 0, isVideo)
    }

    fun savedSelectionKeys(keys: Sequence<String>): List<String> =
        keys.filter { it.length <= 258 }.take(MAX_SAVED_SELECTION).toList()


    fun mimeTypeFor(entry: BatchFileEntry): String = when {
        !entry.isVideo -> "text/xml"
        entry.isMp4 -> "video/mp4"
        else -> "video/x-flv"
    }

    fun computeShareMime(entries: Collection<BatchFileEntry>): Pair<String, List<String>> {
        if (entries.isEmpty()) return "*/*" to emptyList()
        val distinctMimes = entries.map(::mimeTypeFor).distinct()
        return when {
            distinctMimes.size == 1 -> distinctMimes[0] to distinctMimes
            distinctMimes.all { it.startsWith("video/") } -> "video/*" to distinctMimes
            else -> "*/*" to distinctMimes
        }
    }

    fun formatShareChooserTitle(entries: Collection<BatchFileEntry>): String {
        if (entries.size <= 1) {
            val only = entries.firstOrNull()
            return when {
                only == null -> "分享录制文件"
                only.isVideo -> "分享直播视频"
                else -> "分享弹幕 XML"
            }
        }
        val allVideo = entries.all { it.isVideo }
        val allXml = entries.none { it.isVideo }
        return when {
            allXml -> "分享 ${entries.size} 个弹幕 XML"
            allVideo -> "分享 ${entries.size} 个直播视频"
            else -> "分享 ${entries.size} 个录制文件"
        }
    }

    fun formatSelectionSummary(
        entries: Collection<BatchFileEntry>,
        formatSize: (Long) -> String,
    ): String {
        if (entries.isEmpty()) return "点击卡片勾选，可跨标签选视频与弹幕"
        val totalBytes = entries.sumOf { it.sizeBytes.coerceAtLeast(0L) }
        val videoCount = entries.count { it.isVideo }
        val xmlCount = entries.size - videoCount
        return if (videoCount > 0 && xmlCount > 0) {
            "已选 ${entries.size} 项（$videoCount 视频 · $xmlCount 弹幕）· ${formatSize(totalBytes)}"
        } else {
            "已选 ${entries.size} 项 · ${formatSize(totalBytes)}"
        }
    }

    fun formatBatchExportResult(
        mp4Count: Int,
        flvCount: Int,
        xmlCount: Int,
        failCount: Int,
        firstError: String = "",
    ): String {
        val ok = mp4Count + flvCount + xmlCount
        if (failCount == 0) {
            return when {
                ok == 0 -> "没有可导出的文件"
                mp4Count == 0 && flvCount == 0 && xmlCount > 0 ->
                    "已导出 $xmlCount 个 XML 至 Download/BiliDanmaku/"
                mp4Count > 0 && flvCount == 0 && xmlCount == 0 ->
                    "已保存 $mp4Count 个 MP4 至相册 Movies/BiliDanmaku/"
                flvCount > 0 && mp4Count == 0 && xmlCount == 0 ->
                    "已导出 $flvCount 个 FLV 至 Download/BiliDanmaku/video/"
                mp4Count > 0 ->
                    "已导出 $ok 个文件（相册 $mp4Count · 下载 ${xmlCount + flvCount}）"
                else ->
                    "已导出 $ok 个文件至 Download/BiliDanmaku/"
            }
        }
        val suffix = firstError.takeIf { it.isNotBlank() }?.let { "：$it" }.orEmpty()
        return if (ok > 0) {
            "成功导出 $ok 个，失败 $failCount 个$suffix"
        } else {
            "批量导出失败（$failCount 个）$suffix"
        }
    }

    fun isCurrentTabAllSelected(
        visibleSelectablePaths: List<String>,
        selectedPaths: Set<String>,
    ): Boolean = visibleSelectablePaths.isNotEmpty() && visibleSelectablePaths.all { it in selectedPaths }

    fun toggleTabSelection(
        visibleSelectableEntries: List<BatchFileEntry>,
        selected: MutableMap<String, BatchFileEntry>,
    ): Boolean {
        if (visibleSelectableEntries.isEmpty()) return false
        val paths = visibleSelectableEntries.map { it.absolutePath }
        return if (isCurrentTabAllSelected(paths, selected.keys)) {
            paths.forEach { selected.remove(it) }
            false
        } else {
            visibleSelectableEntries.forEach { selected[it.absolutePath] = it }
            true
        }
    }

    fun pruneSelection(
        selected: MutableMap<String, BatchFileEntry>,
        availableByPath: Map<String, BatchFileEntry>,
        blockedPaths: Set<String>,
    ) {
        val it = selected.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            val fresh = availableByPath[entry.key]
            if (fresh == null || entry.key in blockedPaths) {
                it.remove()
            } else {
                entry.setValue(fresh)
            }
        }
    }
}
