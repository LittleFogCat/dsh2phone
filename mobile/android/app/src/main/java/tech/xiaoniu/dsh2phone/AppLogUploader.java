package tech.xiaoniu.dsh2phone;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import javax.net.ssl.HttpsURLConnection;

/**
 * 把 {@link AppLog} 攒下的日志分片传到电脑端（经插件 Remote 方法落到电脑磁盘）。
 *
 * 为什么走 DSH 的 {@code /api/dsh2phone/appLogUpload} 而不是新开一条上传通道：这条路上
 * 设备门禁、DSH cookie、TLS 指纹都已经就绪，公网中继和局域网直连都能用，不需要给 relay
 * 的生产门禁加新协议。配对失效时它也会跟着失效——这正是我们想要的信任边界。
 *
 * 增量上传：每个文件记住上次传到的字节偏移，失败不推进，下次从断点继续。所以「先失败、
 * 连上以后补齐」是天然的，不需要在内存里排队。
 */
final class AppLogUploader {
    /** 单片原始字节数；base64 后会涨到约 64 KB，留给网关和 nginx 足够余量。 */
    static final int CHUNK_BYTES = 48 * 1024;
    private static final String API_PATH = "/api/dsh2phone/appLogUpload";
    private static final String PREFS = "dsh2phone-applog";
    private static final String KEY_LAST_UPLOAD = "lastUploadAt";
    /** 自动上传的最小间隔：页面每次加载成功都传一次没必要。 */
    static final long AUTO_INTERVAL_MS = 10 * 60 * 1000L;

    private AppLogUploader() {
    }

    /** 上传结果，用于界面上给一句人话。 */
    static final class Result {
        final boolean ok;
        final int chunks;
        final long bytes;
        final String error;

        Result(boolean ok, int chunks, long bytes, String error) {
            this.ok = ok;
            this.chunks = chunks;
            this.bytes = bytes;
            this.error = error;
        }

        static Result fail(String error) {
            return new Result(false, 0, 0, error);
        }
    }

    /**
     * 上传入口地址。
     *
     * @param direct true = 局域网直连（根就是 DSH 根，没有 /dsh 前缀）
     */
    static String endpointFor(Pairing pairing, String origin, boolean direct) {
        String prefix = "";
        if (!direct) {
            prefix = pairing.entryPath == null || pairing.entryPath.isEmpty() ? "/dsh/" : pairing.entryPath;
            if (prefix.endsWith("/")) prefix = prefix.substring(0, prefix.length() - 1);
        }
        return origin + prefix + API_PATH;
    }

    static boolean dueForAutoUpload(Context context) {
        long last = prefs(context).getLong(KEY_LAST_UPLOAD, 0L);
        return System.currentTimeMillis() - last >= AUTO_INTERVAL_MS;
    }

    /**
     * 把本地日志从上次断点继续传到电脑。
     *
     * @param fp 直连边缘的证书指纹；公网链路传 null
     */
    static Result upload(Context context, Pairing pairing, String origin, boolean direct, String fp) {
        if (pairing == null) return Result.fail("还没有配对");
        File[] files = AppLog.files(context);
        if (files.length == 0) return Result.fail("本机还没有日志");
        String endpoint = endpointFor(pairing, origin, direct);
        SharedPreferences prefs = prefs(context);
        String device = deviceLabel();

        int chunks = 0;
        long bytes = 0L;
        for (File file : files) {
            String key = "off:" + file.getName();
            long offset = prefs.getLong(key, 0L);
            // 文件被轮转/清理后长度会缩水：从头发。
            if (offset > file.length()) offset = 0L;
            while (offset < file.length()) {
                long plan = Math.min(CHUNK_BYTES, file.length() - offset);
                byte[] chunk;
                try {
                    chunk = readChunk(file, offset, (int) plan);
                } catch (Exception error) {
                    return new Result(false, chunks, bytes, "读日志失败：" + error);
                }
                if (chunk.length == 0) break;
                String body = envelope(device, file.getName(), chunk);
                String error = post(endpoint, body, pairing, fp);
                if (error != null) {
                    return new Result(false, chunks, bytes, error);
                }
                offset += chunk.length;
                chunks++;
                bytes += chunk.length;
                prefs.edit().putLong(key, offset).apply();
            }
        }
        prefs.edit().putLong(KEY_LAST_UPLOAD, System.currentTimeMillis()).apply();
        AppLog.i("upload", "日志已上传 " + chunks + " 段 / " + bytes + " B → " + endpoint);
        return new Result(true, chunks, bytes, null);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String deviceLabel() {
        String model = Build.MODEL == null ? "device" : Build.MODEL.trim();
        if (model.isEmpty()) model = "device";
        return model;
    }

    /** 与 typert 网关的请求形状一致（见 tools/plugin-health-rpc.mjs）。 */
    private static String envelope(String device, String fileName, byte[] chunk) {
        String base64 = Base64.encodeToString(chunk, Base64.NO_WRAP);
        return "{\"type\":\"client-request\""
                + ",\"rpcId\":\"" + UUID.randomUUID() + "\""
                + ",\"method\":\"dsh2phone/appLogUpload\""
                + ",\"payload\":{\"args\":{"
                + "\"device\":\"" + AppLogFormat.escape(device) + "\""
                + ",\"file\":\"" + AppLogFormat.escape(fileName) + "\""
                + ",\"chunk\":\"" + base64 + "\""
                + "}}}";
    }

    /** @return null = 成功；否则是给人看的错误描述 */
    private static String post(String endpoint, String body, Pairing pairing, String fp) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(endpoint).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(20000);
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Cookie", pairing.cookieHeader());
            conn.setRequestProperty("User-Agent", "dsh2phone-applog");
            if (conn instanceof HttpsURLConnection) {
                if (fp != null) {
                    // 直连边缘是自签证书：只认 relay 转介过来的那张（同 LanDirect.probe）。
                    LanDirect.pinFingerprint((HttpsURLConnection) conn, fp);
                } else if (pairing.allowBadCert) {
                    Tls.allow((HttpsURLConnection) conn);
                }
            }
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(payload);
            }
            int status = conn.getResponseCode();
            String text = readAll(status >= 200 && status < 300 ? conn.getInputStream() : conn.getErrorStream());
            if (status != 200) {
                return "电脑端返回 HTTP " + status + "：" + shorten(text);
            }
            // 网关成功时 result.ok=true，方法自己再返回 { ok: true }。
            if (text.contains("\"ok\":true")) return null;
            return "电脑端未接受：" + shorten(text);
        } catch (Exception error) {
            return "连接失败：" + error;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String shorten(String text) {
        if (text == null) return "";
        String trimmed = text.trim();
        return trimmed.length() <= 180 ? trimmed : trimmed.substring(0, 180) + "…";
    }

    private static byte[] readChunk(File file, long offset, int length) throws Exception {
        try (InputStream in = new FileInputStream(file)) {
            long skipped = 0L;
            while (skipped < offset) {
                long step = in.skip(offset - skipped);
                if (step <= 0) break;
                skipped += step;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(length);
            byte[] buffer = new byte[8192];
            int remaining = length;
            while (remaining > 0) {
                int read = in.read(buffer, 0, Math.min(buffer.length, remaining));
                if (read < 0) break;
                out.write(buffer, 0, read);
                remaining -= read;
            }
            return out.toByteArray();
        }
    }

    private static String readAll(InputStream input) {
        if (input == null) return "";
        try (InputStream in = input) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) >= 0) {
                out.write(buffer, 0, read);
                total += read;
                if (total > 64 * 1024) break;
            }
            return out.toString("UTF-8");
        } catch (Exception error) {
            return "";
        }
    }
}
