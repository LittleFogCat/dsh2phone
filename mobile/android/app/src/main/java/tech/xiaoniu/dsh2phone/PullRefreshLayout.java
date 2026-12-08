package tech.xiaoniu.dsh2phone;

import android.content.Context;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * 下拉重新加载：包住 WebView，在页面顶部下拉一段、松手就整页重载。
 *
 * 为什么不用 SwipeRefreshLayout：本仓库的 Android 构建长期离线（依赖全在 Gradle 缓存里），
 * 多一条 androidx 依赖会让别人的构建直接失败；标准 View 能力已经够用。
 *
 * 为什么不看 WebView.getScrollY()：DSH 的会话列表是内层 div 滚动，WebView 自己永远停在
 * (0, 0)，拿不到真实滚动位置。所以「现在能不能下拉」交给页面侧探测（{@link Probe}：
 * 用 elementFromPoint 找手指下的滚动容器，看它是否已经在顶部）。探测在按下时就发起，
 * 结果只对本次手势有效——宁可晚半帧，也不要把正常滚动抢成刷新。
 *
 * 防误触（首版太容易触发，1.3.9 收紧）：
 * <ol>
 *   <li>起手区域：只有按在页面顶部一小条区域里才允许下拉（{@link PullRefreshMath#startZone}）；</li>
 *   <li>长按不接管：按下超过 500ms 才移动，多半是在选文字；</li>
 *   <li>刷新后 3 秒冷却，避免连拉；</li>
 *   <li>页面侧还会拒绝 input/textarea/contenteditable 等可编辑元素上起手。</li>
 * </ol>
 *
 * 布局约定：第一个子 View 是下拉提示条（画在内容后面），第二个是页面内容（WebView）。
 * 内容整体下移时提示条才会露出来。
 */
public final class PullRefreshLayout extends FrameLayout {

    /** 页面是否已在顶部（异步）。坐标是相对内容 View 的像素，由调用方换算成 CSS 像素。 */
    public interface Probe {
        void probe(float contentX, float contentY, Callback callback);
    }

    public interface Callback {
        void onResult(boolean canPull);
    }

    public interface OnRefreshListener {
        void onRefresh();
    }

    private static final long SETTLE_MS = 180;
    /** 按下超过这个时长才移动：当成长按（选字/拖拽浮层），本次手势不接管。 */
    private static final long LONG_PRESS_MS = 500;
    /** 刷新之后这段时间内不再接管下拉，避免连拉两次。 */
    private static final long COOLDOWN_MS = 3000;

    private final int touchSlop;

    private View content;
    private View spinner;
    private TextView hintText;
    private OnRefreshListener listener;
    private Probe probe;

    private boolean pullEnabled = true;
    private float downX;
    private float downY;
    private long downAt;
    private long lastRefreshAt;
    private float offset;
    /** 本次手势是否从顶部起手区域开始（否则整场手势都不接管）。 */
    private boolean inStartZone;
    /** 本次手势是否已经接管（接管后由 onTouchEvent 处理，不再分发给 WebView）。 */
    private boolean pulling;
    private boolean refreshing;
    private boolean armed;
    private boolean probePending;
    /** 本次手势的探测结论：null = 还没结果，此时不接管。 */
    private Boolean allowed;
    private int gesture;

    public PullRefreshLayout(Context context) {
        this(context, null);
    }

    public PullRefreshLayout(Context context, AttributeSet attrs) {
        super(context, attrs);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
    }

    @Override
    protected void onFinishInflate() {
        super.onFinishInflate();
        if (getChildCount() < 2) return;
        View header = getChildAt(0);
        content = getChildAt(1);
        header.setClickable(false);
        header.setFocusable(false);
        // 提示条只是视觉反馈，读屏和点击都不该落到它上面（下拉手势由本 View 处理）。
        header.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        spinner = header.findViewById(R.id.refreshSpinner);
        hintText = header.findViewById(R.id.refreshHint);
        setHint(R.string.web_reload_pull);
    }

    public void setOnRefreshListener(OnRefreshListener listener) {
        this.listener = listener;
    }

    public void setProbe(Probe probe) {
        this.probe = probe;
    }

    public boolean isRefreshing() {
        return refreshing;
    }

    /** 设置页的开关：关掉后完全不接管手势（错误横幅的「重试」和再次进入自动重试仍然可用）。 */
    public void setPullEnabled(boolean enabled) {
        if (pullEnabled == enabled) return;
        pullEnabled = enabled;
        if (!enabled) {
            pulling = false;
            inStartZone = false;
            allowed = null;
            if (!refreshing) settle();
        }
    }

    /** 内容可以下移的最大距离 = 提示条高度。 */
    private float maxOffset() {
        View header = getChildAt(0);
        int height = header == null ? 0 : header.getHeight();
        if (height > 0) return height;
        return getResources().getDimensionPixelSize(R.dimen.refresh_header_height);
    }

    private float startZonePx() {
        float base = getResources().getDimensionPixelSize(R.dimen.pull_start_zone);
        return PullRefreshMath.startZone(getHeight(), base);
    }

    private void setHint(int textRes) {
        if (hintText != null) hintText.setText(textRes);
    }

    /**
     * WebView 一旦自己开始处理手势就会请求父布局不要抢；照做的话下拉永远触发不了。
     * 与 SwipeRefreshLayout 对「不支持嵌套滚动的子 View」的处理一致：忽略这个请求。
     */
    @Override
    public void requestDisallowInterceptTouchEvent(boolean disallowIntercept) {
        // 故意不转发给父类。
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent event) {
        if (!pullEnabled || refreshing || content == null || content.getParent() == null) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                downX = event.getX();
                downY = event.getY();
                downAt = event.getEventTime();
                pulling = false;
                armed = false;
                probePending = false;
                allowed = null;
                gesture++;
                // 起手区域 + 冷却：不满足就直接放弃本次手势，后面连探测都不做。
                inStartZone = PullRefreshMath.inStartZone(downY, startZonePx())
                        && SystemClock.elapsedRealtime() - lastRefreshAt >= COOLDOWN_MS;
                if (inStartZone) requestPullPermission(downX, downY);
                return false;
            }
            case MotionEvent.ACTION_MOVE: {
                if (pulling || !inStartZone) return false;
                float dy = event.getY() - downY;
                if (dy <= touchSlop) return false;
                if (event.getEventTime() - downAt > LONG_PRESS_MS) {
                    // 按了一会儿才动：多半在长按选字，本次手势彻底放弃。
                    inStartZone = false;
                    return false;
                }
                // 斜着滑（横向占优）多半是在翻代码块或滑动抽屉，不要抢。
                if (dy < Math.abs(event.getX() - downX) * 1.2f) return false;
                if (Boolean.TRUE.equals(allowed)) {
                    pulling = true;
                    offset = 0f;
                    updatePull(dy);
                    return true;
                }
                return false;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                inStartZone = false;
                probePending = false;
                allowed = null;
                return false;
            default:
                return false;
        }
    }

    /** 异步问页面「手指下面这块能不能再往上滚」；结果只对本次手势有效。 */
    private void requestPullPermission(float x, float y) {
        if (probe == null) {
            allowed = Boolean.FALSE;
            return;
        }
        probePending = true;
        final int seq = gesture;
        probe.probe(
                x - content.getLeft() - content.getTranslationX(),
                y - content.getTop() - content.getTranslationY(),
                canPull -> {
                    if (seq != gesture) return;
                    probePending = false;
                    allowed = canPull;
                });
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!pulling) return super.onTouchEvent(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                updatePull(event.getY() - downY);
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                // 第二根手指按下：当取消处理，免得位移按多指中心乱跳。
                pulling = false;
                settle();
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                pulling = false;
                if (event.getActionMasked() == MotionEvent.ACTION_UP && armed && !refreshing) {
                    startRefresh();
                } else {
                    settle();
                }
                return true;
            default:
                return true;
        }
    }

    private void updatePull(float rawDy) {
        float max = maxOffset();
        offset = PullRefreshMath.offset(rawDy, touchSlop, max);
        if (content != null) content.setTranslationY(offset);
        boolean nowArmed = PullRefreshMath.armed(offset, max);
        if (nowArmed != armed) {
            armed = nowArmed;
            if (armed) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            setHint(armed ? R.string.web_reload_release : R.string.web_reload_pull);
        }
    }

    /** 没拉够就回弹：内容滑回原位，提示条重新被盖住。 */
    private void settle() {
        armed = false;
        offset = 0f;
        if (content != null) content.animate().translationY(0f).setDuration(SETTLE_MS).start();
        setHint(R.string.web_reload_pull);
    }

    private void startRefresh() {
        refreshing = true;
        armed = false;
        lastRefreshAt = SystemClock.elapsedRealtime();
        offset = PullRefreshMath.hold(maxOffset());
        setHint(R.string.web_reload_running);
        if (spinner != null) spinner.setVisibility(VISIBLE);
        if (content != null) {
            content.animate().translationY(offset).setDuration(SETTLE_MS).start();
        }
        if (listener != null) listener.onRefresh();
    }

    /**
     * 结束刷新指示：页面开始/结束加载、出错或超时都调用它。
     * 没在刷新时是空操作，避免打断别的动画。
     */
    public void finishRefresh() {
        if (!refreshing) return;
        refreshing = false;
        armed = false;
        offset = 0f;
        if (spinner != null) spinner.setVisibility(GONE);
        setHint(R.string.web_reload_pull);
        if (content != null) content.animate().translationY(0f).setDuration(SETTLE_MS).start();
    }
}
