package tech.xiaoniu.dsh2phone;

import android.content.Context;
import android.util.AttributeSet;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * 下拉重新加载：包住 WebView，页面已经滚到顶部时再往下拖，松手就整页重载。
 *
 * 为什么不用 SwipeRefreshLayout：本仓库的 Android 构建长期离线（依赖全在 Gradle 缓存里），
 * 多一条 androidx 依赖会让别人的构建直接失败；标准 View 能力已经够用。
 *
 * 为什么不看 WebView.getScrollY()：DSH 的会话列表是内层 div 滚动，WebView 自己永远停在
 * (0, 0)，拿不到真实滚动位置。所以「现在能不能下拉」交给页面侧探测（{@link Probe}：
 * 用 elementFromPoint 找手指下的滚动容器，看它是否已经在顶部）。探测是异步的，手势里先
 * 不接管，等结果回来后的下一次 MOVE 再接管——宁可晚半帧，也不要把正常的上滑抢成刷新。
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

    private final int touchSlop;

    private View content;
    private View spinner;
    private TextView hintText;
    private OnRefreshListener listener;
    private Probe probe;

    private float downX;
    private float downY;
    private float offset;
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

    /** 内容可以下移的最大距离 = 提示条高度。 */
    private float maxOffset() {
        View header = getChildAt(0);
        int height = header == null ? 0 : header.getHeight();
        if (height > 0) return height;
        return getResources().getDimensionPixelSize(R.dimen.refresh_header_height);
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
        if (refreshing || content == null || content.getParent() == null) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = event.getX();
                downY = event.getY();
                pulling = false;
                armed = false;
                probePending = false;
                allowed = null;
                gesture++;
                return false;
            case MotionEvent.ACTION_MOVE: {
                if (pulling) return false;
                float dy = event.getY() - downY;
                if (dy <= touchSlop) return false;
                // 斜着滑（横向占优）多半是在翻代码块或滑动抽屉，不要抢。
                if (dy < Math.abs(event.getX() - downX) * 1.2f) return false;
                if (Boolean.TRUE.equals(allowed)) {
                    pulling = true;
                    offset = 0f;
                    updatePull(dy);
                    return true;
                }
                if (allowed == null && !probePending) requestPullPermission(event);
                return false;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                probePending = false;
                allowed = null;
                return false;
            default:
                return false;
        }
    }

    /** 异步问页面「手指下面这块能不能再往上滚」；结果只对本次手势有效。 */
    private void requestPullPermission(MotionEvent event) {
        if (probe == null) return;
        probePending = true;
        final int seq = gesture;
        probe.probe(
                event.getX() - content.getLeft() - content.getTranslationX(),
                event.getY() - content.getTop() - content.getTranslationY(),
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
