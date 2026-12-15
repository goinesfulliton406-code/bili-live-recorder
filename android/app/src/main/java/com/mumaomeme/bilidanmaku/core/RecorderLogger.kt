package com.mumaomeme.bilidanmaku.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

class RecorderLogger(
    private val logDir: File,
    private val maxFileBytes: Long = 2L * 1024L * 1024L,
    private val backupCount: Int = 3,
    private val ringCapacity: Int = 250,
) {
    private val lock = Any()
    private val logFile = File(logDir, "recorder.log")
    private val ring = ArrayDeque<String>(ringCapacity)
    private val _recentLogs = MutableStateFlow<List<String>>(emptyList())
    val recentLogs: StateFlow<List<String>> = _recentLogs.asStateFlow()

    @Volatile
    var minLevel: String = "INFO"

    init {
        logDir.mkdirs()
        loadInitialTail()
    }

    private fun loadInitialTail() {
        if (!logFile.isFile) return
        runCatching {
            val lines = logFile.readLines(StandardCharsets.UTF_8)
            val tail = if (lines.size > ringCapacity) lines.takeLast(ringCapacity) else lines
            synchronized(lock) {
                ring.clear()
                ring.addAll(tail)
                _recentLogs.value = ring.toList()
            }
        }
    }

    private fun levelRank(level: String): Int = when (level.uppercase()) {
        "DEBUG" -> 0
        "INFO" -> 1
        "WARN", "WARNING" -> 2
        "ERROR" -> 3
        else -> 1
    }

    fun debug(tag: String, msg: String) = log("DEBUG", tag, msg)
    fun info(tag: String, msg: String) = log("INFO", tag, msg)
    fun warn(tag: String, msg: String) = log("WARN", tag, msg)
    fun error(tag: String, msg: String, err: Throwable? = null) {
        val full = if (err != null) "$msg: ${err.javaClass.simpleName}: ${err.message}" else msg
        log("ERROR", tag, full)
    }

    fun log(level: String, tag: String, message: String) {
        if (levelRank(level) < levelRank(minLevel)) return
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val line = "${fmt.format(Date())} [${level.uppercase()}] $tag: $message"
        synchronized(lock) {
            if (ring.size >= ringCapacity) {
                ring.removeFirst()
            }
            ring.addLast(line)
            _recentLogs.value = ring.toList()

            runCatching {
                rotateIfNeeded()
                FileOutputStream(logFile, true).use { fos ->
                    fos.write((line + "\n").toByteArray(StandardCharsets.UTF_8))
                }
            }
        }
    }

    fun clearRecentLogs(): Boolean {
        synchronized(lock) {
            ring.clear()
            _recentLogs.value = emptyList()
            var ok = true
            runCatching {
                if (logFile.exists()) {
                    logFile.writeText("", StandardCharsets.UTF_8)
                }
            }.onFailure { ok = false }
            for (i in 1..backupCount) {
                val backup = File(logDir, "recorder.log.$i")
                if (backup.exists() && !backup.delete()) {
                    ok = false
                }
            }
            return ok
        }
    }

    private fun rotateIfNeeded() {
        if (!logFile.exists() || logFile.length() < maxFileBytes) return
        val oldest = File(logDir, "recorder.log.$backupCount")
        if (oldest.exists()) oldest.delete()
        for (i in (backupCount - 1) downTo 1) {
            val src = File(logDir, "recorder.log.$i")
            if (src.exists()) {
                src.renameTo(File(logDir, "recorder.log.${i + 1}"))
            }
        }
        logFile.renameTo(File(logDir, "recorder.log.1"))
    }
}
