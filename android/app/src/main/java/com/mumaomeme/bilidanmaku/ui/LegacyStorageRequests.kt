package com.mumaomeme.bilidanmaku.ui

import android.graphics.Bitmap
import com.mumaomeme.bilidanmaku.core.BatchFileEntry
import com.mumaomeme.bilidanmaku.core.FileBatchHelper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal class LegacyStorageRequests(
    private val directory: File,
    private val videoDir: File,
    private val xmlDir: File,
) {
    enum class Kind { EXPORT, BATCH_EXPORT, SAVE_QR, EXPORT_ASS }

    data class Request(
        val id: String,
        val kind: Kind,
        val entries: List<BatchFileEntry>,
        val qr: File?,
        val assFile: File? = null,
    )

    var pending: Request? = null
        private set

    fun begin(
        kind: Kind,
        entries: List<BatchFileEntry> = emptyList(),
        bitmap: Bitmap? = null,
        assSource: File? = null,
    ): Boolean {
        if (pending != null) return false
        val id = UUID.randomUUID().toString()
        val manifest = manifest(id)
        val qr = bitmap?.let { qrFile(id) }
        val stagedAss = assSource?.let { assFile(id, it.name) }
        try {
            check(directory.isDirectory || directory.mkdirs()) { "无法保存授权请求" }
            if (bitmap != null && qr != null) {
                qr.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            }
            if (assSource != null && stagedAss != null) {
                stagedAss.parentFile?.mkdirs()
                assSource.copyTo(stagedAss, overwrite = true)
            }
            val keys = entries.map { FileBatchHelper.selectionKey(it.name, it.isVideo) }
            val json = JSONObject().put("kind", kind.name).put("files", JSONArray(keys))
            if (stagedAss != null) {
                json.put("ass_name", stagedAss.name)
            }
            manifest.writeText(json.toString())
            pending = Request(id, kind, entries.toList(), qr, stagedAss)
            return true
        } catch (err: Exception) {
            manifest.delete()
            qr?.delete()
            stagedAss?.let {
                it.delete()
                it.parentFile?.delete()
            }
            throw err
        }
    }

    fun restore(id: String?, kind: String?) {
        if (pending != null || id == null || kind == null || !VALID_ID.matches(id)) return
        pending = runCatching {
            val data = JSONObject(manifest(id).readText())
            val pendingKind = Kind.valueOf(kind)
            check(data.getString("kind") == kind)
            val keys = data.getJSONArray("files")
            val entries = (0 until keys.length()).map { index -> requireNotNull(FileBatchHelper.entryForKey(keys.getString(index), videoDir, xmlDir)) }
            val restoredAss = if (pendingKind == Kind.EXPORT_ASS) {
                val assName = data.optString("ass_name", "").takeIf {
                    it.isNotEmpty() && !it.contains('/') && !it.contains('\\') && it != "." && it != ".."
                }
                assName?.let { assFile(id, it) }?.takeIf { it.isFile }
            } else null
            if (pendingKind == Kind.EXPORT_ASS && restoredAss == null) return@runCatching null
            Request(id, pendingKind, entries, if (pendingKind == Kind.SAVE_QR) qrFile(id) else null, restoredAss)
        }.getOrNull()
    }

    fun consume(): Request? {
        val request = pending ?: return null
        // Delete the restore reference before handing off the operation.
        val manifest = manifest(request.id)
        check(!manifest.exists() || manifest.delete()) { "无法清理授权记录" }
        pending = null
        return request
    }

    private fun manifest(id: String) = File(directory, "$id.json")
    private fun qrFile(id: String) = File(directory, "$id.png")
    private fun assFile(id: String, name: String) = File(File(directory, "ass-$id"), name)

    companion object {
        private val VALID_ID = Regex("[0-9a-f-]{36}")
    }
}
