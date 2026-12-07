package com.cyberquant.valiant.web;

import com.alibaba.fastjson2.JSON;
import com.cyberquant.valiant.logging.LogEvents;
import com.cyberquant.valiant.logging.LoggingContext;
import com.sun.net.httpserver.HttpExchange;
import org.slf4j.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

/**
 * 两类 Web API 共用的请求安全和 JSON 响应能力。
 */
public final class WebApiSupport {

    public static final int MAX_REQUEST_BODY_BYTES = 64 * 1024;
    private static final String RESPONSE_STATUS_ATTRIBUTE = WebApiSupport.class.getName() + ".responseStatus";
    private static final long MAX_REQUEST_AGE_MILLIS = TimeUnit.SECONDS.toMillis(30);
    private static final int MAX_IDEMPOTENCY_KEYS = 10_000;

    private WebApiSupport() {
    }

    public static byte[] readRequestBody(InputStream input) throws IOException {
        try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8 * 1024];
            int total = 0;
            int read;
            while ((read = input.read(buffer)) != -1) {
                total += read;
                if (total > MAX_REQUEST_BODY_BYTES) {
                    throw new PayloadTooLargeException("request body exceeds 64 KiB");
                }
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        }
    }

    public static void authenticate(HttpExchange exchange, String token) {
        if (token == null || token.length() < 32) {
            throw new IllegalStateException("authentication token must contain at least 32 characters");
        }
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        String expected = "Bearer " + token;
        if (authorization == null || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
            authorization.getBytes(StandardCharsets.UTF_8))) {
            throw new UnauthorizedException("unauthorized");
        }
    }

    public static void sendJson(HttpExchange exchange, int statusCode, Object response) throws IOException {
        sendJsonBytes(exchange, statusCode, JSON.toJSONBytes(response), null);
    }

    public static void sendCached(HttpExchange exchange, CachedResponse response) throws IOException {
        sendJsonBytes(exchange, response.statusCode(), response.body(), response.etag());
    }

    public static CachedResponse cachedResponse(int statusCode, Object response, String etag) {
        return new CachedResponse(statusCode, JSON.toJSONBytes(response), etag);
    }

    public static String fingerprint(String... values) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String value : values) {
                digest.update(Objects.toString(value, "<null>").getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static void sendJsonBytes(HttpExchange exchange, int statusCode, byte[] bytes, String etag)
        throws IOException {
        markResponseStatus(exchange, statusCode);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        if (etag != null) {
            exchange.getResponseHeaders().set("ETag", etag);
        }
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    public static void sendTradingError(HttpExchange exchange, int statusCode, String message) throws IOException {
        String requestId = requestId(exchange);
        sendJson(exchange, statusCode, Map.of("error", message, "code", statusCode, "requestId", requestId));
    }

    /**
     * 为一次 HTTP 调用建立 requestId、MDC 和访问日志计时。
     *
     * @param logger 请求所属日志器
     * @param exchange HTTP exchange
     * @param appName 应用名称
     * @param instanceId 实例标识
     * @return 请求日志作用域
     */
    public static RequestLog beginRequest(Logger logger, HttpExchange exchange, String appName, String instanceId) {
        String requestId = requestId(exchange);
        exchange.getResponseHeaders().set("X-Request-ID", requestId);
        Map<String, String> context = Map.of(LoggingContext.APP, appName, LoggingContext.INSTANCE, instanceId,
            LoggingContext.REQUEST_ID, requestId);
        LoggingContext.Scope scope = LoggingContext.open(context);
        return new RequestLog(logger, exchange, requestId, scope);
    }

    /**
     * 返回当前请求标识，非法外部值会被替换。
     *
     * @param exchange HTTP exchange
     * @return 安全请求标识
     */
    public static String requestId(HttpExchange exchange) {
        String established = exchange.getResponseHeaders().getFirst("X-Request-ID");
        if (established != null && established.matches("[A-Za-z0-9._-]{1,128}")) {
            return established;
        }
        String supplied = exchange.getRequestHeaders().getFirst("X-Request-ID");
        if (supplied != null && supplied.matches("[A-Za-z0-9._-]{1,128}")) {
            return supplied;
        }
        return UUID.randomUUID().toString();
    }

    /**
     * 记录非 JSON 响应的状态码。
     *
     * @param exchange HTTP exchange
     * @param statusCode HTTP 状态码
     */
    public static void markResponseStatus(HttpExchange exchange, int statusCode) {
        exchange.setAttribute(RESPONSE_STATUS_ATTRIBUTE, statusCode);
    }

    /**
     * 检查请求时间戳是否处于允许的时间窗口。写操作的幂等键由 {@link IdempotencyCache} 校验。
     */
    public static final class ReplayGuard {

        public void validateTimestamp(HttpExchange exchange) {
            String timestampHeader = exchange.getRequestHeaders().getFirst("X-Request-Timestamp");
            long timestamp;
            try {
                timestamp = Long.parseLong(timestampHeader);
            } catch (RuntimeException e) {
                throw new UnauthorizedException("invalid request timestamp");
            }
            long now = System.currentTimeMillis();
            if (Math.abs(now - timestamp) > MAX_REQUEST_AGE_MILLIS) {
                throw new UnauthorizedException("request timestamp is stale");
            }
        }
    }

    /**
     * 缓存成功写操作结果，使响应丢失后的相同幂等键重试返回原结果。
     */
    public static final class IdempotencyCache {

        private final ConcurrentMap<String, CacheEntry> entries = new ConcurrentHashMap<>();

        public Permit acquire(HttpExchange exchange, String requestFingerprint) {
            String key = exchange.getRequestHeaders().getFirst("X-Idempotency-Key");
            if (key == null || !key.matches("[A-Za-z0-9._-]{16,128}")) {
                throw new UnauthorizedException("invalid idempotency key");
            }
            cleanup();
            CacheEntry candidate = new CacheEntry(requestFingerprint, System.currentTimeMillis());
            CacheEntry existing = entries.putIfAbsent(key, candidate);
            CacheEntry selected = existing == null ? candidate : existing;
            if (!selected.fingerprint.equals(requestFingerprint)) {
                throw new IdempotencyKeyConflictException("idempotency key was used for another request");
            }
            return new Permit(key, selected, existing == null);
        }

        private void cleanup() {
            long now = System.currentTimeMillis();
            if (entries.size() < MAX_IDEMPOTENCY_KEYS) {
                return;
            }
            entries.entrySet().removeIf(entry -> entry.getValue().response.isDone()
                && now - entry.getValue().createdAt > MAX_REQUEST_AGE_MILLIS);
            if (entries.size() >= MAX_IDEMPOTENCY_KEYS) {
                throw new UnauthorizedException("idempotency key capacity exceeded");
            }
        }

        public final class Permit {

            private final String key;
            private final CacheEntry entry;
            private final boolean owner;

            private Permit(String key, CacheEntry entry, boolean owner) {
                this.key = key;
                this.entry = entry;
                this.owner = owner;
            }

            public boolean owner() {
                return owner;
            }

            public CachedResponse awaitResponse() {
                try {
                    return entry.response.join();
                } catch (CompletionException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof RuntimeException runtimeException) {
                        throw runtimeException;
                    }
                    throw new IllegalStateException("idempotent request failed", cause);
                }
            }

            public void complete(CachedResponse response) {
                if (!owner) {
                    throw new IllegalStateException("only the idempotency owner can complete a request");
                }
                entry.response.complete(response);
            }

            public void fail(Throwable failure) {
                if (owner) {
                    entry.response.completeExceptionally(failure);
                    entries.remove(key, entry);
                }
            }
        }

        private final class CacheEntry {

            private final String fingerprint;
            private final long createdAt;
            private final CompletableFuture<CachedResponse> response = new CompletableFuture<>();

            private CacheEntry(String fingerprint, long createdAt) {
                this.fingerprint = fingerprint;
                this.createdAt = createdAt;
            }
        }
    }

    public record CachedResponse(int statusCode, byte[] body, String etag) {

        public CachedResponse {
            body = body.clone();
        }

        @Override
        public byte[] body() {
            return body.clone();
        }
    }

    /**
     * 关闭时输出一次标准 HTTP 访问日志并恢复 MDC。
     */
    public static final class RequestLog implements AutoCloseable {

        private final Logger logger;
        private final HttpExchange exchange;
        private final String requestId;
        private final LoggingContext.Scope scope;
        private final long startedAtNanos = System.nanoTime();

        private RequestLog(Logger logger, HttpExchange exchange, String requestId, LoggingContext.Scope scope) {
            this.logger = Objects.requireNonNull(logger, "logger");
            this.exchange = Objects.requireNonNull(exchange, "exchange");
            this.requestId = requestId;
            this.scope = scope;
        }

        public String requestId() {
            return requestId;
        }

        @Override
        public void close() {
            try {
                Object responseStatus = exchange.getAttribute(RESPONSE_STATUS_ATTRIBUTE);
                int statusCode = responseStatus instanceof Integer status ? status : 500;
                long durationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
                logger.info("event={} requestId={} method={} path={} status={} durationMs={}",
                    LogEvents.HTTP_REQUEST_COMPLETED, requestId, exchange.getRequestMethod(),
                    exchange.getRequestURI().getPath(), statusCode, durationMillis);
            } finally {
                scope.close();
            }
        }
    }

    public static final class UnauthorizedException extends RuntimeException {

        public UnauthorizedException(String message) {
            super(message);
        }
    }

    public static final class IdempotencyKeyConflictException extends RuntimeException {

        public IdempotencyKeyConflictException(String message) {
            super(message);
        }
    }

    public static final class PayloadTooLargeException extends RuntimeException {

        public PayloadTooLargeException(String message) {
            super(message);
        }
    }
}
