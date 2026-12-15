package com.mumaomeme.bilidanmaku.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileBatchSelectionTest {

    private fun xml(name: String, size: Long = 1024L) = BatchFileEntry(
        absolutePath = "/files/output/$name",
        name = name,
        sizeBytes = size,
        isVideo = false,
        videoFormat = null,
    )

    private fun mp4(name: String, size: Long = 10_485_760L) = BatchFileEntry(
        absolutePath = "/files/video/$name",
        name = name,
        sizeBytes = size,
        isVideo = true,
        videoFormat = "mp4",
    )

    private fun flv(name: String, size: Long = 8_388_608L) = BatchFileEntry(
        absolutePath = "/files/video/$name",
        name = name,
        sizeBytes = size,
        isVideo = true,
        videoFormat = "flv",
    )

    @Test
    fun mimeTypeAndShareMimeHandleSingleVideoMixedAndCrossTab() {
        val x1 = xml("a.xml")
        val x2 = xml("b.xml")
        val m1 = mp4("c.mp4")
        val f1 = flv("d.flv")

        assertEquals("text/xml", FileBatchHelper.mimeTypeFor(x1))
        assertEquals("video/mp4", FileBatchHelper.mimeTypeFor(m1))
        assertEquals("video/x-flv", FileBatchHelper.mimeTypeFor(f1))

        assertEquals("text/xml" to listOf("text/xml"), FileBatchHelper.computeShareMime(listOf(x1, x2)))
        assertEquals("video/mp4" to listOf("video/mp4"), FileBatchHelper.computeShareMime(listOf(m1)))
        assertEquals(
            "video/*" to listOf("video/mp4", "video/x-flv"),
            FileBatchHelper.computeShareMime(listOf(m1, f1)),
        )
        assertEquals(
            "*/*" to listOf("video/mp4", "text/xml"),
            FileBatchHelper.computeShareMime(listOf(m1, x1)),
        )
    }

    @Test
    fun shareChooserTitlesCoverSingleXmlVideoAndMixed() {
        val x1 = xml("a.xml")
        val x2 = xml("b.xml")
        val m1 = mp4("c.mp4")
        val f1 = flv("d.flv")

        assertEquals("分享弹幕 XML", FileBatchHelper.formatShareChooserTitle(listOf(x1)))
        assertEquals("分享直播视频", FileBatchHelper.formatShareChooserTitle(listOf(m1)))
        assertEquals("分享 2 个弹幕 XML", FileBatchHelper.formatShareChooserTitle(listOf(x1, x2)))
        assertEquals("分享 2 个直播视频", FileBatchHelper.formatShareChooserTitle(listOf(m1, f1)))
        assertEquals("分享 2 个录制文件", FileBatchHelper.formatShareChooserTitle(listOf(m1, x1)))
    }

    @Test
    fun selectionSummaryFormatsEmptySingleTypeAndCrossTab() {
        val fmt: (Long) -> String = { "${it / 1024}KB" }
        assertEquals(
            "点击卡片勾选，可跨标签选视频与弹幕",
            FileBatchHelper.formatSelectionSummary(emptyList(), fmt),
        )
        assertEquals(
            "已选 2 项 · 3KB",
            FileBatchHelper.formatSelectionSummary(listOf(xml("a.xml", 1024L), xml("b.xml", 2048L)), fmt),
        )
        assertEquals(
            "已选 2 项（1 视频 · 1 弹幕）· 5KB",
            FileBatchHelper.formatSelectionSummary(listOf(mp4("v.mp4", 4096L), xml("a.xml", 1024L)), fmt),
        )
    }

    @Test
    fun batchExportResultFormatsAllCategoriesAndFailures() {
        assertEquals(
            "已导出 3 个 XML 至 Download/BiliDanmaku/",
            FileBatchHelper.formatBatchExportResult(0, 0, 3, 0),
        )
        assertEquals(
            "已保存 2 个 MP4 至相册 Movies/BiliDanmaku/",
            FileBatchHelper.formatBatchExportResult(2, 0, 0, 0),
        )
        assertEquals(
            "已导出 2 个 FLV 至 Download/BiliDanmaku/video/",
            FileBatchHelper.formatBatchExportResult(0, 2, 0, 0),
        )
        assertEquals(
            "已导出 3 个文件（相册 1 · 下载 2）",
            FileBatchHelper.formatBatchExportResult(1, 0, 2, 0),
        )
        assertEquals(
            "已导出 3 个文件至 Download/BiliDanmaku/",
            FileBatchHelper.formatBatchExportResult(0, 1, 2, 0),
        )
        assertEquals(
            "成功导出 2 个，失败 1 个：空间不足",
            FileBatchHelper.formatBatchExportResult(1, 0, 1, 1, "空间不足"),
        )
        assertEquals(
            "批量导出失败（2 个）：权限受限",
            FileBatchHelper.formatBatchExportResult(0, 0, 0, 2, "权限受限"),
        )
    }

    @Test
    fun toggleTabSelectionPreservesOtherTabSelections() {
        val x1 = xml("a.xml")
        val x2 = xml("b.xml")
        val m1 = mp4("c.mp4")

        val selected = linkedMapOf(m1.absolutePath to m1)
        val xmlTab = listOf(x1, x2)

        assertTrue(FileBatchHelper.toggleTabSelection(xmlTab, selected))
        assertEquals(setOf(m1.absolutePath, x1.absolutePath, x2.absolutePath), selected.keys)

        // Toggling XML tab again deselects XMLs but keeps MP4 selected
        assertFalse(FileBatchHelper.toggleTabSelection(xmlTab, selected))
        assertEquals(setOf(m1.absolutePath), selected.keys)
    }

    @Test
    fun pruneSelectionRemovesMissingAndBlockedAndRefreshesSizes() {
        val oldXml = xml("a.xml", 100L)
        val newXml = xml("a.xml", 250L)
        val deletedFlv = flv("gone.flv", 500L)
        val remuxingFlv = flv("remux.flv", 800L)

        val selected = linkedMapOf(
            oldXml.absolutePath to oldXml,
            deletedFlv.absolutePath to deletedFlv,
            remuxingFlv.absolutePath to remuxingFlv,
        )
        val available = mapOf(
            newXml.absolutePath to newXml,
            remuxingFlv.absolutePath to remuxingFlv,
        )
        FileBatchHelper.pruneSelection(selected, available, setOf(remuxingFlv.absolutePath))

        assertEquals(1, selected.size)
        assertEquals(250L, selected[newXml.absolutePath]?.sizeBytes)
    }
}
