package tech.xiaoniu.dsh2phone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 日志行格式与脱敏：能解析、单行、绝不带凭据。 */
public class AppLogFormatTest {

    @Test
    public void lineCarriesLevelTagAndMessage() {
        String line = AppLogFormat.line(1_700_000_000_000L, "W", "entry", "回落公网 direct=false");
        assertTrue(line.startsWith("{\"t\":\""));
        assertTrue(line.contains("\"lvl\":\"W\""));
        assertTrue(line.contains("\"tag\":\"entry\""));
        assertTrue(line.contains("\"msg\":\"回落公网 direct=false\""));
        assertTrue(line.endsWith("}"));
    }

    @Test
    public void timestampIsIsoWithOffset() {
        String stamp = AppLogFormat.timestamp(1_700_000_000_000L);
        // 2023-11-15T06:13:20.000+08:00 这类形状；这里只锁形状（时区随设备）。
        assertTrue(stamp.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}[+-]\\d{2}:\\d{2}"));
    }

    @Test
    public void escapeKeepsLineSingle() {
        String text = AppLogFormat.escape("第一行\n第二行\t\"引号\" \\反斜杠");
        assertFalse(text.contains("\n"));
        assertFalse(text.contains("\t"));
        assertTrue(text.contains("\\n"));
        assertTrue(text.contains("\\t"));
        assertTrue(text.contains("\\\"引号\\\""));
        assertTrue(text.contains("\\\\反斜杠"));
    }

    @Test
    public void escapeTurnsControlCharsIntoUnicodeEscapes() {
        assertEquals("a\\u0001b", AppLogFormat.escape("a\u0001b"));
    }

    @Test
    public void sanitizeRemovesCookies() {
        String text = AppLogFormat.sanitize("Cookie: dshdev=abc123; dsh-auth-9f8e=xyz789; other=1");
        assertFalse(text.contains("abc123"));
        assertFalse(text.contains("xyz789"));
        assertTrue(text.contains("dshdev=***"));
        assertTrue(text.contains("dsh-auth-9f8e=***"));
        assertTrue(text.contains("other=1"));
    }

    @Test
    public void sanitizeRemovesQuerySecrets() {
        String text = AppLogFormat.sanitize("GET /dsh-pair?code=SECRET123&token=SECRET456 200");
        assertFalse(text.contains("SECRET123"));
        assertFalse(text.contains("SECRET456"));
        assertTrue(text.contains("code=***"));
        assertTrue(text.contains("token=***"));
    }

    @Test
    public void sanitizeKeepsWebViewErrorCode() {
        String text = AppLogFormat.sanitize(
                "主框架网络错误 code=-2 desc=net::ERR_NAME_NOT_RESOLVED https://relay.example/dsh/");
        assertTrue(text.contains("code=-2 desc=net::ERR_NAME_NOT_RESOLVED"));
        assertTrue(text.contains("https://relay.example/dsh/"));
    }

    @Test
    public void sanitizeRemovesBearerTokens() {
        String text = AppLogFormat.sanitize("Authorization: Bearer abc.def.ghi");
        assertFalse(text.contains("abc.def.ghi"));
        assertTrue(text.contains("Bearer ***"));
    }

    @Test
    public void sanitizeTruncatesHugeMessages() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < AppLogFormat.MAX_MESSAGE + 50; i++) sb.append('x');
        String out = AppLogFormat.sanitize(sb.toString());
        assertTrue(out.endsWith("…(truncated)"));
        assertEquals(AppLogFormat.MAX_MESSAGE + "…(truncated)".length(), out.length());
    }

    @Test
    public void sanitizeHandlesNull() {
        assertEquals("", AppLogFormat.sanitize(null));
        assertEquals("", AppLogFormat.escape(null));
    }

    @Test
    public void stackTraceStaysOnOneLine() {
        RuntimeException error = new RuntimeException("boom");
        String text = AppLogFormat.stackTrace(error);
        assertTrue(text.startsWith("java.lang.RuntimeException: boom"));
        assertTrue(text.contains(" | "));
        assertFalse(text.contains("\n"));
    }
}
