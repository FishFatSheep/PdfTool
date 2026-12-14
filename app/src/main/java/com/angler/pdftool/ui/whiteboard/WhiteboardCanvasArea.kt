package com.angler.pdftool.ui.whiteboard

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.FrameLayout

/**
 * 画布容器。
 *
 * 存在的意义：**二指手势必须在文字工具下也能生效**。
 * 文字工具下文字框是真实的 `EditText`，会吃掉单指触摸；
 * 一旦第二根手指按下，这里通过 `onInterceptTouchEvent` 把事件抢过来，
 * 交给画布做缩放/平移。
 *
 * 单指事件不拦截 —— 让 EditText 正常接收输入。
 */
class WhiteboardCanvasArea @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    /** 转发给画布的触摸 */
    var onCanvasTouch: ((MotionEvent) -> Boolean)? = null

    /** 已开始拦截（多指手势进行中） */
    private var intercepting = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (ev.pointerCount >= 2) {
            intercepting = true
            return true
        }
        if (ev.actionMasked == MotionEvent.ACTION_UP ||
            ev.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            intercepting = false
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        onCanvasTouch?.invoke(event)
        if (event.actionMasked == MotionEvent.ACTION_UP ||
            event.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            intercepting = false
        }
        return true
    }
}