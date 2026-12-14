package com.angler.pdftool.core.checkpoint

import android.util.Log
import com.angler.pdftool.core.io.FileAccess
import com.angler.pdftool.core.pdf.HAlign
import com.angler.pdftool.core.pdf.PageRef
import com.angler.pdftool.core.pdf.ScaleMode
import com.angler.pdftool.core.pdf.SizeBase
import com.angler.pdftool.core.pdf.SizeStrategy
import com.angler.pdftool.core.pdf.VAlign
import com.tom_roush.pdfbox.pdmodel.PDDocument
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * 检查点存储 —— 合并/导出到一半被杀，重开后能继续。
 *
 * ## 目录结构
 * ```
 * cacheDir/checkpoints/<jobId>/
 * ├─ manifest.json    进度清单（tmp + rename 原子写）
 * └─ partial.pdf      已完成部分的中间结果（tmp + rename 原子替换）
 * ```
 *
 * ## 为什么可行
 * 有磁盘溢出缓冲后，中间状态本来就在磁盘上；再补一个进度清单就能续传。
 *
 * ## 失效条件（自动作废，避免用坏数据续传）
 * - 源文件被删 / 大小或 mtime 变了
 * - 检查点超过 7 天
 * - partial.pdf 打不开
 * - 签名（页列表 + 尺寸策略）对不上
 */
class CheckpointStore(private val fileAccess: FileAccess) {

    companion object {
        private const val TAG = "CheckpointStore"

        private const val MANIFEST = "manifest.json"
        private const val PARTIAL = "partial.pdf"
        /** 超过 7 天作废 */
        private const val MAX_AGE_MS = 7L * 24 * 3600 * 1000
        /** 总配额 1 GB，超了按时间删最旧 */
        private const val MAX_TOTAL_BYTES = 1024L * 1024 * 1024
    }

    /** 用 FileAccess 统一管理的目录，这样「清理缓存」能一并清掉 */
    private val rootDir: File
        get() = fileAccess.checkpointDir

    // ---------------------------------------------------------------- 数据

    data class SourceRef(
        val path: String,
        val pageIndex: Int,
        val name: String,
        val srcSize: Long,
        val srcMtime: Long,
    )

    data class Manifest(
        val jobId: String,
        val signature: String,
        val createdAt: Long,
        val updatedAt: Long,
        val sources: List<SourceRef>,
        val strategy: SizeStrategy,
        /** 已导入的页数 */
        val importedCount: Int,
        /** 下一张要导入的 sources 下标 */
        val nextIndex: Int,
    ) {
        val totalPages: Int get() = sources.size
        val isComplete: Boolean get() = nextIndex >= sources.size
    }

    data class Session(val manifest: Manifest, val dir: File) {
        val jobId: String get() = manifest.jobId
        val partialFile: File get() = File(dir, PARTIAL)
    }

    // ---------------------------------------------------------------- 签名

    /** 页列表 + 尺寸策略 → 稳定签名（用于判断"是不是同一次任务"） */
    fun signatureOf(pages: List<PageRef>, strategy: SizeStrategy): String {
        val sb = StringBuilder()
        sb.append(strategy.base).append('|')
            .append(strategy.hAlign).append('|')
            .append(strategy.vAlign).append('|')
            .append(strategy.scale).append('|')
        pages.forEach { p ->
            sb.append(p.source.absolutePath).append('#').append(p.pageIndex).append(';')
        }
        val md = MessageDigest.getInstance("MD5")
        return md.digest(sb.toString().toByteArray()).joinToString("") { "%02x".format(it) }
    }

    // ---------------------------------------------------------------- 生命周期

    /** 新建检查点会话（会先清理旧的同名/过期项） */
    fun begin(pages: List<PageRef>, strategy: SizeStrategy): Session {
        cleanupExpired()

        val sig = signatureOf(pages, strategy)

        // 同一签名只保留一份（必须先清理，再建新目录：
        // cleanupExpired 会把「没有 manifest 的目录」视为垃圾删掉）
        findPending(sig)?.let { discard(it) }

        val jobId = sig.take(8) + "_" + System.currentTimeMillis()
        val dir = File(rootDir, jobId)
        if (!dir.exists() && !dir.mkdirs()) {
            Log.w(TAG, "创建检查点目录失败: ${dir.absolutePath}")
        }

        val sources = pages.map { p ->
            SourceRef(
                path = p.source.absolutePath,
                pageIndex = p.pageIndex,
                name = p.sourceName,
                srcSize = p.source.length(),
                srcMtime = p.source.lastModified(),
            )
        }
        val now = System.currentTimeMillis()
        val manifest = Manifest(
            jobId = jobId,
            signature = sig,
            createdAt = now,
            updatedAt = now,
            sources = sources,
            strategy = strategy,
            importedCount = 0,
            nextIndex = 0,
        )
        writeManifest(dir, manifest)
        Log.i(TAG, "checkpoint begin job=$jobId pages=${pages.size}")
        return Session(manifest, dir)
    }

    /** 每完成一个源文件调用：原子保存 partial.pdf + manifest */
    fun save(session: Session, doc: PDDocument, importedCount: Int, nextIndex: Int): Boolean {
        return runCatching {
            val tmp = File(session.dir, "$PARTIAL.tmp")
            val dst = session.partialFile
            tmp.delete()
            doc.save(tmp)
            if (dst.exists()) dst.delete()
            if (!tmp.renameTo(dst)) {
                tmp.copyTo(dst, overwrite = true)
                tmp.delete()
            }
            val updated = session.manifest.copy(
                updatedAt = System.currentTimeMillis(),
                importedCount = importedCount,
                nextIndex = nextIndex,
            )
            writeManifest(session.dir, updated)
            true
        }.onFailure { Log.w(TAG, "save 失败: ${it.message}") }.getOrDefault(false)
    }

    /** 成功完成 → 删除检查点 */
    fun complete(session: Session) {
        runCatching { session.dir.deleteRecursively() }
        Log.i(TAG, "checkpoint complete job=${session.jobId}")
    }

    /** 放弃 → 删除检查点 */
    fun discard(session: Session) {
        runCatching { session.dir.deleteRecursively() }
        Log.i(TAG, "checkpoint discard job=${session.jobId}")
    }

    /** 清理所有检查点（设置页用） */
    fun clearAll() {
        runCatching { rootDir.deleteRecursively() }
        Log.i(TAG, "checkpoint clearAll")
    }

    fun usageBytes(): Long =
        rootDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    // ---------------------------------------------------------------- 查找 / 校验

    /**
     * 找可续传的检查点。
     * @param signature 传入则只返回签名匹配的
     */
    fun findPending(signature: String? = null): Session? {
        cleanupExpired()
        val dirs = rootDir.listFiles()?.filter { it.isDirectory } ?: return null

        return dirs.sortedByDescending { it.lastModified() }
            .asSequence()
            .mapNotNull { dir -> loadManifest(dir)?.let { Session(it, dir) } }
            .firstOrNull { s ->
                (signature == null || s.manifest.signature == signature) && isValid(s)
            }
    }

    /** 校验：partial 可打开、源文件未变、未完成 */
    private fun isValid(s: Session): Boolean {
        if (s.manifest.isComplete) { discard(s); return false }
        if (s.manifest.importedCount <= 0) { discard(s); return false }
        val partial = s.partialFile
        if (!partial.exists() || partial.length() == 0L) { discard(s); return false }

        // partial 必须能打开
        val ok = runCatching { PDDocument.load(partial).use { it.numberOfPages } }.getOrNull()
        if (ok == null || ok <= 0) {
            Log.w(TAG, "partial 打不开，作废 ${s.jobId}")
            discard(s)
            return false
        }

        // 已导入部分的源文件必须还在、且大小/mtime 未变
        val done = s.manifest.sources.take(s.manifest.nextIndex)
        for (src in done) {
            val f = File(src.path)
            if (!f.exists()) {
                Log.w(TAG, "源文件丢失，作废 ${s.jobId}: ${src.name}")
                discard(s)
                return false
            }
            if (f.length() != src.srcSize || f.lastModified() != src.srcMtime) {
                Log.w(TAG, "源文件已变，作废 ${s.jobId}: ${src.name}")
                discard(s)
                return false
            }
        }
        return true
    }

    private fun cleanupExpired() {
        val now = System.currentTimeMillis()
        val dirs = rootDir.listFiles()?.filter { it.isDirectory } ?: return
        for (d in dirs) {
            val m = loadManifest(d)
            when {
                m == null -> {
                    // 刚创建、还没写 manifest 的目录不能被当成垃圾删掉（给 10 分钟宽限）
                    if (now - d.lastModified() > 10 * 60 * 1000) {
                        runCatching { d.deleteRecursively() }
                    }
                }
                now - m.updatedAt > MAX_AGE_MS -> runCatching { d.deleteRecursively() }
            }
        }
        // 配额：超了就按时间删最旧
        var total = usageBytes()
        if (total > MAX_TOTAL_BYTES) {
            dirs.sortedBy { it.lastModified() }.forEach { d ->
                if (total <= MAX_TOTAL_BYTES) return@forEach
                total -= d.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                runCatching { d.deleteRecursively() }
            }
        }
    }

    // ---------------------------------------------------------------- 文件读写

    private fun writeManifest(dir: File, m: Manifest) {
        val json = JSONObject().apply {
            put("version", 1)
            put("jobId", m.jobId)
            put("signature", m.signature)
            put("createdAt", m.createdAt)
            put("updatedAt", m.updatedAt)
            put("importedCount", m.importedCount)
            put("nextIndex", m.nextIndex)
            put("strategy", JSONObject().apply {
                put("base", m.strategy.base.name)
                put("h", m.strategy.hAlign.name)
                put("v", m.strategy.vAlign.name)
                put("scale", m.strategy.scale.name)
            })
            put("sources", JSONArray().apply {
                m.sources.forEach { s ->
                    put(JSONObject().apply {
                        put("path", s.path)
                        put("pageIndex", s.pageIndex)
                        put("name", s.name)
                        put("srcSize", s.srcSize)
                        put("srcMtime", s.srcMtime)
                    })
                }
            })
        }
        val f = File(dir, MANIFEST)
        val tmp = File(dir, "$MANIFEST.tmp")
        tmp.writeText(json.toString())
        if (f.exists()) f.delete()
        if (!tmp.renameTo(f)) {
            f.writeText(json.toString())
            tmp.delete()
        }
    }

    private fun loadManifest(dir: File): Manifest? = runCatching {
        val f = File(dir, MANIFEST)
        if (!f.exists()) return null
        val json = JSONObject(f.readText())
        val st = json.getJSONObject("strategy")
        val strategy = SizeStrategy(
            base = SizeBase.valueOf(st.getString("base")),
            hAlign = HAlign.valueOf(st.getString("h")),
            vAlign = VAlign.valueOf(st.getString("v")),
            scale = ScaleMode.valueOf(st.getString("scale")),
        )
        val arr = json.getJSONArray("sources")
        val sources = (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            SourceRef(
                path = o.getString("path"),
                pageIndex = o.getInt("pageIndex"),
                name = o.getString("name"),
                srcSize = o.getLong("srcSize"),
                srcMtime = o.getLong("srcMtime"),
            )
        }
        Manifest(
            jobId = json.getString("jobId"),
            signature = json.getString("signature"),
            createdAt = json.getLong("createdAt"),
            updatedAt = json.getLong("updatedAt"),
            sources = sources,
            strategy = strategy,
            importedCount = json.getInt("importedCount"),
            nextIndex = json.getInt("nextIndex"),
        )
    }.getOrNull()
}