package com.mumaomeme.bilidanmaku.ui

import java.io.File
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption

internal object LegacyFileExport {
    fun copy(source: File, directory: File): File =
        write(directory, source.name) { output ->
            source.inputStream().use { it.copyTo(output, 64 * 1024) }
        }

    fun write(directory: File, name: String, writeContents: (OutputStream) -> Unit): File {
        Files.createDirectories(directory.toPath())
        val temporary = Files.createTempFile(directory.toPath(), ".recording-", ".copying")
        try {
            Files.newOutputStream(temporary).use(writeContents)
            val dot = name.lastIndexOf('.')
            val stem = if (dot > 0) name.substring(0, dot) else name
            val extension = if (dot > 0) name.substring(dot) else ""
            // Serialize name selection and commit for exports from this process.
            synchronized(this) {
                var suffix = 0
                while (true) {
                    val targetName = if (suffix == 0) name else "$stem ($suffix)$extension"
                    val target = File(directory, targetName)
                    if (!Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        try {
                            Files.move(temporary, target.toPath())
                            return target
                        } catch (_: FileAlreadyExistsException) {
                            // Another writer claimed this name while the copy was being committed.
                        }
                    }
                    suffix += 1
                }
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}
