package com.mumaomeme.bilidanmaku.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException

internal enum class FileBatchKind { EXPORT, DELETE }

internal class RecordingFileMissingException : IOException("文件已不存在")

internal data class FileBatchFailure(
    val entry: BatchFileEntry,
    val message: String,
    val busy: Boolean,
    val missing: Boolean,
)

internal data class FileBatchState(
    val kind: FileBatchKind? = null,
    val total: Int = 0,
    val succeeded: List<BatchFileEntry> = emptyList(),
    val failed: List<FileBatchFailure> = emptyList(),
    val running: Boolean = false,
    val completion: Completion? = null,
) {
    val processed: Int get() = succeeded.size + failed.size

    class Completion(val cancelled: Boolean)
}

internal class FileBatchController(
    private val scope: CoroutineScope,
    private val process: suspend (FileBatchKind, BatchFileEntry) -> Unit,
) {
    private val lock = Any()
    private val _state = MutableStateFlow(FileBatchState())
    val state = _state.asStateFlow()
    private val selected = LinkedHashMap<String, BatchFileEntry>()
    private var selecting = false
    private var restoredSelection = false

    fun restoreSelection(enabled: Boolean, entries: List<BatchFileEntry>) = synchronized(lock) {
        if (restoredSelection) return
        restoredSelection = true
        selecting = enabled
        if (enabled) entries.forEach { selected[it.absolutePath] = it }
    }

    fun isSelected(path: String): Boolean = synchronized(lock) { path in selected }

    var selectionMode: Boolean
        get() = synchronized(lock) { selecting }
        set(value) = synchronized(lock) {
            if (!_state.value.running) {
                selecting = value
                if (!value) selected.clear()
            }
        }

    fun selectedFiles(): Map<String, BatchFileEntry> = synchronized(lock) { LinkedHashMap(selected) }

    fun updateSelection(change: (MutableMap<String, BatchFileEntry>) -> Unit) = synchronized(lock) {
        if (!_state.value.running) change(selected)
    }

    fun start(kind: FileBatchKind, entries: List<BatchFileEntry>): Job? = synchronized(lock) {
        if (_state.value.running || entries.isEmpty()) return null
        val targets = entries.distinctBy { it.absolutePath }
        selecting = true
        selected.clear()
        targets.forEach { selected[it.absolutePath] = it }
        _state.value = FileBatchState(kind = kind, total = targets.size, running = true)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            for (entry in targets) {
                currentCoroutineContext().ensureActive()
                val failure = try {
                    process(kind, entry)
                    null
                } catch (err: CancellationException) {
                    throw err
                } catch (err: Exception) {
                    FileBatchFailure(
                        entry,
                        err.message ?: err.javaClass.simpleName,
                        busy = err is VideoFileBusyException,
                        missing = err is RecordingFileMissingException,
                    )
                }
                // Record the committed result before any further suspension or cancellation check.
                synchronized(lock) {
                    val state = _state.value
                    if (failure == null) {
                        selected.remove(entry.absolutePath)
                        _state.value = state.copy(succeeded = state.succeeded + entry)
                    } else {
                        _state.value = state.copy(failed = state.failed + failure)
                    }
                }
            }
        }
        job.invokeOnCompletion { error ->
            synchronized(lock) {
                selecting = selected.isNotEmpty()
                _state.value = _state.value.copy(running = false, completion = FileBatchState.Completion(error != null))
            }
        }
        job.start()
        job
    }

    fun consumeCompletion(completion: FileBatchState.Completion): Boolean = synchronized(lock) {
        if (_state.value.completion !== completion) return false
        _state.value = FileBatchState()
        true
    }
}
