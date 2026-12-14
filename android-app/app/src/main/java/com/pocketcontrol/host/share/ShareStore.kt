package com.pocketcontrol.host.share

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 系统分享收藏夹：能还原出原文件路径就只记一条索引，不复制；
 * 拿不到路径（微信临时文件、网盘等）才复制到「下载/随手控/分享」。
 * 7 天过期；清空和过期只删我们复制出来的副本，原文件一律不动。
 */
object ShareStore {

    data class Item(
        val id: Int,
        val name: String,
        val path: String,
        val size: Long,
        val mtime: Long,
        val addedAt: Long,
        val copy: Boolean,
        val uri: String?
    )

    data class Result(val ok: Boolean, val copied: Boolean, val name: String, val error: String? = null)

    private const val TTL_MS = 7L * 24 * 60 * 60 * 1000
    private const val FILE_NAME = "share_index.json"
    private const val MAX_ITEMS = 300
    private const val INBOX_REL = "随手控/分享"

    @Synchronized
    fun list(ctx: Context): List<Item> {
        val items = load(ctx)
        val kept = prune(ctx, items)
        if (kept.size != items.size) save(ctx, kept)
        return kept.sortedByDescending { it.addedAt }
    }

    @Synchronized
    fun clear(ctx: Context): Int {
        val items = load(ctx)
        for (it in items) if (it.copy) deleteCopy(ctx, it)
        save(ctx, mutableListOf())
        return items.size
    }

    fun inboxDir(ctx: Context): File =
        if (Build.VERSION.SDK_INT >= 29)
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), INBOX_REL)
        else File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "share")

    fun inboxPath(ctx: Context): String = inboxDir(ctx).absolutePath

    fun addFromShare(ctx: Context, uri: Uri): Result {
        val suppliedName = displayName(ctx, uri)
        val src = resolveSource(ctx, uri)
        if (src != null) {
            addEntry(ctx, Item(0, suppliedName.ifBlank { src.name }, src.absolutePath,
                src.length(), src.lastModified(), 0, copy = false, uri = null))
            return Result(true, copied = false, name = src.name)
        }
        // 来源是临时文件/网盘：不复制就随时可能失效
        val sizeHint = querySize(ctx, uri)
        if (sizeHint > 0) {
            findCopy(ctx, suppliedName, sizeHint)?.let {
                touch(ctx, it.id)
                return Result(true, copied = true, name = it.name)
            }
        }
        val copied = copyInbox(ctx, uri, suppliedName) ?: return Result(false, false, suppliedName, "无法读取来源文件")
        addEntry(ctx, Item(0, copied.first.name, copied.first.absolutePath,
            copied.first.length(), copied.first.lastModified(), 0, copy = true, uri = copied.second?.toString()))
        return Result(true, copied = true, name = copied.first.name)
    }

    // ================= 索引读写 =================

    private fun indexFile(ctx: Context) = File(ctx.filesDir, FILE_NAME)

    private fun load(ctx: Context): MutableList<Item> = try {
        val f = indexFile(ctx)
        if (!f.exists()) mutableListOf() else {
            val arr = JSONObject(f.readText(Charsets.UTF_8)).optJSONArray("items") ?: JSONArray()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                if (o.optString("path").isBlank()) return@mapNotNull null
                Item(
                    o.optInt("id"), o.optString("name"), o.optString("path"),
                    o.optLong("size"), o.optLong("mtime"), o.optLong("addedAt"),
                    o.optBoolean("copy"), o.optString("uri").ifBlank { null }
                )
            }.toMutableList()
        }
    } catch (_: Throwable) {
        mutableListOf()
    }

    private fun save(ctx: Context, items: List<Item>) {
        try {
            val arr = JSONArray()
            for (it in items) arr.put(JSONObject()
                .put("id", it.id).put("name", it.name).put("path", it.path)
                .put("size", it.size).put("mtime", it.mtime).put("addedAt", it.addedAt)
                .put("copy", it.copy).put("uri", it.uri ?: ""))
            val f = indexFile(ctx)
            val tmp = File(f.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(JSONObject().put("v", 1).put("items", arr).toString(), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Throwable) {}
    }

    @Synchronized
    private fun addEntry(ctx: Context, item: Item) {
        val items = prune(ctx, load(ctx))
        if (!item.copy) {
            val i = items.indexOfFirst { !it.copy && it.path == item.path }
            if (i >= 0) {
                items[i] = items[i].copy(addedAt = now(), name = item.name, size = item.size, mtime = item.mtime)
                save(ctx, items)
                return
            }
        }
        val id = (items.maxOfOrNull { it.id } ?: 0) + 1
        items.add(item.copy(id = id, addedAt = now()))
        while (items.size > MAX_ITEMS) {
            val old = items.removeAt(0)
            if (old.copy) deleteCopy(ctx, old)
        }
        save(ctx, items)
    }

    @Synchronized
    private fun touch(ctx: Context, id: Int) {
        val items = load(ctx)
        val i = items.indexOfFirst { it.id == id }
        if (i < 0) return
        items[i] = items[i].copy(addedAt = now())
        save(ctx, items)
    }

    @Synchronized
    private fun findCopy(ctx: Context, name: String, size: Long): Item? =
        load(ctx).firstOrNull { it.copy && it.name == name && it.size == size && File(it.path).isFile }

    private fun prune(ctx: Context, items: MutableList<Item>): MutableList<Item> {
        val now = now()
        val kept = mutableListOf<Item>()
        for (it in items) {
            if (it.addedAt <= 0 || now - it.addedAt > TTL_MS) {
                if (it.copy) deleteCopy(ctx, it)
                continue
            }
            kept += it
        }
        return kept
    }

    /** 只删分享目录里由我们复制出来的文件；原文件（copy=false）永远不动 */
    private fun deleteCopy(ctx: Context, item: Item) {
        if (!item.copy) return
        try {
            val dir = inboxDir(ctx).canonicalFile
            val f = File(item.path).canonicalFile
            if (f.path.startsWith(dir.path + File.separator)) {
                try { if (f.exists()) f.delete() } catch (_: Throwable) {}
                item.uri?.let { try { ctx.contentResolver.delete(Uri.parse(it), null, null) } catch (_: Throwable) {} }
                return
            }
        } catch (_: Throwable) {}
        item.uri?.let { try { ctx.contentResolver.delete(Uri.parse(it), null, null) } catch (_: Throwable) {} }
    }

    private fun now() = System.currentTimeMillis()

    // ================= 来源解析：能找到原文件就不复制 =================

    private fun resolveSource(ctx: Context, uri: Uri): File? {
        val raw = try {
            when (uri.scheme) {
                "file" -> uri.path
                "content" -> when (uri.authority) {
                    "com.android.externalstorage.documents" -> externalDocPath(uri)
                    "com.android.providers.media.documents" -> mediaDocPath(ctx, uri)
                    "com.android.providers.downloads.documents" -> downloadsDocPath(ctx, uri)
                    else -> dataColumn(ctx, uri)
                }
                else -> null
            }
        } catch (_: Throwable) { null } ?: return null
        return try {
            val f = File(raw).canonicalFile
            val root = Environment.getExternalStorageDirectory().canonicalFile
            if (!f.path.startsWith(root.path + File.separator)) return null
            if (!f.isFile || !f.canRead()) return null
            f
        } catch (_: Throwable) { null }
    }

    /** externalstorage 提供者：docId 形如 primary:DCIM/Camera/a.jpg */
    private fun externalDocPath(uri: Uri): String? {
        val id = DocumentsContract.getDocumentId(uri)
        val sep = id.indexOf(':')
        if (sep <= 0) return null
        val volume = id.substring(0, sep)
        val rel = id.substring(sep + 1)
        if (volume != "primary" && volume != "home") return null
        return File(Environment.getExternalStorageDirectory(), rel).absolutePath
    }

    /** 相册/视频/音频/下载的 documents URI：image:123 → MediaStore _data */
    private fun mediaDocPath(ctx: Context, uri: Uri): String? {
        val id = DocumentsContract.getDocumentId(uri)
        val docId = id.substringAfter(':', id)
        if (docId.isBlank()) return null
        return try {
            ctx.contentResolver.query(
                MediaStore.Files.getContentUri("external"),
                arrayOf(MediaStore.MediaColumns.DATA),
                "${MediaStore.MediaColumns._ID}=?", arrayOf(docId), null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (_: Throwable) { null }
    }

    private fun downloadsDocPath(ctx: Context, uri: Uri): String? {
        val id = DocumentsContract.getDocumentId(uri)
        if (id.startsWith("raw:")) return id.removePrefix("raw:")
        if (Build.VERSION.SDK_INT < 29) return null
        return try {
            ctx.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns.DATA),
                "${MediaStore.MediaColumns._ID}=?", arrayOf(id), null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (_: Throwable) { null }
    }

    private fun dataColumn(ctx: Context, uri: Uri): String? = try {
        ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    } catch (_: Throwable) { null }

    private fun displayName(ctx: Context, uri: Uri): String {
        val n = try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (_: Throwable) { null }
        return sanitize(n ?: uri.lastPathSegment ?: "文件")
    }

    private fun querySize(ctx: Context, uri: Uri): Long = try {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
            ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L }
            ?: -1L
    } catch (_: Throwable) { -1L }

    // ================= 复制兜底 =================

    private fun copyInbox(ctx: Context, uri: Uri, name: String): Pair<File, Uri?>? {
        return try {
            if (Build.VERSION.SDK_INT >= 29) copyViaMediaStore(ctx, uri, name)
            else {
                val dir = inboxDir(ctx).apply { mkdirs() }
                val f = uniqueFile(dir, name)
                val ins = ctx.contentResolver.openInputStream(uri)
                if (ins == null) null else {
                    ins.use { i -> f.outputStream().use { out -> i.copyTo(out, 256 * 1024) } }
                    f to null
                }
            }
        } catch (_: Throwable) { null }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun copyViaMediaStore(ctx: Context, uri: Uri, name: String): Pair<File, Uri?>? {
        val resolver = ctx.contentResolver
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(name))
            put(MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/" + INBOX_REL)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val item = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: return null
        return try {
            resolver.openInputStream(uri)?.use { ins ->
                resolver.openOutputStream(item)?.use { out -> ins.copyTo(out, 256 * 1024) }
                    ?: throw IllegalStateException("openOutputStream 失败")
            } ?: throw IllegalStateException("openInputStream 失败")
            // 收尾：不清 IS_PENDING 会留下 .pending- 临时名
            resolver.update(item, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null)
            val actual = try {
                resolver.query(item, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
                    ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            } catch (_: Throwable) { null } ?: name
            File(inboxDir(ctx), actual) to item
        } catch (_: Throwable) {
            try { resolver.delete(item, null, null) } catch (_: Throwable) {}
            null
        }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var i = 1
        while (f.exists()) {
            val n = if (ext.isEmpty()) "$base ($i)" else "$base ($i).$ext"
            f = File(dir, n)
            i++
        }
        return f
    }

    private fun sanitize(name: String): String {
        val s = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().trim('.')
        return s.ifBlank { "文件" }.take(180)
    }

    private fun mimeOf(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
}
