package tech.xiaoniu.dsh2phone;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;

/**
 * App 端本地日志：一行一条 JSONL，环形保留 {@link #KEEP_FILES} 个文件。
 *
 * 为什么要有：手机连不上电脑时，服务端一条请求都收不到，靠 nginx / 隧道日志根本看不出
 * 手机这边发生了什么（入口决策走了串、WebView 报了什么错、渲染进程是不是卡死了）。这些
 * 只有手机自己知道，所以先无条件写在本地，能连上时再由 {@link AppLogUploader} 传到电脑。
 *
 * 写盘是同步 flush 的：崩溃/被系统杀掉时最后几行往往正是要看的那几行。
 */
public final class AppLog {
    private static final String TAG = "Dsh2PhoneLog";
    private static final String DIR_NAME = "logs";
    private static final String FILE_NAME = "app.log";
    /** 单个文件上限：3 × 512 KB 足够覆盖一次故障前后，又不会把用户存储撑起来。 */
    static final long MAX_BYTES = 512 * 1024;
    static final int KEEP_FILES = 3;

    private static File logDir;
    private static Writer writer;

    private AppLog() {
    }

    /** 幂等；任何入口 Activity 调一次即可。 */
    public static synchronized void init(Context context) {
        if (logDir != null || context == null) return;
        try {
            File dir = new File(context.getApplicationContext().getFilesDir(), DIR_NAME);
            if (!dir.exists() && !dir.mkdirs()) {
                Log.w(TAG, "日志目录创建失败：" + dir);
                return;
            }
            logDir = dir;
        } catch (Throwable error) {
            Log.w(TAG, "日志初始化失败", error);
        }
    }

    public static void i(String tag, String message) {
        write("I", tag, message, null);
    }

    public static void w(String tag, String message) {
        write("W", tag, message, null);
    }

    public static void e(String tag, String message) {
        write("E", tag, message, null);
    }

    public static void e(String tag, String message, Throwable error) {
        write("E", tag, message, error);
    }

    private static void write(String level, String tag, String message, Throwable error) {
        String text = message == null ? "" : message;
        if (error != null) {
            text = text + " | " + AppLogFormat.stackTrace(error);
        }
        // Logcat 也留一份：接 adb 调试时不用去翻文件。
        if ("E".equals(level)) Log.e(TAG, tag + ": " + text);
        else if ("W".equals(level)) Log.w(TAG, tag + ": " + text);
        else Log.i(TAG, tag + ": " + text);

        String line = AppLogFormat.line(System.currentTimeMillis(), level, tag, text);
        synchronized (AppLog.class) {
            try {
                Writer out = openLocked(line);
                if (out == null) return;
                out.write(line);
                out.write('\n');
                out.flush();
            } catch (Throwable error2) {
                // 日志失败绝不能影响主流程：关掉 writer，下次写入时重新打开。
                closeLocked();
            }
        }
    }

    private static Writer openLocked(String nextLine) throws IOException {
        if (logDir == null) return null;
        File file = new File(logDir, FILE_NAME);
        long projected = (file.exists() ? file.length() : 0L) + nextLine.length() + 1L;
        if (projected > MAX_BYTES) {
            rotateLocked();
        }
        if (writer == null) {
            writer = new OutputStreamWriter(
                    new FileOutputStream(new File(logDir, FILE_NAME), true), StandardCharsets.UTF_8);
        }
        return writer;
    }

    /** app.log → app.1.log → app.2.log，最旧的一个丢弃。 */
    private static void rotateLocked() {
        closeLocked();
        if (logDir == null) return;
        File oldest = new File(logDir, FILE_NAME.replace(".log", "." + (KEEP_FILES - 1) + ".log"));
        if (oldest.exists()) {
            // 先清空而不是删除重建，避免个别设备上 rename 到同名存在的目标失败。
            if (!oldest.delete()) oldest.renameTo(new File(logDir, FILE_NAME + ".old"));
        }
        for (int i = KEEP_FILES - 2; i >= 1; i--) {
            File from = new File(logDir, FILE_NAME.replace(".log", "." + i + ".log"));
            File to = new File(logDir, FILE_NAME.replace(".log", "." + (i + 1) + ".log"));
            if (from.exists() && !from.renameTo(to)) {
                Log.w(TAG, "日志轮转失败：" + from);
            }
        }
        File current = new File(logDir, FILE_NAME);
        if (current.exists() && !current.renameTo(new File(logDir, FILE_NAME.replace(".log", ".1.log")))) {
            Log.w(TAG, "日志轮转失败：" + current);
        }
    }

    private static void closeLocked() {
        if (writer == null) return;
        try {
            writer.close();
        } catch (IOException ignored) {
            // 关不掉也没别的办法。
        }
        writer = null;
    }

    /** 日志目录（未初始化时返回 null）。 */
    public static synchronized File directory(Context context) {
        init(context);
        return logDir;
    }

    /** 从旧到新的日志文件列表，供上传使用。 */
    public static synchronized File[] files(Context context) {
        File dir = directory(context);
        if (dir == null) return new File[0];
        File[] out = new File[KEEP_FILES];
        int count = 0;
        for (int i = KEEP_FILES - 1; i >= 1; i--) {
            File file = new File(dir, FILE_NAME.replace(".log", "." + i + ".log"));
            if (file.exists()) out[count++] = file;
        }
        File current = new File(dir, FILE_NAME);
        if (current.exists()) out[count++] = current;
        File[] trimmed = new File[count];
        System.arraycopy(out, 0, trimmed, 0, count);
        return trimmed;
    }

    public static synchronized long totalBytes(Context context) {
        long total = 0L;
        for (File file : files(context)) total += file.length();
        return total;
    }

    public static synchronized void clear(Context context) {
        closeLocked();
        for (File file : files(context)) {
            if (!file.delete()) Log.w(TAG, "日志清理失败：" + file);
        }
    }
}
