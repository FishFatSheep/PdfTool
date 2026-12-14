package com.angler.pdftool.ui.whiteboard

import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatEditText

/**
 * 支持「整框斜体」的 EditText。
 *
 * 为什么不用 `paint.textSkewX`：
 * 实测它对拉丁字母有效，但**对中文字形不生效**（中文仍是正的）。
 * 改用 `Canvas.skew()` 对整块画布做剪切，中英文效果一致，
 * 且和 PDF 导出用的 shear 矩阵（0.21）在视觉上对齐。
 */
class SkewEditText @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : AppCompatEditText(context, attrs) {

    /** 光标/选区变化回调（用于让工具栏回显当前位置的格式） */
    var onCaretChanged: ((selStart: Int, selEnd: Int) -> Unit)? = null

    /** 负值 = 向右倾斜（斜体） */
    var skewX: Float = 0f
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        super.onSelectionChanged(selStart, selEnd)
        onCaretChanged?.invoke(selStart, selEnd)
    }

    override fun onDraw(canvas: Canvas) {
        if (skewX == 0f) {
            super.onDraw(canvas)
            return
        }
        // 围绕第一行基线附近剪切，避免整块偏移
        val pivot = paddingTop + textSize * 0.8f
        canvas.save()
        canvas.translate(0f, pivot)
        canvas.skew(skewX, 0f)
        canvas.translate(0f, -pivot)
        super.onDraw(canvas)
        canvas.restore()
    }
}