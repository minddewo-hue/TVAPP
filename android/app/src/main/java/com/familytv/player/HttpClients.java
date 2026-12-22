package com.familytv.player;

import java.net.URI;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import okhttp3.ConnectionPool;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;

/**
 * Provides dual OkHttpClient instances sharing a single connection pool:
 * 1) {@link #apiClient()} for control-plane JSON/SSE API calls (no automatic redirects).
 * 2) {@link #mediaClient(String, String, String)} for ExoPlayer, VideoCache, and CoverLoader,
 *    which follows redirects safely while stripping {@code X-Device-Id} and {@code X-Device-Key}
 *    on any cross-origin request or redirect so credentials never leak to third-party CDNs.
 */
final class HttpClients {
    private static final ConnectionPool POOL = new ConnectionPool(8, 5, TimeUnit.MINUTES);

    private static final OkHttpClient BASE_API_CLIENT = new OkHttpClient.Builder()
        .connectionPool(POOL)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(true)
        .build();

    private static final OkHttpClient NO_REDIRECT_DOWNLOAD_CLIENT = BASE_API_CLIENT.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build();

    private HttpClients() {
    }

    static OkHttpClient apiClient() {
        return BASE_API_CLIENT;
    }

    static OkHttpClient noRedirectClient() {
        return NO_REDIRECT_DOWNLOAD_CLIENT;
    }

    static OkHttpClient mediaClient(String serverBase, String deviceId, String deviceKey) {
        final ParsedOrigin trusted = ParsedOrigin.parse(serverBase);
        final String safeId = deviceId == null ? "" : deviceId.trim();
        final String safeKey = deviceKey == null ? "" : deviceKey.trim();

        Interceptor isolationInterceptor = chain -> {
            Request original = chain.request();
            HttpUrl url = original.url();
            Request.Builder builder = original.newBuilder();
            if (trusted != null && trusted.isTrustedApiPath(url)) {
                if (!safeId.isEmpty()) {
                    builder.header("X-Device-Id", safeId);
                }
                if (!safeKey.isEmpty()) {
                    builder.header("X-Device-Key", safeKey);
                }
            } else {
                builder.removeHeader("X-Device-Id");
                builder.removeHeader("X-Device-Key");
                builder.removeHeader("Authorization");
                String host = url.host().toLowerCase(Locale.US);
                if (original.header("Referer") == null) {
                    if (host.endsWith(".bilivideo.com") || host.endsWith(".hdslb.com")
                            || host.endsWith(".bilibili.com")) {
                        builder.header("Referer", "https://www.bilibili.com/");
                    } else if (host.endsWith(".douyinpic.com") || host.endsWith(".douyinvod.com")
                            || host.endsWith(".douyin.com")) {
                        builder.header("Referer", "https://www.douyin.com/");
                    }
                }
            }
            return chain.proceed(builder.build());
        };

        return BASE_API_CLIENT.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .addInterceptor(isolationInterceptor)
            .addNetworkInterceptor(isolationInterceptor)
            .build();
    }

    static boolean isSameServerApiUrl(String serverBase, String targetUrl) {
        ParsedOrigin trusted = ParsedOrigin.parse(serverBase);
        HttpUrl parsed = targetUrl == null ? null : HttpUrl.parse(targetUrl);
        return trusted != null && parsed != null && trusted.isTrustedApiPath(parsed);
    }

    private static final class ParsedOrigin {
        final String scheme;
        final String host;
        final int port;
        final String basePath;

        private ParsedOrigin(String scheme, String host, int port, String basePath) {
            this.scheme = scheme;
            this.host = host;
            this.port = port;
            this.basePath = basePath;
        }

        static ParsedOrigin parse(String rawBase) {
            if (rawBase == null || rawBase.trim().isEmpty()) {
                return null;
            }
            try {
                URI uri = URI.create(rawBase.trim());
                String scheme = uri.getScheme();
                String host = uri.getHost();
                if (scheme == null || host == null) return null;
                if (host.startsWith("[") && host.endsWith("]")) {
                    host = host.substring(1, host.length() - 1);
                }
                int port = uri.getPort();
                if (port <= 0) {
                    port = "https".equalsIgnoreCase(scheme) ? 443 : 80;
                }
                String path = uri.getPath() == null ? "" : uri.getPath();
                while (path.endsWith("/")) {
                    path = path.substring(0, path.length() - 1);
                }
                return new ParsedOrigin(
                    scheme.toLowerCase(Locale.US),
                    host.toLowerCase(Locale.US),
                    port,
                    path);
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }

        boolean isTrustedApiPath(HttpUrl url) {
            if (url == null) return false;
            String targetHost = url.host().toLowerCase(Locale.US);
            if (!scheme.equalsIgnoreCase(url.scheme())
                    || !host.equals(targetHost)
                    || port != url.port()) {
                return false;
            }
            String expectedPrefix = basePath + "/api/";
            String actualPath = url.encodedPath();
            return actualPath != null && actualPath.startsWith(expectedPrefix);
        }
    }
}
