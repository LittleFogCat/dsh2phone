package tech.xiaoniu.dsh2phone;

/**
 * 静态资源缓存键：去掉 origin 与公网入口前缀，只保留资源相对路径和查询串。
 *
 * <p>同一份 DSH 前端同时经局域网直连（根路径）和公网中继（/dsh/ 前缀）提供。以前缓存
 * 用完整 URL 做键，切换链路后整份客户端 bundle 都会 miss，手机要在 4 Mbps 出口上
 * 重新下载几 MB。两个入口代理到同一台 DSH，路径 + rev 相同就是同一资源，因此可以共用。
 */
final class StaticCacheKey {
    private StaticCacheKey() {
    }

    /**
     * @param url            当前请求的完整地址（调用方已确认同 origin）
     * @param direct         是否局域网直连入口
     * @param publicEntryPath 配对记录的入口前缀，如 /dsh/
     */
    static String of(String url, boolean direct, String publicEntryPath) {
        if (url == null || url.isEmpty()) return null;
        int scheme = url.indexOf("://");
        if (scheme < 0) return null;
        int pathStart = url.indexOf('/', scheme + 3);
        if (pathStart < 0) return "/";
        String relative = url.substring(pathStart);
        if (direct) return relative;
        String prefix = normalizePrefix(publicEntryPath);
        if (prefix.isEmpty()) return relative;
        if (relative.equals(prefix)) return "/";
        if (relative.startsWith(prefix + "/")) return relative.substring(prefix.length());
        return relative;
    }

    /** `/dsh/`、`/dsh` → `/dsh`；空、根路径或无前缀 → 空串。 */
    private static String normalizePrefix(String entryPath) {
        if (entryPath == null) return "";
        String value = entryPath.trim();
        while (value.endsWith("/")) value = value.substring(0, value.length() - 1);
        if (value.isEmpty()) return "";
        if (!value.startsWith("/")) value = "/" + value;
        return value;
    }
}
