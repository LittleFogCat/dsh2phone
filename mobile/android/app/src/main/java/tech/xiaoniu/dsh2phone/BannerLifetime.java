package tech.xiaoniu.dsh2phone;

/**
 * 网页横幅的生命周期：横幅记住自己是在哪一次主框架导航里弹出来的，之后任意一次
 * **成功加载**都会把旧横幅收掉——页面已经能正常显示，旧提示留着只是挡住内容。
 *
 * <p>典型场景：局域网直连不可用时 {@code lanFallback()} 弹「已改用服务器中继」并换到公网，
 * 公网页加载成功后这条通知就该消失；以前只有用户点「重试」或按返回键才会收起，横幅会一直
 * 挂在页面顶上。
 *
 * <p>同一次导航里弹的横幅不会在本导航内被收：网络错误 / 离线中转 / 认证失效这些横幅是
 * 用户唯一的重试入口，必须留到用户处理，或者等下一次导航成功。
 *
 * <p>纯逻辑（WebView 回调驱动，JVM 单测覆盖，见 {@link BannerLifetimeTest}）。
 */
public final class BannerLifetime {
    /** 主框架导航序号。 */
    private int navSeq;
    /** 横幅弹出时所在的导航序号；-1 表示当前没有横幅。 */
    private int shownAt = -1;
    private boolean visible;

    /** 主框架开始一次导航：此后旧横幅都算「上一次导航留下的」。 */
    public void onNavigate() {
        navSeq++;
    }

    public void show() {
        visible = true;
        shownAt = navSeq;
    }

    public void hide() {
        visible = false;
        shownAt = -1;
    }

    /**
     * 这一次加载成功了，是否需要把横幅收起来。
     *
     * @param pageFailed 本次加载是否已经判定失败；失败时保留横幅（用户还要用它重试）
     * @return true 表示横幅是上一次导航留下的，应当自动收起
     */
    public boolean shouldDismiss(boolean pageFailed) {
        if (!visible || pageFailed) return false;
        return shownAt < navSeq;
    }
}
