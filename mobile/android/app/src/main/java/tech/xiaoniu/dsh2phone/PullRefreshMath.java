package tech.xiaoniu.dsh2phone;

/**
 * 下拉刷新的纯数值逻辑（不依赖 Android，便于单元测试）。
 *
 * 手势侧只关心几件事：能不能起手、内容下移多少、拉够了没有。把它们从 View 里拆出来，
 * 是为了能像 LanWatchdog / ImageShrinker 那样直接跑 JUnit，而不是只能上真机试手感。
 */
final class PullRefreshMath {
    /** 阻尼：手指移动 1px，内容只下移 0.55px。比首版的 0.7 更“重”，顺手一拉拉不动。 */
    static final float RESISTANCE = 0.55f;
    /** 拉过提示条高度的这个比例就算「已就绪」，松手即重载。 */
    static final float ARM_RATIO = 0.85f;
    /** 刷新中内容停留的位置（提示条高度的比例），留一点余量避免贴边。 */
    static final float HOLD_RATIO = 0.9f;
    /** 起手区域最多占页面高度的比例：很高的屏幕也不会让“顶部”变成半个屏幕。 */
    static final float START_ZONE_RATIO = 0.15f;

    private PullRefreshMath() {
    }

    /**
     * 手指位移 → 内容下移量。
     *
     * @param rawDy     手指相对按下点的纵向位移（px）
     * @param slop      触发手势识别所需的最小位移（px）：这段是「识别成本」，不算下拉
     * @param maxOffset 提示条高度（px），也是内容最多下移的量
     */
    static float offset(float rawDy, float slop, float maxOffset) {
        if (maxOffset <= 0f) return 0f;
        float pull = rawDy - slop;
        if (pull <= 0f) return 0f;
        return Math.min(pull * RESISTANCE, maxOffset);
    }

    /** 是否已经拉够（松手要触发重载）。 */
    static boolean armed(float offset, float maxOffset) {
        return maxOffset > 0f && offset >= maxOffset * ARM_RATIO;
    }

    /** 刷新期间内容停留的下移量。 */
    static float hold(float maxOffset) {
        return maxOffset <= 0f ? 0f : maxOffset * HOLD_RATIO;
    }

    /**
     * 起手区域高度：只有在这个高度内按下手指才允许下拉刷新。
     *
     * 限定起手点是压误触的关键——会话列表滚到顶以后，用户经常在屏幕中部继续拖；
     * 那种手势应该只是滚动。DSH 的顶部是会话标题栏，从那里往下拽才是“我要刷新”。
     *
     * @param viewHeight 页面可视高度（px）
     * @param base       基础高度（px，通常 96dp）：矮屏按比例缩小，高屏不超过它
     */
    static float startZone(float viewHeight, float base) {
        if (viewHeight <= 0f) return base;
        return Math.min(base, viewHeight * START_ZONE_RATIO);
    }

    /** 按下点是否落在起手区域内。 */
    static boolean inStartZone(float y, float startZone) {
        return startZone > 0f && y >= 0f && y <= startZone;
    }
}
