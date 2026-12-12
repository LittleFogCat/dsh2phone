package tech.xiaoniu.dsh2phone;

/**
 * 入口决策的退避与「粘住公网」策略（纯逻辑，单测覆盖）。
 *
 * 为什么要单独抽出来：自动重试打得太密，隧道长时间离线时会变成请求风暴；回落公网后如果
 * 立刻又去探直连，遇上「直连边缘连着、但 DSH 自己没起来」就会在两条链路之间来回弹，
 * 页面反而更久打不开。这两条都只是算术，放在 Activity 里既没法验证也容易被改坏。
 */
final class EntryPolicy {
    /** 首次失败后多久自动重试。 */
    static final long MIN_RETRY_MS = 15_000;
    /** 退避翻倍的上限。 */
    static final long MAX_RETRY_MS = 60_000;
    /** 回落到公网后，这段时间内自动决策只看公网。 */
    static final long PUBLIC_STICKY_MS = 60_000;

    private long retryDelayMs = MIN_RETRY_MS;
    /** 下次自动重试的时间点；0 表示没有排程。 */
    private long nextRetryAt;

    /**
     * 记录一次入口失败，返回距离下次自动重试还有多少毫秒。
     *
     * 已经有排程时不缩短它：同一轮失败可能连续触发多次（主框架错误 + 加载超时），
     * 每次都重新计时会让重试永远等不到。
     */
    long onFailure(long now) {
        if (nextRetryAt <= now) nextRetryAt = now + retryDelayMs;
        return nextRetryAt - now;
    }

    /** 自动重试真的发起了：退避翻倍（封顶），返回下一轮要等多久。 */
    long onRetryAttempt(long now) {
        retryDelayMs = Math.min(retryDelayMs * 2, MAX_RETRY_MS);
        nextRetryAt = now + retryDelayMs;
        return retryDelayMs;
    }

    /** 页面真正加载成功：退避归零，下次失败重新从最短间隔起算。 */
    void onSuccess() {
        retryDelayMs = MIN_RETRY_MS;
        nextRetryAt = 0;
    }

    /** 回落到公网后，这个时间点之前自动决策只看公网。 */
    static long stickPublic(long now) {
        return now + PUBLIC_STICKY_MS;
    }

    /** 只有手动重试（用户点横幅「重试」/ 改设置）不受粘滞影响：他多半刚走回家。 */
    static boolean directAllowed(long now, long publicUntil, boolean enabled, boolean manual) {
        if (!enabled) return false;
        if (manual) return true;
        return now >= publicUntil;
    }

    long retryDelayMs() {
        return retryDelayMs;
    }

    boolean hasPending(long now) {
        return nextRetryAt > now;
    }
}
