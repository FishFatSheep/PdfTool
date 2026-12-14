package com.angler.pdftool.ui.whiteboard

import android.os.Looper
import android.view.MotionEvent
import android.view.View
import com.angler.pdftool.core.whiteboard.ImageItem
import com.angler.pdftool.core.whiteboard.TextBox
import com.angler.pdftool.core.whiteboard.WbPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit
import java.io.File

/**
 * 「点击选中 / 拖动移动 / 重叠图层轮换 / 快速连点」的行为验证。
 *
 * 真机上 `adb shell input tap` 每次都要起一个进程，两次点击间隔常 >300ms，
 * 没法可靠模拟双击；这里直接构造带时间戳的 MotionEvent，能精确控制时序。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class WbLayeredTapTest {

    private val viewW = 1000
    private val viewH = 1400
    private val pageW = 600f
    private val pageH = 800f

    /**
     * 造一个「已 attach 到窗口」的画布。
     *
     * 必须 attach：View.postDelayed 在未 attach 时只进 RunQueue，
     * 永远不执行 —— 长按计时器就测不到。
     */
    private fun makeView(texts: List<TextBox> = emptyList(), images: List<ImageItem> = emptyList()): WhiteboardCanvasView {
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val v = WhiteboardCanvasView(activity)
        val container = android.widget.FrameLayout(activity)
        activity.setContentView(container)
        container.addView(v)
        v.measure(
            View.MeasureSpec.makeMeasureSpec(viewW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(viewH, View.MeasureSpec.EXACTLY),
        )
        v.layout(0, 0, viewW, viewH)
        v.setPage(WbPage(widthPt = pageW, heightPt = pageH, texts = texts, images = images))
        return v
    }

    private fun box(id: String, x: Float = 100f, y: Float = 100f, w: Float = 300f, h: Float = 200f) =
        TextBox(id = id, xPt = x, yPt = y, wPt = w, hPt = h, text = id)

    private fun touch(action: Int, x: Float, y: Float, time: Long): MotionEvent =
        MotionEvent.obtain(0L, time, action, x, y, 0)

    /** 一次点击（DOWN + UP），返回抬起时间 */
    private fun tap(v: WhiteboardCanvasView, x: Float, y: Float, downTime: Long): Long {
        v.handleTouch(touch(MotionEvent.ACTION_DOWN, x, y, downTime))
        v.handleTouch(touch(MotionEvent.ACTION_UP, x, y, downTime + 40))
        return downTime + 40
    }

    private fun viewX(v: WhiteboardCanvasView, xPt: Float) = v.ptToViewX(xPt)
    private fun viewY(v: WhiteboardCanvasView, yPt: Float) = v.ptToViewY(yPt)

    // ---------------------------------------------------------------- 单击

    @Test
    fun `单击文字框只选中不移动`() {
        val v = makeView(listOf(box("A")))
        val cx = viewX(v, 200f)
        val cy = viewY(v, 200f)
        tap(v, cx, cy, 1000L)

        assertEquals("A", v.selectedTextId)
        val b = v.currentPage()!!.texts.first()
        assertEquals("位置不能变", 100f, b.xPt, 0.01f)
        assertEquals(100f, b.yPt, 0.01f)
    }

    @Test
    fun `拖动才移动，且移动的是被拖的对象`() {
        val v = makeView(listOf(box("A")))
        val cx = viewX(v, 200f)
        val cy = viewY(v, 200f)
        v.handleTouch(touch(MotionEvent.ACTION_DOWN, cx, cy, 1000L))
        v.handleTouch(touch(MotionEvent.ACTION_MOVE, cx + 120f, cy + 80f, 1100L))
        v.handleTouch(touch(MotionEvent.ACTION_UP, cx + 120f, cy + 80f, 1200L))

        val b = v.currentPage()!!.texts.first()
        assertTrue("拖动后位置应改变", b.xPt > 100f)
        assertEquals("A", v.selectedTextId)
    }

    @Test
    fun `空白处点击清空选择`() {
        val v = makeView(listOf(box("A")))
        val cx = viewX(v, 200f)
        val cy = viewY(v, 200f)
        tap(v, cx, cy, 1000L)
        assertEquals("A", v.selectedTextId)

        // 页面外/空白处
        tap(v, 2f, 2f, 2000L)
        assertNull(v.selectedTextId)
    }

    // ---------------------------------------------------------------- 重叠轮换

    @Test
    fun `重叠时依次选上层再下层再回到上层`() {
        // B 后添加 → 在 A 上面
        val v = makeView(listOf(box("A"), box("B")))
        val cx = viewX(v, 200f)
        val cy = viewY(v, 200f)

        tap(v, cx, cy, 1000L)
        assertEquals("第一击选最上层", "B", v.selectedTextId)

        tap(v, cx, cy, 2000L)
        assertEquals("第二击选下一层", "A", v.selectedTextId)

        tap(v, cx, cy, 3000L)
        assertEquals("第三击回到最上层", "B", v.selectedTextId)
    }

    @Test
    fun `不重叠时反复点同一对象不会切换`() {
        val v = makeView(listOf(box("A", x = 100f), box("B", x = 420f)))
        val cx = viewX(v, 200f)
        val cy = viewY(v, 200f)
        tap(v, cx, cy, 1000L)
        tap(v, cx, cy, 2000L)
        assertEquals("A", v.selectedTextId)
    }

    @Test
    fun `拖动不触发图层轮换`() {
        val v = makeView(listOf(box("A"), box("B")))
        val cx = viewX(v, 200f)
        val cy = viewY(v, 200f)
        tap(v, cx, cy, 1000L)
        assertEquals("B", v.selectedTextId)

        // 在重叠区拖动：应移动 B，且不应轮换到 A
        v.handleTouch(touch(MotionEvent.ACTION_DOWN, cx, cy, 2000L))
        v.handleTouch(touch(MotionEvent.ACTION_MOVE, cx + 100f, cy + 100f, 2100L))
        v.handleTouch(touch(MotionEvent.ACTION_UP, cx + 100f, cy + 100f, 2200L))
        assertEquals("拖动不应切换图层", "B", v.selectedTextId)

        val page = v.currentPage()!!
        val b = page.texts.first { it.id == "B" }
        val a = page.texts.first { it.id == "A" }
        assertTrue("B 应被移动", b.xPt > 100f)
        assertEquals("A 不应移动", 100f, a.xPt, 0.01f)
    }

    @Test
    fun `文字框盖住图片时先选文字再选图片`() {
        val img = ImageItem(source = File("/tmp/x.png"), cx = 0.4f, cy = 0.4f, wNorm = 0.5f, hNorm = 0.5f)
        val v = makeView(listOf(box("T", x = 100f, y = 100f, w = 300f, h = 200f)), listOf(img))
        // 文字框中心与图片中心重合区域
        val cx = viewX(v, 200f)
        val cy = viewY(v, 200f)

        tap(v, cx, cy, 1000L)
        assertEquals("文字在上层", "T", v.selectedTextId)

        tap(v, cx, cy, 2000L)
        assertEquals("再点应选到图片", img.id, v.selectedImageId)
        assertNull(v.selectedTextId)
    }

    // ---------------------------------------------------------------- 快速连点（回归）

    @Test
    fun `快速连点仍然轮换图层而不进入编辑`() {
        // 回归：曾有「双击进入编辑」，会把 300ms 内的第二次点击吞掉，
        // 导致快速连点无法切换重叠图层。
        val v = makeView(listOf(box("A"), box("B")))
        val cx = viewX(v, 200f)
        val cy = viewY(v, 200f)

        val t1 = tap(v, cx, cy, 1000L)
        tap(v, cx, cy, t1 + 120L)

        // 第 1 击选上层 B，第 2 击轮到下层 A —— 说明连点没有被双击逻辑吞掉
        assertEquals("两次点击应轮到下层", "A", v.selectedTextId)
    }

    @Test
    fun `三次快速连点按序轮换`() {
        val v = makeView(listOf(box("A"), box("B")))
        val cx = viewX(v, 200f)
        val cy = viewY(v, 200f)
        var time = 1000L
        repeat(3) { time = tap(v, cx, cy, time + 120L) }
        // 第 1 击 B、第 2 击 A、第 3 击 B
        assertEquals("B", v.selectedTextId)
    }


    @Test
    fun `点击命中带冗余，稍微点偏也能选中`() {
        val v = makeView(listOf(box("A", x = 100f, y = 100f, w = 300f, h = 200f)))
        // 在框右侧外 3dp（密度 1 时 3px）→ 仍在 8px 冗余内
        val x = viewX(v, 400f) + 3f
        val y = viewY(v, 200f)
        tap(v, x, y, 1000L)
        assertEquals("A", v.selectedTextId)
    }

    @Test
    fun `点偏太远不选中`() {
        val v = makeView(listOf(box("A", x = 100f, y = 100f, w = 300f, h = 200f)))
        val x = viewX(v, 400f) + 40f
        val y = viewY(v, 200f)
        tap(v, x, y, 1000L)
        assertNotEquals("A", v.selectedTextId)
    }
    // ---------------------------------------------------------------- 长按进入编辑

    @Test
    fun `长按已选中的文字框触发进入编辑`() {
        val v = makeView(listOf(box("A")))
        var edited: String? = null
        v.onTextLongPress = { edited = it }
        val cx = viewX(v, 200f)
        val cy = viewY(v, 200f)

        // 先单击选中
        tap(v, cx, cy, 1000L)
        assertEquals("A", v.selectedTextId)

        // 再按住不动超过长按时长
        v.handleTouch(touch(MotionEvent.ACTION_DOWN, cx, cy, 2000L))
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS)
        assertEquals("长按应进入编辑", "A", edited)
        v.handleTouch(touch(MotionEvent.ACTION_UP, cx, cy, 2700L))
    }

    @Test
    fun `长按未选中的对象不会进入编辑`() {
        val v = makeView(listOf(box("A")))
        var edited: String? = null
        v.onTextLongPress = { edited = it }
        val cx = viewX(v, 200f)
        val cy = viewY(v, 200f)

        v.handleTouch(touch(MotionEvent.ACTION_DOWN, cx, cy, 1000L))
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS)
        assertNull("未选中时按一下只选择，不进入编辑", edited)
        v.handleTouch(touch(MotionEvent.ACTION_UP, cx, cy, 1700L))
        assertEquals("A", v.selectedTextId)
    }

    @Test
    fun `长按过程中开始拖动则取消进入编辑`() {
        val v = makeView(listOf(box("A")))
        var edited: String? = null
        v.onTextLongPress = { edited = it }
        val cx = viewX(v, 200f)
        val cy = viewY(v, 200f)
        tap(v, cx, cy, 1000L)

        v.handleTouch(touch(MotionEvent.ACTION_DOWN, cx, cy, 2000L))
        v.handleTouch(touch(MotionEvent.ACTION_MOVE, cx + 100f, cy + 100f, 2100L))
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS)
        assertNull("拖动不应触发编辑", edited)
        v.handleTouch(touch(MotionEvent.ACTION_UP, cx + 100f, cy + 100f, 2800L))
        assertTrue("应当移动", v.currentPage()!!.texts.first().xPt > 100f)
    }
}