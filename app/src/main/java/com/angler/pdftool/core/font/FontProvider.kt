package com.angler.pdftool.core.font

import android.content.Context
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import java.io.Closeable
import java.io.File

/**
 * 字体提供者：**系统字体优先 + 内置字体兜底**。
 *
 * ## 重要：PDF 导出只能用内置字体
 * 设备 `/system/fonts/NotoSansCJK-*.ttc` 里的中文是 **CFF 轮廓**（OpenType），
 * 而 PDFBox 2.0 的子集嵌入只支持 **glyf（TrueType）**。
 * 用系统字体会抛 `UnsupportedOperationException: OTF fonts do not have a glyf table`；
 * 若改成整包嵌入（embedSubset=false）则每个字体要写 20 MB 进 PDF，不可接受。
 *
 * 因此：
 * - **PDF 导出** → 一律用内置 TTF（可子集，体积可控，跨设备一致）
 * - **画布预览** → EditText 天然使用 Android 系统字体，零成本
 * （两者同为 Noto Sans/Serif SC 家族，视觉一致）
 *
 * ## 内置字体（assets/fonts/，共 13.41 MB）
 * | 字体 | 字重 | 文件 |
 * |---|---|---|
 * | 思源黑体 | 400 常规 | NotoSansSC-Regular.ttf |
 * | 思源黑体 | 500 中等 | NotoSansSC-Medium.ttf |
 * | 思源黑体 | 700 加粗 | NotoSansSC-Bold.ttf |
 * | 思源宋体 | 400 常规 | NotoSerifSC-Regular.ttf |
 * | 思源宋体 | 700 加粗 | NotoSerifSC-Bold.ttf |
 *
 * 内置字体只覆盖 7562 常用字（GB2312 范围），缺字时**静默用系统字体补齐**，
 * 系统也没有则用 □ 占位 —— 全程不打扰用户。
 *
 * ## 必须用 Session
 * 字体对象是**绑定到 PDDocument** 的，且系统 TTC 需要保持打开到 `doc.save()` 之后。
 * 因此按「一次导出 = 一个 Session」使用，导出完成后 `close()`。
 *
 * ⚠️ 不要每个文字框都重新 load 字体 —— 每次 load 都会把字体子集写进 PDF 一次，
 * 一页 10 个文字框会让体积翻 10 倍。
 */
object FontProvider {

    enum class Family(val label: String) {
        SANS("思源黑体"),
        SERIF("思源宋体"),
    }

    /** 各字体族可用的字重 */
    val SANS_WEIGHTS = listOf(400, 500, 700)
    val SERIF_WEIGHTS = listOf(400, 700)

    fun weightsOf(family: Family): List<Int> = when (family) {
        Family.SANS -> SANS_WEIGHTS
        Family.SERIF -> SERIF_WEIGHTS
    }

    fun weightLabel(weight: Int): String = when (weight) {
        400 -> "常规"
        500 -> "中等"
        700 -> "加粗"
        else -> weight.toString()
    }

    // ---------------------------------------------------------------- 路径

    private const val SYS_SANS_TTC = "/system/fonts/NotoSansCJK-Regular.ttc"
    private const val SYS_SERIF_TTC = "/system/fonts/NotoSerifCJK-Regular.ttc"
    private const val SYS_SANS_PS = "NotoSansCJKsc-Regular"
    private const val SYS_SERIF_PS = "NotoSerifCJKsc-Regular"

    internal fun assetPath(family: Family, weight: Int): String = when {
        family == Family.SANS && weight <= 400 -> "fonts/NotoSansSC-Regular.ttf"
        family == Family.SANS && weight == 500 -> "fonts/NotoSansSC-Medium.ttf"
        family == Family.SANS -> "fonts/NotoSansSC-Bold.ttf"
        family == Family.SERIF && weight <= 400 -> "fonts/NotoSerifSC-Regular.ttf"
        else -> "fonts/NotoSerifSC-Bold.ttf"
    }

    /** 系统字体是否可用（用于 UI 上标注来源） */
    fun hasSystemFont(family: Family): Boolean = runCatching {
        File(if (family == Family.SANS) SYS_SANS_TTC else SYS_SERIF_TTC).canRead()
    }.getOrDefault(false)

    // ================================================================ Session

    /**
     * 一次导出对应一个 Session，`close()` 必须放在 `doc.save()` **之后**。
     */
    class Session(private val context: Context) : Closeable {

        private val cache = HashMap<String, PDFont>()

        /** 取字体（带缓存）。同一次导出内对同一 (family, weight) 只 load 一次。 */
        fun font(doc: PDDocument, family: Family, weight: Int): PDFont {
            val key = "${family.name}_$weight"
            cache[key]?.let { return it }
            val f = load(doc, family, weight)
            cache[key] = f
            return f
        }

        private fun load(doc: PDDocument, family: Family, weight: Int): PDFont =
            builtin(doc, family, weight)

        private fun builtin(doc: PDDocument, family: Family, weight: Int): PDFont =
            context.assets.open(assetPath(family, weight)).use {
                PDType0Font.load(doc, it, true)
            }

        override fun close() {
            cache.clear()
        }
    }

    // ================================================================ 缺字处理

    /** 一段同字体的文字 */
    data class TextRun(val text: String, val font: PDFont)

    /**
     * 把文字拆成若干「同字体」的段：
     * - 首选 用户选的 (family, weight)
     * - 首选字体缺字 → 静默换系统字体
     * - 系统也缺 → 用 □ 占位
     *
     * **全程不提示用户**（按需求确认）。
     */
    fun runsFor(
        session: Session,
        doc: PDDocument,
        family: Family,
        weight: Int,
        text: String,
    ): List<TextRun> {
        val main = session.font(doc, family, weight)
        val sb = StringBuilder()
        for (raw in text) {
            sb.append(if (canRender(main, raw)) raw else '□')
        }
        return listOf(TextRun(sb.toString(), main))
    }

    /**
     * 字体能否渲染该字符。
     *
     * ⚠️ 不能用 `PDType0Font.hasGlyph(int)` —— 它的参数是 **CID** 不是 Unicode 码点，
     * 传 Unicode 会把中文字符判成「缺字」（ASCII 凑巧对得上），实测
     * `hasGlyph('白'.code)` 返回 false 而字体明明有该字。
     *
     * 正确做法：`encode()` 会走 Unicode → CID 映射，缺字时抛 IllegalArgumentException。
     */
    fun canRender(font: PDFont, ch: Char): Boolean =
        runCatching { font.encode(ch.toString()) }.isSuccess

    /** 该文字在给定字体下的宽度（pt） */
    fun textWidth(font: PDFont, text: String, sizePt: Float): Float = runCatching {
        font.getStringWidth(text) / 1000f * sizePt
    }.getOrDefault(0f)

    // ================================================================ 预览用 Typeface

    private val typefaceCache = HashMap<String, android.graphics.Typeface>()

    /**
     * 预览用 Typeface：**内置字体优先 + 系统字体兜底**。
     *
     * 用 `CustomFallbackBuilder`（API 29+）挂系统兜底，好处：
     * - 字重精确（用的是内置 500，不是系统 Regular）
     * - 生僻字由系统自动兜底显示，不会变 □
     *
     * 与导出的 FontProvider 使用同一批字体文件，做到所见即所得。
     */
    fun typefaceFor(
        context: Context,
        family: Family,
        weight: Int,
    ): android.graphics.Typeface {
        val key = "${family.name}_$weight"
        typefaceCache[key]?.let { return it }
        val tf = runCatching {
            val fam = android.graphics.fonts.FontFamily.Builder(
                android.graphics.fonts.Font
                    .Builder(context.assets, assetPath(family, weight))
                    .build()
            ).build()
            android.graphics.Typeface.CustomFallbackBuilder(fam)
                .setSystemFallback(if (family == Family.SERIF) "serif" else "sans-serif")
                .build()
        }.getOrElse {
            // 兜底：系统字体 + 粗体近似
            android.graphics.Typeface.create(
                if (family == Family.SERIF) android.graphics.Typeface.SERIF
                else android.graphics.Typeface.SANS_SERIF,
                if (weight >= 600) android.graphics.Typeface.BOLD
                else android.graphics.Typeface.NORMAL,
            )
        }
        typefaceCache[key] = tf
        return tf
    }

    // ================================================================ 生僻字轮廓

    private val glyphPaint = android.graphics.Paint().apply {
        isAntiAlias = true
        textSize = 1000f     // 统一按 1000 单位取轮廓，导出时按 fontSize/1000 缩放
    }

    /**
     * 取单字的字形轮廓（用系统字体）。
     *
     * 用于导出时内置字体缺字的情况：把系统字体的轮廓画成 PDF 矢量路径，
     * 视觉正确且不增加 PDF 体积（代价是该字不可选中/搜索）。
     *
     * 返回的 Path 坐标：基线在 (0,0)，y 向下（Android 习惯），单位 1000。
     */
    fun glyphPath(
        context: Context,
        family: Family,
        weight: Int,
        ch: Char,
    ): android.graphics.Path? = runCatching {
        glyphPaint.typeface = typefaceFor(context, family, weight)
        val p = android.graphics.Path()
        glyphPaint.getTextPath(ch.toString(), 0, 1, 0f, 0f, p)
        if (p.isEmpty) null else p
    }.getOrNull()

    /** 用系统字体量一个字的宽度（单位 1000，与 font unit 一致） */
    fun glyphWidth(context: Context, family: Family, weight: Int, ch: Char): Float = runCatching {
        glyphPaint.typeface = typefaceFor(context, family, weight)
        glyphPaint.measureText(ch.toString())     // textSize=1000 → 直接是 1000 单位
    }.getOrDefault(0f)
}
