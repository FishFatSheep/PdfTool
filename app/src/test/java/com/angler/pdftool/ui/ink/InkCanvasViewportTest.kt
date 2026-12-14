package com.angler.pdftool.ui.ink

import java.time.Duration
import org.robolectric.Shadows.shadowOf
import android.os.Looper
import android.graphics.Bitmap
import android.view.MotionEvent
import android.view.View
import com.angler.pdftool.core.ink.PageInk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 画布视口（双指缩放 / 双指平移）的手势验证。
 *
 * 真机没法用 adb 注入多点触控（/dev/input 无 shell 写权限），
 * 所以这里直接构造多指 MotionEvent 打进 View，验证真实的触摸处理代码。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class InkCanvasViewportTest {

    private val viewW = 1000
    private val viewH = 1400

    private fun makeView(): InkCanvasView {
        val ctx = RuntimeEnvironment.getApplication()
        val v = InkCanvasView(ctx)
        v.measure(
            View.MeasureSpec.makeMeasureSpec(viewW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(viewH, View.MeasureSpec.EXACTLY),
        )
        v.layout(0, 0, viewW, viewH)
        // 页面 600x800：等比铺满后 fitRect 应居中
        val bmp = Bitmap.createBitmap(600, 800, Bitmap.Config.ARGB_8888)
        v.setPage(bmp, PageInk())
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
        return MotionEvent.obtain(
            0L, 0L, a, pts.size, props, coords,
            0, 0, 1f, 1f, 0, 0, 0, 0,
        )
    }

    private fun dispatch(v: InkCanvasView, e: MotionEvent) {
        v.dispatchTouchEvent(e)
        e.recycle()
    }

    // ================================================================

    @Test
    fun `初始状态 1 倍且页面居中`() {
        val v = makeView()
        assertEquals(1f, v.zoomScale(), 1e-4f)
        val r = v.pageScreenRectForTest()
        // 600x800 铺进 1000x1400：缩放 = min(1000/600, 1400/800) = 1.6667
        // => 页面 1000 x 1333.3，水平铺满，垂直居中
        assertEquals(0f, r.left, 0.5f)
        assertEquals(1000f, r.right, 0.5f)
        assertEquals((1400f - 800f * (1000f / 600f)) / 2f, r.top, 0.5f)
    }

    @Test
    fun `双指张开 3 倍 应放大到约 3 倍`() {
        val v = makeView()
        // 一指按下
        dispatch(v, event(MotionEvent.ACTION_DOWN, listOf(500f to 700f)))
        // 第二指按下：此刻 span = 200
        dispatch(
            v, event(
                MotionEvent.ACTION_POINTER_DOWN,
                listOf(500f to 700f, 700f to 700f), 1,
            )
        )
        // 两指分开到 span = 600（3 倍）
        dispatch(v, event(MotionEvent.ACTION_MOVE, listOf(300f to 700f, 900f to 700f)))

        assertEquals(3f, v.zoomScale(), 0.05f)
    }

    @Test
    fun `缩放上限 6 倍`() {
        val v = makeView()
        dispatch(v, event(MotionEvent.ACTION_DOWN, listOf(500f to 700f)))
        dispatch(
            v, event(
                MotionEvent.ACTION_POINTER_DOWN,
                listOf(490f to 700f, 510f to 700f), 1,
            )
        )
        // span 20 -> 900，理论 45 倍，应被钳到 6
        dispatch(v, event(MotionEvent.ACTION_MOVE, listOf(50f to 700f, 950f to 700f)))
        assertEquals(6f, v.zoomScale(), 0.01f)
    }

    @Test
    fun `双指平移 缩放不变但画面位移`() {
        val v = makeView()
        // 先放大到 2 倍
        dispatch(v, event(MotionEvent.ACTION_DOWN, listOf(400f to 700f)))
        dispatch(
            v, event(
                MotionEvent.ACTION_POINTER_DOWN,
                listOf(400f to 700f, 600f to 700f), 1,
            )
        )
        dispatch(v, event(MotionEvent.ACTION_MOVE, listOf(300f to 700f, 700f to 700f)))
        val zoomed = v.zoomScale()
        assertEquals(2f, zoomed, 0.05f)
        val before = v.normToScreenForTest(0.5f, 0.5f)

        // 两指保持距离，一起右移 100、下移 60
        dispatch(
            v, event(
                MotionEvent.ACTION_MOVE,
                listOf(400f to 760f, 800f to 760f),
            )
        )
        val after = v.normToScreenForTest(0.5f, 0.5f)

        assertEquals("平移不应改变缩放", zoomed, v.zoomScale(), 0.05f)
        assertTrue("页面中心应向右移动约 100px", (after.x - before.x) in 90f..110f)
        assertTrue("页面中心应向下移动约 60px", (after.y - before.y) in 50f..70f)
    }

    @Test
    fun `双指平移后归一化坐标仍然落在页面内`() {
        val v = makeView()
        dispatch(v, event(MotionEvent.ACTION_DOWN, listOf(400f to 700f)))
        dispatch(
            v, event(
                MotionEvent.ACTION_POINTER_DOWN,
                listOf(400f to 700f, 600f to 700f), 1,
            )
        )
        dispatch(v, event(MotionEvent.ACTION_MOVE, listOf(300f to 700f, 700f to 700f)))

        // 页面中心点的屏幕位置，反算回去应该约等于 (0.5, 0.5)
        val c = v.normToScreenForTest(0.5f, 0.5f)
        val back = v.screenToNormForTest(c.x, c.y)
        assertEquals(0.5f, back.x, 0.01f)
        assertEquals(0.5f, back.y, 0.01f)
    }

    @Test
    fun `复位后回到 1 倍且居中`() {
        val v = makeView()
        dispatch(v, event(MotionEvent.ACTION_DOWN, listOf(400f to 700f)))
        dispatch(
            v, event(
                MotionEvent.ACTION_POINTER_DOWN,
                listOf(400f to 700f, 600f to 700f), 1,
            )
        )
        dispatch(v, event(MotionEvent.ACTION_MOVE, listOf(300f to 700f, 700f to 700f)))
        assertTrue(v.zoomScale() > 1.5f)

        v.resetZoom()
        assertEquals(1f, v.zoomScale(), 1e-4f)
        val r = v.pageScreenRectForTest()
        assertEquals(0f, r.left, 0.5f)
        assertEquals(1000f, r.right, 0.5f)
    }

    // ================================================================
    // 缩放不弹回 / 双击复位 / 单点延迟提交
    // ================================================================

    private fun idle(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    }

    /** 双指放大到 3 倍并完整抬手 */
    private fun pinchTo3x(v: InkCanvasView) {
        dispatch(v, event(MotionEvent.ACTION_DOWN, listOf(500f to 700f)))
        dispatch(
            v, event(
                MotionEvent.ACTION_POINTER_DOWN,
                listOf(500f to 700f, 700f to 700f), 1,
            )
        )
        dispatch(v, event(MotionEvent.ACTION_MOVE, listOf(300f to 700f, 900f to 700f)))
    }

    @Test
    fun `先松一根手指 缩放不应弹回`() {
        val v = makeView()
        pinchTo3x(v)
        assertEquals(3f, v.zoomScale(), 0.05f)

        // 松掉第二根手指（事件里仍是两个指针）
        dispatch(
            v, event(
                MotionEvent.ACTION_POINTER_UP,
                listOf(300f to 700f, 900f to 700f), 1,
            )
        )
        // 剩下一根手指继续移动 —— 这里就是之前把缩放钳回 1 倍的路径
        dispatch(v, event(MotionEvent.ACTION_MOVE, listOf(350f to 720f)))
        dispatch(v, event(MotionEvent.ACTION_UP, listOf(350f to 720f)))

        assertEquals("抬手后缩放必须保持", 3f, v.zoomScale(), 0.05f)
    }

    @Test
    fun `双指平移后抬手 缩放和位置都不应弹回`() {
        val v = makeView()
        pinchTo3x(v)
        dispatch(v, event(MotionEvent.ACTION_MOVE, listOf(400f to 760f, 1000f to 760f)))
        val before = v.pageScreenRectForTest().left

        dispatch(
            v, event(
                MotionEvent.ACTION_POINTER_UP,
                listOf(400f to 760f, 1000f to 760f), 1,
            )
        )
        dispatch(v, event(MotionEvent.ACTION_MOVE, listOf(420f to 780f)))
        dispatch(v, event(MotionEvent.ACTION_UP, listOf(420f to 780f)))

        assertEquals(3f, v.zoomScale(), 0.05f)
        assertEquals("平移位置也应保持", before, v.pageScreenRectForTest().left, 1f)
    }

    @Test
    fun `双击画布复位到 1 倍`() {
        val v = makeView()
        pinchTo3x(v)
        dispatch(
            v, event(
                MotionEvent.ACTION_POINTER_UP,
                listOf(300f to 700f, 900f to 700f), 1,
            )
        )
        dispatch(v, event(MotionEvent.ACTION_UP, listOf(350f to 700f)))
        assertEquals(3f, v.zoomScale(), 0.05f)

        // 两次快速点击同一位置
        dispatch(v, event(MotionEvent.ACTION_DOWN, listOf(500f to 700f)))
        dispatch(v, event(MotionEvent.ACTION_UP, listOf(500f to 700f)))
        dispatch(v, event(MotionEvent.ACTION_DOWN, listOf(502f to 701f)))

        assertEquals("双击应立即复位", 1f, v.zoomScale(), 1e-4f)
    }

    @Test
    fun `单击产生的点会延迟提交`() {
        val v = makeView()
        var strokes = 0
        v.onStrokeFinished = { strokes++ }

        dispatch(v, event(MotionEvent.ACTION_DOWN, listOf(500f to 700f)))
        dispatch(v, event(MotionEvent.ACTION_UP, listOf(500f to 700f)))

        assertEquals("UP 后不应立即提交单点", 0, strokes)
        idle(400)
        assertEquals("延迟窗口过后应提交", 1, strokes)
    }

    @Test
    fun `双击不会留下多余的点`() {
        val v = makeView()
        var strokes = 0
        v.onStrokeFinished = { strokes++ }

        dispatch(v, event(MotionEvent.ACTION_DOWN, listOf(500f to 700f)))
        dispatch(v, event(MotionEvent.ACTION_UP, listOf(500f to 700f)))
        dispatch(v, event(MotionEvent.ACTION_DOWN, listOf(501f to 700f)))
        dispatch(v, event(MotionEvent.ACTION_UP, listOf(501f to 700f)))

        idle(600)
        assertEquals("双击不应产生任何笔画", 0, strokes)
    }

    @Test
    fun `任意缩放状态双击都生效 1 倍时也是安全的`() {
        val v = makeView()
        assertEquals(1f, v.zoomScale(), 1e-4f)
        dispatch(v, event(MotionEvent.ACTION_DOWN, listOf(500f to 700f)))
        dispatch(v, event(MotionEvent.ACTION_UP, listOf(500f to 700f)))
        dispatch(v, event(MotionEvent.ACTION_DOWN, listOf(500f to 700f)))
        assertEquals(1f, v.zoomScale(), 1e-4f)
        dispatch(v, event(MotionEvent.ACTION_UP, listOf(500f to 700f)))
    }}
