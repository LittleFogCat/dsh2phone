package tech.xiaoniu.dsh2phone;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 不敏感的全局偏好（与加密的 PairStore 分开）。
 *
 * 「局域网直连」开关：关闭后即使手机和电脑在同一局域网也强制走公网中继，
 * 用于验证公网链路 / 排除直连干扰。
 *
 * 「上传前压缩图片」开关：手机截图多是 2–4 MB 的 PNG，压缩后上传与后续预览都能快一个数量级。
 */
final class AppPrefs {
    private static final String FILE = "dsh2phone_prefs";
    private static final String KEY_LAN_DIRECT = "lan_direct_enabled";
    private static final String KEY_SHRINK_UPLOADS = "shrink_uploads";

    private AppPrefs() {
    }

    static boolean lanDirectEnabled(Context context) {
        return prefs(context).getBoolean(KEY_LAN_DIRECT, true);
    }

    static void setLanDirectEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_LAN_DIRECT, enabled).apply();
    }

    /** 默认开：截图类图片压缩收益最大，关掉则原图上传。 */
    static boolean shrinkUploads(Context context) {
        return prefs(context).getBoolean(KEY_SHRINK_UPLOADS, true);
    }

    static void setShrinkUploads(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_SHRINK_UPLOADS, enabled).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }
}
