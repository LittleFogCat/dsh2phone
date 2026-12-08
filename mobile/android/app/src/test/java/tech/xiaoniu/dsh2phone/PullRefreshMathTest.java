package tech.xiaoniu.dsh2phone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 下拉刷新的数值语义：识别阈值内不动、阻尼缩放、封顶、拉够才触发、起手区域。 */
public class PullRefreshMathTest {

    private static final float SLOP = 8f;
    /** 提示条高度 80dp（@3x = 240px）。 */
    private static final float MAX = 240f;

    @Test
    public void ignoresMovementInsideTouchSlop() {
        assertEquals(0f, PullRefreshMath.offset(0f, SLOP, MAX), 0.001f);
        assertEquals(0f, PullRefreshMath.offset(SLOP, SLOP, MAX), 0.001f);
        // 反向（上滑）更不能产生位移。
        assertEquals(0f, PullRefreshMath.offset(-40f, SLOP, MAX), 0.001f);
    }

    @Test
    public void appliesResistanceAboveSlop() {
        // (108 - 8) * 0.55 = 55
        assertEquals(55f, PullRefreshMath.offset(108f, SLOP, MAX), 0.001f);
    }

    @Test
    public void neverExceedsHeaderHeight() {
        assertEquals(MAX, PullRefreshMath.offset(10_000f, SLOP, MAX), 0.001f);
        assertEquals(0f, PullRefreshMath.offset(100f, SLOP, 0f), 0.001f);
    }

    @Test
    public void armsAtEightyFivePercent() {
        assertFalse(PullRefreshMath.armed(MAX * 0.84f, MAX));
        assertTrue(PullRefreshMath.armed(MAX * 0.85f, MAX));
        assertTrue(PullRefreshMath.armed(MAX, MAX));
        // 没有提示条高度时永远不该触发。
        assertFalse(PullRefreshMath.armed(10f, 0f));
    }

    @Test
    public void holdSitsJustBelowFullOffset() {
        assertEquals(MAX * 0.9f, PullRefreshMath.hold(MAX), 0.001f);
        assertEquals(0f, PullRefreshMath.hold(0f), 0.001f);
    }

    @Test
    public void startZoneShrinksOnShortScreensOnly() {
        // 页面还没测量出来（高度 0）时退回基础值。
        assertEquals(288f, PullRefreshMath.startZone(0f, 288f), 0.001f);
        // 1000px 高的页面：15% = 150px，比基础值小，按比例收窄。
        assertEquals(150f, PullRefreshMath.startZone(1000f, 288f), 0.001f);
        // 很高的页面不会让“顶部”变成半个屏幕。
        assertEquals(288f, PullRefreshMath.startZone(3000f, 288f), 0.001f);
    }

    @Test
    public void onlyTouchesInsideStartZoneCount() {
        float zone = 288f;
        assertTrue(PullRefreshMath.inStartZone(0f, zone));
        assertTrue(PullRefreshMath.inStartZone(zone, zone));
        assertFalse(PullRefreshMath.inStartZone(zone + 1f, zone));
        assertFalse(PullRefreshMath.inStartZone(-1f, zone));
        // 起手区域为 0（未测量/被禁用）时一律不允许。
        assertFalse(PullRefreshMath.inStartZone(0f, 0f));
    }
}
