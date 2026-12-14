package tech.xiaoniu.dsh2phone;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * App 日志的行格式与脱敏（纯逻辑，单测覆盖）。
 *
 * 为什么要单独抽出来：日志要能上传到电脑上给人看，所以必须①一行一条、能被解析，②绝不
 * 把 cookie / token / 配对码写进去——手机上排查问题的日志一旦带密钥，上传就等于泄露。
 */
final class AppLogFormat {
    /** 单条消息上限：调用栈也够用，又不会让一行撑爆内存。 */
    static final int MAX_MESSAGE = 4000;

    /** dshdev=… / dsh-auth-xxx=… 这类 cookie。 */
    private static final Pattern COOKIE_PAIR =
            Pattern.compile("((?:dshdev|dsh-auth-[0-9A-Za-z_-]+)=)[^;\\s,]+");
    /**
     * ?token=… / &code=… / key=… 这类查询串里的凭据。
     *
     * <p>只认 `?` / `&` 后面的 code，不能按单词边界匹配：WebView 的错误日志里
     * `code=-2 desc=net::ERR_NAME_NOT_RESOLVED` 的 code 是错误码，不是配对码。
     */
    private static final Pattern SECRET_QUERY =
            Pattern.compile("((?:[?&](?:token|code|key|secret)|\\b(?:token|secret|key))=)[^&\\s,]+",
                    Pattern.CASE_INSENSITIVE);
    /** Authorization: Bearer xxx */
    private static final Pattern BEARER = Pattern.compile("(Bearer\\s+)[^\\s,]+");

    private AppLogFormat() {
    }

    /**
     * 拼一行 JSONL：{@code {"t":..,"lvl":"I","tag":..,"msg":..}}。
     *
     * 手写而不是用 org.json：后者在 JVM 单元测试里是 stub（调用返回 null / 抛异常），
     * 而这一段恰恰最需要被测试钉住。
     */
    static String line(long epochMillis, String level, String tag, String message) {
        StringBuilder sb = new StringBuilder(160);
        sb.append("{\"t\":\"").append(timestamp(epochMillis)).append("\"");
        sb.append(",\"lvl\":\"").append(escape(level == null ? "I" : level)).append("\"");
        sb.append(",\"tag\":\"").append(escape(tag == null ? "app" : tag)).append("\"");
        sb.append(",\"msg\":\"").append(escape(sanitize(message))).append("\"}");
        return sb.toString();
    }

    /** 本地时间到毫秒，带时区偏移（手机可能跨时区，日志要能对齐电脑上的时间）。 */
    static String timestamp(long epochMillis) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US);
        return fmt.format(new Date(epochMillis));
    }

    /** 去掉 cookie / token / 配对码，再截断超长消息。 */
    static String sanitize(String message) {
        if (message == null) return "";
        String out = COOKIE_PAIR.matcher(message).replaceAll("$1***");
        out = SECRET_QUERY.matcher(out).replaceAll("$1***");
        out = BEARER.matcher(out).replaceAll("$1***");
        if (out.length() > MAX_MESSAGE) {
            out = out.substring(0, MAX_MESSAGE) + "…(truncated)";
        }
        return out;
    }

    /** JSON 字符串转义：控制字符、引号、反斜杠。非 BMP 字符原样保留（UTF-8 落盘无损）。 */
    static String escape(String text) {
        if (text == null) return "";
        StringBuilder sb = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    /** 调用栈压成单行：上传后不用对着多行日志重新拼栈。 */
    static String stackTrace(Throwable error) {
        if (error == null) return "";
        StringBuilder sb = new StringBuilder(error.toString());
        StackTraceElement[] frames = error.getStackTrace();
        int limit = Math.min(frames.length, 12);
        for (int i = 0; i < limit; i++) sb.append(" | ").append(frames[i].toString());
        if (frames.length > limit) sb.append(" | …");
        return sb.toString();
    }
}
