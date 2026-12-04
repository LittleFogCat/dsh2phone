package tech.xiaoniu.dsh2phone;

/**
 * 直连连通性看门狗：连续失败达到阈值才判定「直连已经不可达，该回落公网」。
 *
 * <p>为什么需要它：页面一旦加载在直连 origin 上，离开家 / Wi-Fi 断开后 WebView 不会
 * 产生主框架导航，{@code onReceivedError} 里的回落逻辑永远不会触发；而 DSH 的页面只会
 * 对那个已经不可达的地址无限重试，用户就卡在「重新连接中…」。看门狗在旁路主动探活，
 * 判定不可达后由 Activity 切回公网 origin。
 *
 * <p>成功一次即清零：偶发丢包、页面正在重连时不至于误判。
 */
public final class LanWatchdog {
    /** 默认连错几次才回落（4 秒一次 ≈ 十几秒内恢复，又不至于被一次抖动骗到）。 */
    public static final int DEFAULT_THRESHOLD = 3;

    private final int threshold;
    private int failures;

    public LanWatchdog() {
        this(DEFAULT_THRESHOLD);
    }

    public LanWatchdog(int threshold) {
        this.threshold = Math.max(1, threshold);
    }

    /**
     * 记录一次探活结果。
     *
     * @param reachable 这一次是否探测成功
     * @return true 表示已达到阈值、应当回落公网
     */
    public boolean record(boolean reachable) {
        if (reachable) {
            failures = 0;
            return false;
        }
        failures += 1;
        return failures >= threshold;
    }

    /** 当前连续失败次数（日志与测试用）。 */
    public int failures() {
        return failures;
    }

    public void reset() {
        failures = 0;
    }
}
