package com.mumaomeme.bilidanmaku.core

import com.mumaomeme.bilidanmaku.ui.LegacyFileExport
import com.mumaomeme.bilidanmaku.ui.LegacyStorageRequests
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class FileOperationsIntegrationTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun legacyExportsPreserveExistingContentsAndConcurrentCopiesGetDistinctNames() = runBlocking {
        val source = temp.newFile("chapter.part.xml").apply { writeText("new recording") }
        val download = temp.newFolder()
        val original = File(download, source.name).apply { writeText("old recording") }
        val first = async(Dispatchers.IO) { LegacyFileExport.copy(source, download) }
        val second = async(Dispatchers.IO) { LegacyFileExport.copy(source, download) }
        val copies = listOf(first.await(), second.await())
        assertEquals(setOf("chapter.part (1).xml", "chapter.part (2).xml"), copies.map { it.name }.toSet())
        assertTrue(copies.all { it.readText() == "new recording" })
        assertEquals("old recording", original.readText())
        assertFalse(download.listFiles()!!.any { it.name.endsWith(".copying") })
    }

    @Test
    fun failedDiskWriteDoesNotLeaveTemporaryCopyOrOverwriteOriginal() {
        val download = temp.newFolder()
        val original = File(download, "clip.flv").apply { writeText("original") }
        val error = runCatching {
            LegacyFileExport.write(download, original.name) { out ->
                out.write(4)
                throw IOException("disk error")
            }
        }.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals(listOf(original), download.listFiles()!!.toList())
        assertEquals("original", original.readText())
    }

    @Test
    fun batchProgressSurvivesRebindingAndKeepsOnlyFailedEntries() = runTest {
        val first = entry("first.xml")
        val failure = entry("busy.flv", video = true)
        val last = entry("last.xml")
        val releaseLast = CompletableDeferred<Unit>()
        val calls = mutableListOf<BatchFileEntry>()
        val controller = FileBatchController(this) { _, entry ->
            calls.add(entry)
            if (entry == failure) throw VideoFileBusyException()
            if (entry == last) releaseLast.await()
        }
        controller.restoreSelection(true, listOf(first, failure, last))
        assertNotNull(controller.start(FileBatchKind.EXPORT, listOf(first, failure, last, first)))
        runCurrent()
        assertTrue(controller.state.value.running)
        assertEquals(2, controller.state.value.processed)
        assertEquals(listOf(first), controller.state.value.succeeded)
        assertTrue(controller.state.value.failed.single().busy)
        assertNull(controller.start(FileBatchKind.DELETE, listOf(first)))

        controller.restoreSelection(true, listOf(first))
        assertEquals(setOf(failure, last), controller.selectedFiles().values.toSet())
        releaseLast.complete(Unit)
        advanceUntilIdle()
        val completed = controller.state.value
        assertFalse(completed.running)
        assertEquals(listOf(first, failure, last), calls)
        assertEquals(listOf(first, last), completed.succeeded)
        assertEquals(listOf(failure), controller.selectedFiles().values.toList())
        assertTrue(controller.selectionMode)
        assertTrue(controller.consumeCompletion(completed.completion!!))
        assertFalse(controller.consumeCompletion(completed.completion))
    }

    @Test
    fun batchCancellationPropagatesAndPreservesUncommittedSelection() = runTest {
        val first = entry("committed.xml")
        val second = entry("pending.xml")
        val third = entry("not-started.xml")
        val called = mutableListOf<BatchFileEntry>()
        val hold = CompletableDeferred<Unit>()
        val controller = FileBatchController(this) { _, entry ->
            called.add(entry)
            if (entry == second) hold.await()
        }
        val job = requireNotNull(controller.start(FileBatchKind.DELETE, listOf(first, second, third)))
        var cause: Throwable? = null
        job.invokeOnCompletion { cause = it }
        runCurrent()
        job.cancelAndJoin()
        assertTrue(cause is CancellationException)
        assertEquals(listOf(first, second), called)
        assertEquals(listOf(first), controller.state.value.succeeded)
        assertTrue(controller.state.value.failed.isEmpty())
        assertEquals(setOf(second, third), controller.selectedFiles().values.toSet())
        assertTrue(controller.state.value.completion!!.cancelled)
    }

    @Test
    fun autoRemuxWaitsForProtectedCopyAndBlocksOtherReadsAndDeletes() = runBlocking {
        val folder = temp.newFolder()
        val source = File(folder, "video.flv").apply { writeText("recorded bytes") }
        val download = File(folder, "exports")
        val entered = CompletableDeferred<Unit>()
        val allowCopy = CountDownLatch(1)
        val allowRemux = CountDownLatch(1)
        val remuxEntered = CompletableDeferred<Unit>()
        val queue = VideoRemuxQueue(CoroutineScope(coroutineContext + Dispatchers.IO), remux = { file, _ ->
            remuxEntered.complete(Unit)
            check(allowRemux.await(5, TimeUnit.SECONDS))
            File(folder, "video.mp4").apply { writeText(file.readText()) }
        })
        val copy = async(Dispatchers.IO) {
            queue.withFileAccess(source) { protected ->
                entered.complete(Unit)
                check(allowCopy.await(5, TimeUnit.SECONDS))
                LegacyFileExport.copy(protected, download)
            }
        }
        withTimeout(5_000) { entered.await() }
        val remux = queue.enqueue(source, deleteSource = true, logger = null)
        try {
            assertTrue(queue.isRemuxing(source))
            assertFalse(remuxEntered.isCompleted)
            assertFalse(queue.deleteVideo(source))
            assertTrue(runCatching { queue.withFileAccess(source, File::readText) }.exceptionOrNull() is VideoFileBusyException)
            allowCopy.countDown()
            assertEquals("recorded bytes", withTimeout(5_000) { copy.await() }.readText())
            withTimeout(5_000) { remuxEntered.await() }
            assertFalse(queue.deleteVideo(source))
        } finally {
            allowCopy.countDown()
            allowRemux.countDown()
        }
        assertEquals("recorded bytes", withTimeout(5_000) { remux.await() }.readText())
        assertFalse(source.exists())
        assertFalse(queue.isRemuxing(source))
        assertTrue(runCatching { queue.withFileAccess(source, File::readText) }.isFailure)
    }

    @Test
    fun permissionRequestRestoresEveryTargetAndConsumesOnlyOnce() {
        val cache = temp.newFolder()
        val video = temp.newFolder()
        val xml = temp.newFolder()
        val entries = List(125) { index -> File(if (index % 2 == 0) video else xml, "item-$index.xml") }
            .map { BatchFileEntry(it.absolutePath, it.name, 0L, it.parentFile == video) }
        val original = LegacyStorageRequests(cache, video, xml)
        assertTrue(original.begin(LegacyStorageRequests.Kind.BATCH_EXPORT, entries))
        assertFalse(original.begin(LegacyStorageRequests.Kind.EXPORT, entries.take(1)))
        val pending = requireNotNull(original.pending)
        val recreated = LegacyStorageRequests(cache, video, xml)
        recreated.restore(pending.id, pending.kind.name)
        assertEquals(entries, recreated.consume()?.entries)
        assertNull(recreated.consume())
        recreated.restore(pending.id, pending.kind.name)
        assertNull(recreated.pending)
    }

    @Test
    fun sharingAndSavedStateApplyIndependentSizeLimits() {
        assertTrue(FileBatchHelper.fitsSharePayload(List(50) { "content://recordings/file-$it.xml" }))
        assertFalse(FileBatchHelper.fitsSharePayload(List(51) { "content://recordings/file-$it.xml" }))
        assertFalse(FileBatchHelper.fitsSharePayload(List(40) { "content://" + "x".repeat(1_024) }))
        val keys = FileBatchHelper.savedSelectionKeys(
            sequenceOf("v/" + "x".repeat(3_000)) + generateSequence(0) { it + 1 }.map { "v/item-$it.flv" },
        )
        assertEquals(100, keys.size)
        assertEquals("v/item-0.flv", keys.first())
    }

    @Test
    fun diagnosticRedactionKeepsMeaningfulLogsButRemovesCredentials() {
        val cookie = DiagnosticLogRedactor.redact("[WARN] Cookie: SESSDATA=secret; unsupported=value")
        val auth = DiagnosticLogRedactor.redact("[ERROR] Authorization: Bearer sensitive")
        val json = DiagnosticLogRedactor.redact("""[INFO] {"token":"private","code":-412}""")
        assertFalse(cookie.contains("secret") || cookie.contains("value"))
        assertFalse(auth.contains("sensitive"))
        assertFalse(json.contains("private"))
        assertTrue(json.contains("-412"))
    }

    private fun entry(name: String, video: Boolean = false): BatchFileEntry =
        BatchFileEntry(File(temp.root, name).absolutePath, name, 0L, video)
}
