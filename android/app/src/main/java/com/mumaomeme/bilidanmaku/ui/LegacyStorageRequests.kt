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
    enum class Kind { EXPORT, BATCH_EXPORT, SAVE_QR }

    data class Request(val id: String, val kind: Kind, val entries: List<BatchFileEntry>, val qr: File?)

    var pending: Request? = null
        private set

    fun begin(kind: Kind, entries: List<BatchFileEntry> = emptyList(), bitmap: Bitmap? = null): Boolean {
        if (pending != null) return false
        val id = UUID.randomUUID().toString()
        val manifest = manifest(id)
        val qr = bitmap?.let { qrFile(id) }
        try {
            check(directory.isDirectory || directory.mkdirs()) { "无法保存授权请求" }
            if (bitmap != null && qr != null) {
                qr.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            }
            val keys = entries.map { FileBatchHelper.selectionKey(it.name, it.isVideo) }
            manifest.writeText(JSONObject().put("kind", kind.name).put("files", JSONArray(keys)).toString())
            pending = Request(id, kind, entries.toList(), qr)
            return true
        } catch (err: Exception) {
            manifest.delete()
            qr?.delete()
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
            Request(id, pendingKind, entries, if (pendingKind == Kind.SAVE_QR) qrFile(id) else null)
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

    companion object {
        private val VALID_ID = Regex("[0-9a-f-]{36}")
    }
}
