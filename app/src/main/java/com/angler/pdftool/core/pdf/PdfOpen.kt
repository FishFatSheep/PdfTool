package com.angler.pdftool.core.pdf

import android.net.Uri
import com.angler.pdftool.core.io.FileAccess
import com.angler.pdftool.core.settings.SettingsStore
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import java.io.File

/**
 * 统一的「打开 PDF」流程（设计文档 10.2）。
 */
object PdfOpen {

    sealed interface Result {
        data class Success(
            val document: PDDocument,
            val cachedFile: File,
            val pageCount: Int,
            val displayName: String,
        ) : Result

        /** 需要用户输入密码 */
        data class NeedPassword(val cachedFile: File, val displayName: String) : Result

        data class Failure(val message: String, val cause: Throwable? = null) : Result
    }

    /**
     * 打开 PDF。
     *
     * @param password 若已知密码则传入；内部会尝试空密码优先
     */
    fun open(
        fileAccess: FileAccess,
        uri: Uri,
        password: String? = null,
        memory: MemoryUsageSetting? = null,
    ): Result {
        val cached: File = try {
            fileAccess.copyToCache(uri)
        } catch (e: Throwable) {
            return Result.Failure("无法读取文件：${e.message}", e)
        }

        val name = fileAccess.queryMeta(uri)?.displayName ?: cached.name
        val mem = memory ?: MemoryProfile.pick(
            totalBytes = cached.length(),
            scratchDir = fileAccess.scratchDir,
            mode = SettingsStore.memoryMode,
            scratchLimit = SettingsStore.scratchLimit,
        )

        return try {
            val doc = PDDocument.load(cached, password ?: "", mem)
            Result.Success(doc, cached, doc.numberOfPages, name)
        } catch (e: Throwable) {
            // 密码错误 / 需要密码：区分出来让 UI 弹输入框
            if (isPasswordError(e)) {
                Result.NeedPassword(cached, name)
            } else {
                Result.Failure("无法打开 PDF：${e.message}", e)
            }
        }
    }

    /** 尝试用指定密码打开（重试路径） */
    fun openWithPassword(
        fileAccess: FileAccess,
        cachedFile: File,
        password: String,
        displayName: String,
    ): Result {
        val mem = MemoryProfile.pick(
            totalBytes = cachedFile.length(),
            scratchDir = fileAccess.scratchDir,
            mode = SettingsStore.memoryMode,
            scratchLimit = SettingsStore.scratchLimit,
        )
        return try {
            val doc = PDDocument.load(cachedFile, password, mem)
            Result.Success(doc, cachedFile, doc.numberOfPages, displayName)
        } catch (e: Throwable) {
            if (isPasswordError(e)) Result.NeedPassword(cachedFile, displayName)
            else Result.Failure("无法打开 PDF：${e.message}", e)
        }
    }

    fun isEncrypted(file: File): Boolean = runCatching {
        PDDocument.load(file).use { it.isEncrypted }
    }.getOrElse { true }

    /** 密码判定结果 */
    enum class LockState { OK, NEED_PASSWORD, BROKEN }

    /**
     * 轻量探测：不解析页面内容，只尝试打开。
     *
     * @param password 已知密码；null 表示用空密码探测
     */
    fun probe(
        file: File,
        password: String? = null,
        memory: MemoryUsageSetting? = null,
    ): LockState = try {
        val mem = memory ?: MemoryProfile.pick(
            totalBytes = file.length(),
            scratchDir = file.parentFile ?: file,
            mode = SettingsStore.memoryMode,
            scratchLimit = SettingsStore.scratchLimit,
        )
        PDDocument.load(file, password ?: "", mem).use { LockState.OK }
    } catch (e: Throwable) {
        if (PdfError.isPasswordError(e)) LockState.NEED_PASSWORD else LockState.BROKEN
    }

    private fun isPasswordError(e: Throwable): Boolean = PdfError.isPasswordError(e)
}