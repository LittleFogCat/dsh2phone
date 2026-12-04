package tech.xiaoniu.dsh2phone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 直连看门狗的判定语义：连续失败才回落，成功一次就清零。 */
public class LanWatchdogTest {

    @Test
    public void tripsOnlyAfterThresholdConsecutiveFailures() {
        LanWatchdog watchdog = new LanWatchdog(3);
        assertFalse(watchdog.record(false));
        assertFalse(watchdog.record(false));
        assertTrue(watchdog.record(false));
        assertEquals(3, watchdog.failures());
    }

    @Test
    public void singleSuccessResetsTheCounter() {
        LanWatchdog watchdog = new LanWatchdog(3);
        watchdog.record(false);
        watchdog.record(false);
        assertFalse(watchdog.record(true));
        assertEquals(0, watchdog.failures());
        // 清零后再连错两次仍不该回落。
        assertFalse(watchdog.record(false));
        assertFalse(watchdog.record(false));
        assertTrue(watchdog.record(false));
    }

    @Test
    public void thresholdIsClampedToOne() {
        LanWatchdog watchdog = new LanWatchdog(0);
        assertTrue(watchdog.record(false));
    }

    @Test
    public void resetClearsPreviousFailures() {
        LanWatchdog watchdog = new LanWatchdog(2);
        watchdog.record(false);
        watchdog.reset();
        assertFalse(watchdog.record(false));
        assertTrue(watchdog.record(false));
    }
}
