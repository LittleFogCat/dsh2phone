package tech.xiaoniu.dsh2phone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 下拉刷新的数值语义：识别阈值内不动、阻尼缩放、封顶、拉够才触发。 */
public class PullRefreshMathTest {

    private static final float SLOP = 8f;
    private static final float MAX = 72f;

    @Test
    public void ignoresMovementInsideTouchSlop() {
        assertEquals(0f, PullRefreshMath.offset(0f, SLOP, MAX), 0.001f);
        assertEquals(0f, PullRefreshMath.offset(SLOP, SLOP, MAX), 0.001f);
        // 反向（上滑）更不能产生位移。
        assertEquals(0f, PullRefreshMath.offset(-40f, SLOP, MAX), 0.001f);
    }

    @Test
    public void appliesResistanceAboveSlop() {
        // (108 - 8) * 0.7 = 70
        assertEquals(70f, PullRefreshMath.offset(108f, SLOP, MAX), 0.001f);
    }

    @Test
    public void neverExceedsHeaderHeight() {
        assertEquals(MAX, PullRefreshMath.offset(10_000f, SLOP, MAX), 0.001f);
        assertEquals(0f, PullRefreshMath.offset(100f, SLOP, 0f), 0.001f);
    }

    @Test
    public void armsAtThreeQuarters() {
        assertFalse(PullRefreshMath.armed(MAX * 0.74f, MAX));
        assertTrue(PullRefreshMath.armed(MAX * 0.75f, MAX));
        assertTrue(PullRefreshMath.armed(MAX, MAX));
        // 没有提示条高度时永远不该触发。
        assertFalse(PullRefreshMath.armed(10f, 0f));
    }

    @Test
    public void holdSitsJustBelowFullOffset() {
        assertEquals(MAX * 0.9f, PullRefreshMath.hold(MAX), 0.001f);
        assertEquals(0f, PullRefreshMath.hold(0f), 0.001f);
    }
}
