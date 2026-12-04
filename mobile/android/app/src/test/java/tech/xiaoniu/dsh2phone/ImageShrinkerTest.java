package tech.xiaoniu.dsh2phone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 上传压缩的判定逻辑：哪些图值得压、缩多少、输出叫什么名字。 */
public class ImageShrinkerTest {

    @Test
    public void compressesLargePngScreenshots() {
        assertTrue(ImageShrinker.shouldShrink("image/png", "Screenshot_20261204.png", 3_800_000));
        assertTrue(ImageShrinker.shouldShrink("image/png", "x.png", ImageShrinker.PNG_MIN_BYTES));
    }

    @Test
    public void leavesSmallOrNonBitmapAlone() {
        assertFalse(ImageShrinker.shouldShrink("image/png", "icon.png", 120_000));
        assertFalse(ImageShrinker.shouldShrink("image/webp", "x.webp", 3_000_000));
        assertFalse(ImageShrinker.shouldShrink("image/gif", "x.gif", 3_000_000));
        assertFalse(ImageShrinker.shouldShrink("text/plain", "a.txt", 3_000_000));
    }

    @Test
    public void onlyRecompressesVeryLargeJpeg() {
        assertFalse(ImageShrinker.shouldShrink("image/jpeg", "photo.jpg", 800_000));
        assertTrue(ImageShrinker.shouldShrink("image/jpeg", "photo.jpg", 2_000_000));
    }

    @Test
    public void fallsBackToExtensionWhenMimeMissing() {
        assertTrue(ImageShrinker.shouldShrink(null, "Screenshot.PNG", 3_000_000));
        assertTrue(ImageShrinker.shouldShrink("", "photo.jpeg", 2_000_000));
        assertFalse(ImageShrinker.shouldShrink("", "notes.txt", 3_000_000));
    }

    @Test
    public void sampleSizeKeepsLongestEdgeUnderLimit() {
        assertEquals(1, ImageShrinker.sampleSizeFor(1080, 2376));
        assertEquals(2, ImageShrinker.sampleSizeFor(4000, 3000));
        assertEquals(4, ImageShrinker.sampleSizeFor(5200, 3000));
        assertEquals(4, ImageShrinker.sampleSizeFor(8000, 6000));
        assertEquals(1, ImageShrinker.sampleSizeFor(0, 0));
    }

    @Test
    public void targetNameSwapsExtension() {
        assertEquals("Screenshot_20261204.jpg", ImageShrinker.targetName("Screenshot_20261204.png"));
        assertEquals("photo.jpg", ImageShrinker.targetName("photo.jpeg"));
        assertEquals("image.jpg", ImageShrinker.targetName(""));
        assertEquals("image.jpg", ImageShrinker.targetName(null));
    }

    @Test
    public void limitIsWideEnoughForPhoneScreenshots() {
        // 1080×2376 的手机截图不应被缩小，只靠重编码就够小。
        assertEquals(1, ImageShrinker.sampleSizeFor(1080, 2376));
        assertTrue(ImageShrinker.MAX_EDGE >= 2376);
    }
}
