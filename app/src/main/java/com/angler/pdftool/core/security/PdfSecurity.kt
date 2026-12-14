package com.angler.pdftool.core.security

import android.util.Log
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import java.io.File

/**
 * PDF 加密 / 解密。
 *
 * ## 关键概念
 * 这里的「解密」= **知道密码**的情况下移除保护、生成无保护副本。
 * **不是破解** —— 不知道密码时无法解开（AES 暴力破解不现实），也不提供该能力。
 *
 * ## 两种保护
 * | 类型 | 现象 | 能否无密码移除 |
 * |---|---|---|
 * | 用户密码（打开密码） | 打开就要密码 | ❌ 必须知道密码 |
 * | 权限密码（owner password） | 能打开但限制打印/复制等 | ✅ 空密码即可打开，可移除 |
 *
 * ## 权限位
 * PDF 有 8 个权限位，这里映射成用户能理解的 4 组（加密时）与 8 条明细（解密提示时）。
 */
object PdfSecurity {

    private const val TAG = "PdfSecurity"

    /** 解密提示时展示的受限项（8 个原始权限位） */
    enum class Limit(val label: String) {
        PRINT("打印"),
        PRINT_FAITHFUL("高质量打印"),
        EXTRACT("复制 / 提取文字"),
        MODIFY("修改文档内容"),
        ANNOTATE("添加 / 修改注释"),
        FILL_FORM("填写表单"),
        ASSEMBLE("组合文档（插入 / 删除 / 旋转页）"),
        ACCESSIBILITY("读屏软件提取"),
    }

    /** 加密时用户勾选的 4 组权限 */
    enum class Allow(val label: String) {
        PRINT("允许打印"),
        COPY("允许复制文字"),
        MODIFY("允许修改内容"),
        ANNOTATE("允许添加注释与填表"),
    }

    /** 检测结果 */
    sealed interface Inspect {
        /** 完全没有加密 */
        data object NotEncrypted : Inspect

        /** 需要用户输入密码才能打开 */
        data object NeedPassword : Inspect

        /** 能打开且拥有完整权限 */
        data object FullAccess : Inspect

        /** 能打开但被限制 */
        data class Restricted(val limits: List<Limit>) : Inspect

        data class Failure(val message: String) : Inspect
    }

    data class Result(val ok: Boolean, val message: String? = null)

    // ================================================================ 检测

    /**
     * 先试空密码：
     * - 能开且未加密 → NotEncrypted
     * - 能开但受限 → Restricted
     * - 能开且拥有完整权限 → FullAccess
     * - 空密码打不开 → NeedPassword
     */
    fun inspect(file: File, memory: MemoryUsageSetting): Inspect =
        try {
            PDDocument.load(file, "", memory).use { doc ->
                classify(doc)
            }
        } catch (e: InvalidPasswordException) {
            Inspect.NeedPassword
        } catch (e: Throwable) {
            Log.w(TAG, "inspect 失败: ${e.message}")
            Inspect.Failure(e.message ?: "无法读取文件")
        }

    /** 用给定密码检测（密码错误返回 NeedPassword） */
    fun inspectWithPassword(file: File, password: String, memory: MemoryUsageSetting): Inspect =
        try {
            PDDocument.load(file, password, memory).use { doc -> classify(doc) }
        } catch (e: InvalidPasswordException) {
            Inspect.NeedPassword
        } catch (e: Throwable) {
            Inspect.Failure(e.message ?: "无法读取文件")
        }

    private fun classify(doc: PDDocument): Inspect {
        if (!doc.isEncrypted) return Inspect.NotEncrypted
        val ap = doc.currentAccessPermission
        if (ap.isOwnerPermission) return Inspect.FullAccess
        val limits = collectLimits(ap)
        return if (limits.isEmpty()) Inspect.FullAccess else Inspect.Restricted(limits)
    }

    /** 收集被限制的权限位 */
    fun collectLimits(ap: AccessPermission): List<Limit> = buildList {
        if (!ap.canPrint()) add(Limit.PRINT)
        else if (!ap.canPrintFaithful()) add(Limit.PRINT_FAITHFUL)
        if (!ap.canExtractContent()) add(Limit.EXTRACT)
        if (!ap.canModify()) add(Limit.MODIFY)
        if (!ap.canModifyAnnotations()) add(Limit.ANNOTATE)
        if (!ap.canFillInForm()) add(Limit.FILL_FORM)
        if (!ap.canAssembleDocument()) add(Limit.ASSEMBLE)
        if (!ap.canExtractForAccessibility()) add(Limit.ACCESSIBILITY)
    }

    // ================================================================ 解密

    /**
     * 移除保护，生成无密码副本。
     *
     * @param password 已知密码；仅权限密码的文件传 ""
     */
    fun decrypt(
        source: File,
        password: String,
        output: File,
        memory: MemoryUsageSetting,
    ): Result = try {
        PDDocument.load(source, password, memory).use { doc ->
            doc.isAllSecurityToBeRemoved = true
            output.parentFile?.mkdirs()
            doc.save(output)
        }

        // 校验：输出必须能在空密码下打开，且不再加密
        PDDocument.load(output).use { check ->
            if (check.isEncrypted) {
                return Result(false, "解密后文件仍然加密，已放弃")
            }
        }
        Result(true)
    } catch (e: InvalidPasswordException) {
        Result(false, "密码错误")
    } catch (e: Throwable) {
        Log.w(TAG, "解密失败: ${e.message}")
        Result(false, e.message ?: "解密失败")
    }

    // ================================================================ 加密

    /**
     * 施加密码保护。
     *
     * @param ownerPassword 权限密码（必填）—— 有它可改权限
     * @param userPassword  打开密码（可空）—— 别人打开时要输入
     * @param allowed       允许的操作集合（不在其中的会被禁止）
     * @param keyLength     128 或 256
     */
    fun encrypt(
        source: File,
        output: File,
        ownerPassword: String,
        userPassword: String,
        allowed: Set<Allow>,
        keyLength: Int,
        memory: MemoryUsageSetting,
    ): Result {
        if (ownerPassword.isEmpty() && userPassword.isEmpty()) {
            return Result(false, "至少要设置一个密码")
        }
        if (ownerPassword.isEmpty()) {
            return Result(false, "权限密码不能为空")
        }

        val ap = AccessPermission().apply {
            val print = Allow.PRINT in allowed
            setCanPrint(print)
            setCanPrintFaithful(print)
            setCanPrintDegraded(print)

            val copy = Allow.COPY in allowed
            setCanExtractContent(copy)
            setCanExtractForAccessibility(copy)

            val modify = Allow.MODIFY in allowed
            setCanModify(modify)
            setCanAssembleDocument(modify)

            val annotate = Allow.ANNOTATE in allowed
            setCanModifyAnnotations(annotate)
            setCanFillInForm(annotate)
        }

        return try {
            PDDocument.load(source, "", memory).use { doc ->
                if (doc.isEncrypted) {
                    return Result(false, "这个文件已经有密码保护，请先解密")
                }
                val policy = StandardProtectionPolicy(ownerPassword, userPassword, ap).apply {
                    encryptionKeyLength = keyLength
                    isPreferAES = true
                }
                doc.protect(policy)
                output.parentFile?.mkdirs()
                doc.save(output)
            }

            // 校验 1：用「打开密码（没设就用权限密码）」必须能打开，且确实处于加密状态
            //        注意：绝不能用空密码去加载设了打开密码的文件，那必然抛错
            val probePwd = userPassword.ifEmpty { ownerPassword }
            val openedEncrypted = runCatching {
                PDDocument.load(output, probePwd).use { it.isEncrypted }
            }.getOrDefault(false)
            if (!openedEncrypted) {
                return Result(false, "加密校验失败：加密未生效或密码不匹配，已放弃")
            }

            // 校验 2：设了打开密码的话，空密码必须打不开
            if (userPassword.isNotEmpty()) {
                val canOpenWithout = runCatching { PDDocument.load(output).use { } }.isSuccess
                if (canOpenWithout) {
                    return Result(false, "加密校验失败：空密码仍可打开，已放弃")
                }
            }
            Result(true)
        } catch (e: InvalidPasswordException) {
            // 源文件已被「打开密码」保护：空密码加载会先抛异常，
            // 所以必须在这里给出中文提示（之前 isEncrypted 分支永远走不到）
            Result(false, "这个文件已经有打开密码，请先用「解密」移除，或改用批量「换密码」")
        } catch (e: Throwable) {
            Log.w(TAG, "加密失败: ${e.message}")
            Result(false, com.angler.pdftool.core.pdf.PdfError.userMessage(e))
        }
    }
}