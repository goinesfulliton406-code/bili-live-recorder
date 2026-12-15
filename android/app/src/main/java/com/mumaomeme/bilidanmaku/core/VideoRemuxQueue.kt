package com.mumaomeme.bilidanmaku.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

internal class VideoFileBusyException : IOException("该文件正在封装或由其他操作占用")

/** Shared by background segment finalization and the Files tab. */
internal class VideoRemuxQueue(
    private val scope: CoroutineScope,
    private val remux: (File, ((Float) -> Unit)?) -> File = { source, progress ->
        FlvToMp4Remuxer.remux(source, onProgress = progress)
    },
    private val onChanged: (Set<String>) -> Unit = {},
) {
    private val lock = Any()
    private val pending = mutableSetOf<String>()
    private val users = mutableMapOf<String, CompletableDeferred<Unit>>()
    private var tail: Deferred<File>? = null

    fun enqueue(
        source: File,
        deleteSource: Boolean,
        logger: RecorderLogger?,
        onProgress: ((Float) -> Unit)? = null,
    ): Deferred<File> {
        val path = pathOf(source)
        return synchronized(lock) {
            if (!pending.add(path)) throw IOException("该文件正在等待或进行 MP4 封装")
            val previous = tail
            val currentUser = users[path]
            val job = scope.async(start = CoroutineStart.LAZY) {
                previous?.join()
                currentUser?.await()
                check(source.isFile) { "源视频文件已不存在" }
                convert(source, deleteSource, logger, onProgress)
            }
            tail = job
            onChanged(pending.toSet())
            job.invokeOnCompletion {
                synchronized(lock) {
                    pending.remove(path)
                    if (tail === job) tail = null
                    onChanged(pending.toSet())
                }
            }
            job.start()
            job
        }
    }

    private fun convert(
        source: File,
        deleteSource: Boolean,
        logger: RecorderLogger?,
        onProgress: ((Float) -> Unit)?,
    ): File {
        val result = try {
            remux(source, onProgress)
        } catch (err: Exception) {
            logger?.warn("VideoRemux", "MP4 封装失败，FLV 已保留：${source.name} · ${err.message}")
            throw err
        }
        if (deleteSource) {
            if (!runCatching { source.delete() }.getOrDefault(false)) {
                logger?.warn("VideoRemux", "MP4 已生成，无法删除原 FLV：${source.name}")
            }
        }
        logger?.info("VideoRemux", "已完成 MP4 封装：${result.name}")
        return result
    }

    fun isRemuxing(file: File): Boolean = synchronized(lock) { pathOf(file) in pending }

    fun <T> withFileAccess(file: File, action: (File) -> T): T {
        val path = pathOf(file)
        val released = CompletableDeferred<Unit>()
        synchronized(lock) {
            if (path in pending || path in users) throw VideoFileBusyException()
            if (!file.isFile) throw RecordingFileMissingException()
            users[path] = released
        }
        try {
            return action(file)
        } finally {
            synchronized(lock) { users.remove(path) }
            released.complete(Unit)
        }
    }

    suspend fun deleteVideo(file: File): Boolean = withContext(Dispatchers.IO) {
        try {
            withFileAccess(file, File::delete)
        } catch (_: VideoFileBusyException) {
            false
        } catch (_: RecordingFileMissingException) {
            false
        }
    }

    private fun pathOf(file: File): String = file.absoluteFile.normalize().path
}
