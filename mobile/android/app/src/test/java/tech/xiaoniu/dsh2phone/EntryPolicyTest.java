package tech.xiaoniu.dsh2phone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 入口退避与「粘住公网」的判定语义。
 *
 * 这些数字直接决定「隧道挂了以后手机多久撞一次服务端」和「刚回落公网多久才允许再试直连」，
 * 写错不会报错，只会让页面更难恢复，所以用单测钉住。
 */
public class EntryPolicyTest {

    @Test
    public void firstFailureSchedulesMinDelay() {
        EntryPolicy policy = new EntryPolicy();
        assertEquals(EntryPolicy.MIN_RETRY_MS, policy.onFailure(1_000L));
        assertTrue(policy.hasPending(1_000L));
    }

    @Test
    public void repeatedFailureDoesNotShortenThePendingRetry() {
        EntryPolicy policy = new EntryPolicy();
        policy.onFailure(0L);                       // 排到 15s
        // 同一次失败可能连续触发两次（主框架错误 + 加载超时）：不能重新计时。
        assertEquals(10_000L, policy.onFailure(5_000L));
    }

    @Test
    public void retryAttemptReturnsNextDelayAndCaps() {
        EntryPolicy policy = new EntryPolicy();
        assertEquals(30_000L, policy.onRetryAttempt(0L));
        assertEquals(60_000L, policy.onRetryAttempt(0L));
        // 到顶之后不再翻倍，避免隧道整晚离线时退避到几十分钟。
        assertEquals(EntryPolicy.MAX_RETRY_MS, policy.onRetryAttempt(0L));
    }

    @Test
    public void backoffSequenceIs15then30then60() {
        EntryPolicy policy = new EntryPolicy();
        assertEquals(15_000L, policy.retryDelayMs());
        policy.onRetryAttempt(0L);
        assertEquals(30_000L, policy.retryDelayMs());
        policy.onRetryAttempt(0L);
        assertEquals(60_000L, policy.retryDelayMs());
        policy.onRetryAttempt(0L);
        assertEquals(60_000L, policy.retryDelayMs());
    }

    @Test
    public void successResetsBackoffAndPendingState() {
        EntryPolicy policy = new EntryPolicy();
        policy.onFailure(0L);
        policy.onRetryAttempt(0L);
        policy.onRetryAttempt(0L);
        policy.onSuccess();
        assertEquals(EntryPolicy.MIN_RETRY_MS, policy.retryDelayMs());
        assertFalse(policy.hasPending(0L));
        assertEquals(EntryPolicy.MIN_RETRY_MS, policy.onFailure(0L));
    }

    @Test
    public void stickPublicBlocksAutomaticDirectButNotManual() {
        long now = 1_000L;
        long publicUntil = EntryPolicy.stickPublic(now);
        assertEquals(now + EntryPolicy.PUBLIC_STICKY_MS, publicUntil);

        // 粘滞期内：自动决策只走公网。
        assertFalse(EntryPolicy.directAllowed(now + 1, publicUntil, true, false));
        // 但用户手点「重试」/ 改设置时立刻允许回直连（他多半刚走回家）。
        assertTrue(EntryPolicy.directAllowed(now + 1, publicUntil, true, true));
        // 粘滞期过了，自动决策恢复。
        assertTrue(EntryPolicy.directAllowed(publicUntil, publicUntil, true, false));
    }

    @Test
    public void directDisallowedWhenFeatureOffEvenIfManual() {
        assertFalse(EntryPolicy.directAllowed(0L, 0L, false, true));
    }
}
