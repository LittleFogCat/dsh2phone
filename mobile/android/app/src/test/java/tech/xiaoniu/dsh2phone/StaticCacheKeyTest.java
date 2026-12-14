package tech.xiaoniu.dsh2phone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** 直连与公网入口必须命中同一个静态资源缓存键（否则链路切换会重新下载整份前端）。 */
public class StaticCacheKeyTest {
    private static final String PUBLIC = "https://relay.example";
    private static final String DIRECT = "https://192.0.2.10:43220";

    @Test
    public void directAndPublicAssetsShareTheSameKey() {
        String direct = StaticCacheKey.of(DIRECT + "/assets/index-abc.js", true, "/dsh/");
        String pub = StaticCacheKey.of(PUBLIC + "/dsh/assets/index-abc.js", false, "/dsh/");
        assertEquals("/assets/index-abc.js", direct);
        assertEquals(direct, pub);
    }

    @Test
    public void pluginBundleKeepsItsQueryAndRevision() {
        String query = "/plugins/??@deepseek-ai/dsh-client-ui-slots/client.js&rev=8f3a";
        String direct = StaticCacheKey.of(DIRECT + query, true, "/dsh/");
        String pub = StaticCacheKey.of(PUBLIC + "/dsh" + query, false, "/dsh/");
        assertEquals(query, direct);
        assertEquals(direct, pub);
        assertNotEquals(direct, StaticCacheKey.of(DIRECT + query.replace("8f3a", "other"), true, "/dsh/"));
    }

    @Test
    public void entryPathWithoutTrailingSlashStillWorks() {
        assertEquals("/assets/app.js",
                StaticCacheKey.of(PUBLIC + "/dsh/assets/app.js", false, "/dsh"));
        assertEquals("/assets/app.js",
                StaticCacheKey.of(PUBLIC + "/mounted/assets/app.js", false, "/mounted/"));
    }

    @Test
    public void rootEntryAndDirectKeepAbsolutePath() {
        assertEquals("/assets/app.js", StaticCacheKey.of(PUBLIC + "/assets/app.js", false, "/"));
        assertEquals("/assets/app.js", StaticCacheKey.of(DIRECT + "/assets/app.js", true, "/dsh/"));
    }

    @Test
    public void unexpectedPathIsLeftAlone() {
        assertEquals("/other/app.js", StaticCacheKey.of(PUBLIC + "/other/app.js", false, "/dsh/"));
        assertEquals("/dsh-extra/app.js", StaticCacheKey.of(PUBLIC + "/dsh-extra/app.js", false, "/dsh/"));
    }

    @Test
    public void malformedUrlHasNoKey() {
        assertNull(StaticCacheKey.of(null, false, "/dsh/"));
        assertNull(StaticCacheKey.of("", false, "/dsh/"));
        assertNull(StaticCacheKey.of("not-a-url", false, "/dsh/"));
    }

    @Test
    public void originWithPathAndNoTrailingSlash() {
        assertEquals("/assets/app.js", StaticCacheKey.of(PUBLIC + "/assets/app.js", true, "/dsh/"));
        assertEquals("/", StaticCacheKey.of(PUBLIC, false, "/dsh/"));
    }
}
