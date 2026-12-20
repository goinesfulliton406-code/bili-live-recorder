package com.mumaomeme.bilidanmaku.core

import java.io.File
import java.io.PrintWriter
import java.io.Writer
import java.time.Instant

/** Independent of the recorder and its coroutine dispatcher, even during app startup. */
internal class LastCrashLog(
    directory: File,
    private val device: String,
    private val sdk: Int,
    private val version: String,
    private val previous: Thread.UncaughtExceptionHandler,
) : Thread.UncaughtExceptionHandler {
    private val file = File(directory, "last_crash.log")

    override fun uncaughtException(thread: Thread, error: Throwable) {
        try {
            record(thread, error)
        } catch (_: Throwable) {
            // Failure to write must never replace the original crash.
        } finally {
            previous.uncaughtException(thread, error)
        }
    }

    private fun record(thread: Thread, error: Throwable) {
        val text = StringBuilder()
        val bounded = object : Writer() {
            override fun write(buf: CharArray, off: Int, len: Int) {
                val count = minOf(len, LIMIT - text.length)
                if (count > 0) text.append(buf, off, count)
            }
            override fun flush() = Unit
            override fun close() = Unit
        }
        PrintWriter(bounded).use {
            it.println("时间 ${Instant.now()} · $device · Android SDK $sdk")
            it.println("应用 $version · 线程 ${thread.name}")
            error.printStackTrace(it)
        }
        val sanitized = text.lineSequence().joinToString("\n", transform = DiagnosticLogRedactor::redact)
        synchronized(this) {
            ConfigStore.atomicWriteText(file, sanitized.take(LIMIT))
        }
    }

    fun read(): String? = runCatching {
        if (!file.isFile || file.length() > 4L * LIMIT) return null
        file.readText().trim().takeIf { it.isNotBlank() }
    }.getOrNull()

    @Synchronized
    fun clear(): Boolean = runCatching { !file.exists() || file.delete() }.getOrDefault(false)

    private companion object { const val LIMIT = 32 * 1024 }
}
