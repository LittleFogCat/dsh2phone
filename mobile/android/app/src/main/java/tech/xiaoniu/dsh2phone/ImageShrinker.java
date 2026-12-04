package tech.xiaoniu.dsh2phone;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import android.provider.OpenableColumns;

import androidx.core.content.FileProvider;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;

/**
 * 上传前把大图压成 JPEG。
 *
 * <p>手机截图基本是 2–4 MB 的 PNG，而内容只是大片纯色 + 文字；同样的画面重编码成
 * JPEG q85 通常只剩 200–400 KB。压缩发生在图片进入 DSH 之前，落盘就是唯一版本，
 * 因此不会出现"agent 读文件时被后台改写"的竞态：DSH 侧只会看到一个类型正确、内容完整的小图。
 *
 * <p>任何一步失败（解码失败、透明图、内存不足、写盘失败、压完反而更大）都返回 null，
 * 调用方回退原图——压缩只能锦上添花，不能挡住上传。
 */
final class ImageShrinker {
    /** 长边上限：手机截图（1080×2376）基本原样保留，只靠重编码就够小；超大图防 OOM。 */
    static final int MAX_EDGE = 2560;
    static final int JPEG_QUALITY = 85;
    /** PNG 超过这个体积才值得重编码（收益最大的一类）。 */
    static final long PNG_MIN_BYTES = 300L * 1024;
    /** JPEG 本身已压缩，只有特别大的才值得再压一次。 */
    static final long JPEG_MIN_BYTES = 1536L * 1024;
    /** 上传缓存保留多久（超过就清掉，避免占空间）。 */
    private static final long CACHE_TTL_MS = 24L * 60 * 60 * 1000;
    private static final String CACHE_DIR = "uploads";

    private ImageShrinker() {
    }

    /**
     * 是否值得压缩。只认位图（JPEG / PNG）：GIF 会丢动画，WebP 通常已经够小，
     * 透明 PNG 在 {@link #shrinkForUpload} 里会被跳过。
     */
    static boolean shouldShrink(String mimeType, String displayName, long bytes) {
        String mime = mimeType != null ? mimeType.toLowerCase(Locale.ROOT) : "";
        if (mime.isEmpty()) mime = guessMime(displayName);
        if ("image/png".equals(mime)) return bytes >= PNG_MIN_BYTES;
        if ("image/jpeg".equals(mime)) return bytes >= JPEG_MIN_BYTES;
        return false;
    }

    /** 按扩展名猜 MIME（部分文件选择器不返回类型）。 */
    static String guessMime(String displayName) {
        if (displayName == null) return "";
        String name = displayName.toLowerCase(Locale.ROOT);
        if (name.endsWith(".png")) return "image/png";
        if (name.endsWith(".jpg") || name.endsWith(".jpeg")) return "image/jpeg";
        if (name.endsWith(".webp")) return "image/webp";
        return "";
    }

    /** 长边缩到不超过 {@link #MAX_EDGE} 所需的 2 的幂采样率（1/2/4/8…）。 */
    static int sampleSizeFor(int width, int height) {
        int longest = Math.max(width, height);
        if (longest <= 0) return 1;
        int sample = 1;
        while (longest / sample > MAX_EDGE) sample *= 2;
        return sample;
    }

    /** 输出文件名：保留原名、换成 .jpg（DSH 里显示的名字不变太多）。 */
    static String targetName(String displayName) {
        String name = displayName != null ? displayName.trim() : "";
        if (name.isEmpty()) return "image.jpg";
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        if (base.isEmpty()) base = "image";
        return base + ".jpg";
    }

    /**
     * 压缩并写入应用缓存，返回可交给 WebView 的 content:// Uri。
     *
     * @return 压缩后的 Uri；不需要压缩或被跳过时返回 null（调用方回退原图）
     */
    static Uri shrinkForUpload(Context context, Uri source) {
        if (context == null || source == null) return null;
        pruneOldUploads(context);
        try {
            ContentResolver resolver = context.getContentResolver();
            String mime = resolver.getType(source);
            long size = -1;
            String name = null;
            try (Cursor cursor = resolver.query(source, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    name = cursor.getString(0);
                    size = cursor.getLong(1);
                }
            } catch (Exception ignored) {
                // 有些 provider 不支持查询：下面按流读取兜底。
            }
            if (!shouldShrink(mime, name, size < 0 ? PNG_MIN_BYTES : size)) return null;

            byte[] data = readAll(resolver, source);
            if (data == null || data.length == 0) return null;

            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight);
            Bitmap decoded = BitmapFactory.decodeByteArray(data, 0, data.length, options);
            if (decoded == null) return null;

            // 透明图（图标、截图里的圆角）转 JPEG 会变黑底：保持原样。
            if (decoded.hasAlpha()) {
                decoded.recycle();
                return null;
            }

            Bitmap upright = applyOrientation(decoded, readOrientation(data));
            // 手机截图是 RGBA（alpha 全 255）：hasAlpha() 为真不代表真透明，抽样判断；
            // 只有确实大面积透明（图标、贴纸）才放弃压缩，否则铺白底再转 JPEG。
            boolean translucent = upright.hasAlpha() && transparentRatio(upright) > 0.02f;
            if (translucent) {
                if (upright != decoded) upright.recycle();
                decoded.recycle();
                return null;
            }
            Bitmap flattened = upright.hasAlpha() ? flattenOnWhite(upright) : upright;
            File dir = new File(context.getCacheDir(), CACHE_DIR);
            if (!dir.exists() && !dir.mkdirs()) return null;
            File out = new File(dir, System.currentTimeMillis() + "-" + targetName(name));
            boolean written;
            try (OutputStream stream = new FileOutputStream(out)) {
                written = flattened.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream);
            } finally {
                if (flattened != upright) flattened.recycle();
                if (upright != decoded) upright.recycle();
                decoded.recycle();
            }
            // 压完反而更大（已经很小的图）就没意义，保留原图。
            if (!written || out.length() >= data.length) {
                out.delete();
                return null;
            }
            return FileProvider.getUriForFile(context, context.getPackageName() + ".fileprovider", out);
        } catch (Throwable ignored) {
            // 内存不足、解码异常、provider 拒绝……一律回退原图。
            return null;
        }
    }

    private static byte[] readAll(ContentResolver resolver, Uri source) {
        try (InputStream stream = resolver.openInputStream(source)) {
            if (stream == null) return null;
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[32 * 1024];
            int read;
            while ((read = stream.read(chunk)) > 0) buffer.write(chunk, 0, read);
            return buffer.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    private static int readOrientation(byte[] data) {
        try {
            ExifInterface exif = new ExifInterface(new ByteArrayInputStream(data));
            return exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        } catch (Exception e) {
            return ExifInterface.ORIENTATION_NORMAL;
        }
    }

    /** 按 EXIF 方向把图摆正（手机拍照常见 90°/270°）。 */
    private static Bitmap applyOrientation(Bitmap bitmap, int orientation) {
        Matrix matrix = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_ROTATE_90:
                matrix.postRotate(90);
                break;
            case ExifInterface.ORIENTATION_ROTATE_180:
                matrix.postRotate(180);
                break;
            case ExifInterface.ORIENTATION_ROTATE_270:
                matrix.postRotate(270);
                break;
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL:
                matrix.postScale(-1f, 1f);
                break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL:
                matrix.postScale(1f, -1f);
                break;
            default:
                return bitmap;
        }
        try {
            Bitmap rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
            return rotated != null ? rotated : bitmap;
        } catch (Throwable e) {
            return bitmap;
        }
    }

    /** 抽样估计透明像素占比（不做全图遍历：几百万次 getPixel 太慢）。 */
    static float transparentRatio(Bitmap bitmap) {
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        if (width <= 0 || height <= 0) return 0f;
        final int steps = 32;
        int found = 0;
        int total = 0;
        for (int row = 0; row < steps; row++) {
            int y = Math.min(height - 1, row * height / steps);
            for (int col = 0; col < steps; col++) {
                int x = Math.min(width - 1, col * width / steps);
                total += 1;
                if ((bitmap.getPixel(x, y) >>> 24) < 0xF0) found += 1;
            }
        }
        return total == 0 ? 0f : (float) found / total;
    }

    /** 铺白底：JPEG 没有 alpha 通道，透明区域直接编码会变黑。 */
    private static Bitmap flattenOnWhite(Bitmap source) {
        Bitmap out = Bitmap.createBitmap(source.getWidth(), source.getHeight(), Bitmap.Config.ARGB_8888);
        android.graphics.Canvas canvas = new android.graphics.Canvas(out);
        canvas.drawColor(android.graphics.Color.WHITE);
        canvas.drawBitmap(source, 0f, 0f, null);
        return out;
    }

    /** 清掉过期的上传缓存（上传失败留下的残文件不会越积越多）。 */
    private static void pruneOldUploads(Context context) {
        File dir = new File(context.getCacheDir(), CACHE_DIR);
        File[] files = dir.listFiles();
        if (files == null) return;
        long cutoff = System.currentTimeMillis() - CACHE_TTL_MS;
        for (File file : files) {
            if (file.isFile() && file.lastModified() < cutoff) file.delete();
        }
    }
}
