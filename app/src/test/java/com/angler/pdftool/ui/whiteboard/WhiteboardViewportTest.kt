package com.angler.pdftool.ui.whiteboard

import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import com.angler.pdftool.core.whiteboard.WbPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 白板画布视口（二指缩放 / 平移 / 双击复位）的手势验证。
 *
 * 真机没法用 adb 注入多点触控（/dev/input 无 shell 写权限），
 * 所以这里直接构造多指 MotionEvent 打进画布，验证真实的触摸处理代码。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class WhiteboardViewportTest {

    private val viewW = 1000
    private val viewH = 1400

    private val pageW = 600f
    private val pageH = 800f

    /** 画布四周留白（与 WhiteboardCanvasView.PADDING_DP 一致，Robolectric density=1） */
    private val pad = 12f
    private val fitLeft = pad
    private val fitRight = viewW - pad

    private fun makeView(): WhiteboardCanvasView {
        val ctx = RuntimeEnvironment.getApplication()
        val v = WhiteboardCanvasView(ctx)
        v.measure(
            View.MeasureSpec.makeMeasureSpec(viewW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(viewH, View.MeasureSpec.EXACTLY),
        )
        v.layout(0, 0, viewW, viewH)
        v.setPage(WbPage(widthPt = pageW, heightPt = pageH))
        return v
    }

    /** 构造多指事件 */
    private fun event(action: Int, pts: List<Pair<Float, Float>>, actionIndex: Int = 0): MotionEvent {
        val props = Array(pts.size) { i ->
            MotionEvent.PointerProperties().apply {
                id = i
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(pts.size) { i ->
            MotionEvent.PointerCoords().apply {
                x = pts[i].first
                y = pts[i].second
                pressure = 1f
                size = 1f
            }
        }
        val a = if (action == MotionEvent.ACTION_POINTER_DOWN ||
            action == MotionEvent.ACTION_POINTER_UP
        ) {
            action or (actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        } else {
            action
        }
        return MotionEvent.obtain(0L, 0L, a, pts.size, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
    }

    private fun dispatch(v: WhiteboardCanvasView, e: MotionEvent) {
        v.handleTouch(e)
        e.recycle()
    }

    /** 当前页面在屏幕上的矩形 */
    private fun pageRect(v: WhiteboardCanvasView): RectF = RectF(
        v.ptToViewX(0f), v.ptToViewY(0f),
        v.ptToViewX(pageW), v.ptToViewY(pageH),
    )

    /** 双指放大到目标倍数（不抬手） */
    private fun pinchTo(v: WhiteboardCanvasView, factor: Float) {
        dispatch(v, event(MotionEvent.ACTION_DOWN, listOf(500f to 700f)))
        dispatch(
            v,
            event(MotionEvent.ACTION_POINTER_DOWN, listOf(500f to 700f, 600f to 700f), 1),
        )
        val half = 50f * factor
        dispatch(
            v,
            event(MotionEvent.ACTION_MOVE, listOf((550f - half) to 700f, (550f + half) to 700f)),
        )
    }

    private fun liftAll(v: WhiteboardCanvasView) {
        dispatch(v, event(MotionEvent.ACTION_POINTER_UP, listOf(300f to 700f, 900f to 700f), 1))
        dispatch(v, event(MotionEvent.ACTION_UP, listOf(300f to 700f)))
    }

    // ================================================================

    @Test
    fun `初始为 1 倍且页面居中铺满`() {
        val v = makeView()
        assertEquals(1f, v.currentZoom(), 1e-4f)
        val r = pageRect(v)
        // 600x800 去掉 12px 内边距后铺进 976x1376：fit = 976/600，水平铺满
        assertEquals(fitLeft, r.left, 0.5f)
        assertEquals(fitRight, r.right, 0.5f)
    }

    @Test
    fun `双指张开 3 倍应放大到约 3 倍`() {
        val v = makeView()
        pinchTo(v, 3f)
        assertEquals(3f, v.currentZoom(), 0.05f)
    }

    @Test
    fun `缩放上限 6 倍`() {
        val v = makeView()
        dispatch(v, event(MotionEvent.ACTION_DOWN, listOf(500f to 700f)))
        dispatch(v, event(MotionEvent.ACTION_POINTER_DOWN, listOf(490f to 700f, 510f to 700f), 1))
        dispatch(v, event(MotionEvent.ACTION_MOVE, listOf(50f to 700f, 950f to 700f)))
        assertEquals(6f, v.currentZoom(), 0.01f)
    }

    @Test
    fun `缩小不会小于 1 倍`() {
        val v = makeView()
        dispatch(v, event(MotionEvent.ACTION_DOWN, listOf(500f to 700f)))
        dispatch(v, event(MotionEvent.ACTION_POINTER_DOWN, listOf(200f to 700f, 800f to 700f), 1))
        dispatch(v, event(MotionEvent.ACTION_MOVE, listOf(495f to 700f, 505f to 700f)))
        assertEquals("1 倍是下限", 1f, v.currentZoom(), 1e-4f)
        // 且 1 倍时平移量必须归零
        assertEquals(fitLeft, pageRect(v).left, 0.5f)
    }

    @Test
    fun `双指平移缩放不变但画面位移`() {
        val v = makeView()
        pinchTo(v, 3f)
        val zoomed = v.currentZoom()
        val before = Point(v.ptToViewX(pageW / 2f), v.ptToViewY(pageH / 2f))

        // 两指保持距离，一起右移 100、下移 60
        dispatch(v, event(MotionEvent.ACTION_MOVE, listOf(400f to 760f, 700f to 760f)))
        val after = Point(v.ptToViewX(pageW / 2f), v.ptToViewY(pageH / 2f))

        assertEquals("平移不应改变缩放", zoomed, v.currentZoom(), 0.05f)
        assertTrue("平移不应有水平漂移", kotlin.math.abs(after.x - before.x) < 2f)
        assertTrue("页面中心应下移约 60px", (after.y - before.y) in 50f..70f)
    }

    @Test
    fun `先松一根手指缩放不应弹回`() {
        val v = makeView()
        pinchTo(v, 3f)
        assertEquals(3f, v.currentZoom(), 0.05f)

        dispatch(v, event(MotionEvent.ACTION_POINTER_UP, listOf(300f to 700f, 900f to 700f), 1))
        // 剩一根手指继续移动 —— 这是曾经把缩放钳回 1 倍的路径
        dispatch(v, event(MotionEvent.ACTION_MOVE, listOf(350f to 720f)))
        dispatch(v, event(MotionEvent.ACTION_UP, listOf(350f to 720f)))

        assertEquals("抬手后缩放必须保持", 3f, v.currentZoom(), 0.05f)
    }

    @Test
    fun `双指平移后抬手位置也应保持`() {
        val v = makeView()
        pinchTo(v, 3f)
        dispatch(v, event(MotionEvent.ACTION_MOVE, listOf(400f to 760f, 700f to 760f)))
        val before = pageRect(v).left

        dispatch(v, event(MotionEvent.ACTION_POINTER_UP, listOf(400f to 760f, 700f to 760f), 1))
        dispatch(v, event(MotionEvent.ACTION_MOVE, listOf(420f to 780f)))
        dispatch(v, event(MotionEvent.ACTION_UP, listOf(420f to 780f)))

        assertEquals(3f, v.currentZoom(), 0.05f)
        assertEquals("平移位置也应保持", before, pageRect(v).left, 1f)
    }

    @Test
    fun `坐标换算往返一致`() {
        val v = makeView()
        pinchTo(v, 2.5f)
        val cx = v.ptToViewX(123f)
        val cy = v.ptToViewY(456f)
        assertEquals(123f, v.viewToPtX(cx), 0.01f)
        assertEquals(456f, v.viewToPtY(cy), 0.01f)
    }

    @Test
    fun `双击画布复位到 1 倍`() {
        val v = makeView()
        pinchTo(v, 3f)
        liftAll(v)
        assertEquals(3f, v.currentZoom(), 0.05f)

        dispatch(v, event(MotionEvent.ACTION_DOWN, listOf(500f to 700f)))
        dispatch(v, event(MotionEvent.ACTION_UP, listOf(500f to 700f)))
        dispatch(v, event(MotionEvent.ACTION_DOWN, listOf(502f to 701f)))

        assertEquals("双击应立即复位", 1f, v.currentZoom(), 1e-4f)
        assertEquals(fitLeft, pageRect(v).left, 0.5f)
    }

    @Test
    fun `复位后回到 1 倍且居中`() {
        val v = makeView()
        pinchTo(v, 2f)
        dispatch(v, event(MotionEvent.ACTION_MOVE, listOf(400f to 760f, 700f to 760f)))
        assertTrue(v.currentZoom() > 1.5f)

        v.resetZoom()
        assertEquals(1f, v.currentZoom(), 1e-4f)
        val r = pageRect(v)
        assertEquals(fitLeft, r.left, 0.5f)
        assertEquals(fitRight, r.right, 0.5f)
    }

    @Test
    fun `1 倍时双击不会异常且仍是 1 倍`() {
        val v = makeView()
        assertEquals(1f, v.currentZoom(), 1e-4f)
        dispatch(v, event(MotionEvent.ACTION_DOWN, listOf(500f to 700f)))
        dispatch(v, event(MotionEvent.ACTION_UP, listOf(500f to 700f)))
        dispatch(v, event(MotionEvent.ACTION_DOWN, listOf(500f to 700f)))
        dispatch(v, event(MotionEvent.ACTION_UP, listOf(500f to 700f)))
        assertEquals(1f, v.currentZoom(), 1e-4f)
    }

    private data class Point(val x: Float, val y: Float)
}