package tech.xiaoniu.dsh2phone;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 横幅生命周期：上次导航留下的提示在页面加载成功后自动收起，本次导航里的失败横幅保留。 */
public class BannerLifetimeTest {

    @Test
    public void dismissesBannerLeftOverFromAnEarlierNavigation() {
        BannerLifetime life = new BannerLifetime();
        life.onNavigate(); // 直连页
        life.show();       // 局域网回落提示
        life.onNavigate(); // 换到公网后的新导航
        assertTrue(life.shouldDismiss(false));
    }

    @Test
    public void keepsBannerShownWithinTheCurrentNavigation() {
        BannerLifetime life = new BannerLifetime();
        life.onNavigate();
        life.show();
        assertFalse(life.shouldDismiss(false));
    }

    @Test
    public void keepsBannerWhenThisLoadFailedToo() {
        BannerLifetime life = new BannerLifetime();
        life.onNavigate();
        life.show();
        life.onNavigate();
        // 新页面同样失败：旧横幅换成这次的错误横幅，不能顺手收掉用户的唯一重试入口。
        assertFalse(life.shouldDismiss(true));
    }

    @Test
    public void showAfterHideStartsOverInTheCurrentNavigation() {
        BannerLifetime life = new BannerLifetime();
        life.onNavigate();
        life.show();
        life.onNavigate();
        life.hide();
        life.show();
        assertFalse(life.shouldDismiss(false));
    }

    @Test
    public void nothingToDismissWithoutABanner() {
        BannerLifetime life = new BannerLifetime();
        life.onNavigate();
        assertFalse(life.shouldDismiss(false));
    }
}
