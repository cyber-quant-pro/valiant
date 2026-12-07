package com.cyberquant.valiant.management;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.logging.AuditLog;
import com.cyberquant.valiant.logging.LogEvents;
import com.cyberquant.valiant.management.ConfigStore.ConfigCommitUncertainException;
import com.cyberquant.valiant.management.ConfigStore.ConfigRevisionNotFoundException;
import com.cyberquant.valiant.management.ConfigStore.ConfigStoreException;
import com.cyberquant.valiant.management.ConfigStore.ConfigValidationException;
import com.cyberquant.valiant.management.ConfigStore.ConfigVersionConflictException;
import com.cyberquant.valiant.management.LogFileService.LogFileException;
import com.cyberquant.valiant.management.LogFileService.LogFileNotFoundException;
import com.cyberquant.valiant.management.LogFileService.OpenedLogFile;
import com.cyberquant.valiant.web.WebApi;
import com.cyberquant.valiant.web.WebApiSupport;
import com.cyberquant.valiant.web.WebApiSupport.CachedResponse;
import com.cyberquant.valiant.web.WebApiSupport.IdempotencyCache;
import com.cyberquant.valiant.web.WebApiSupport.IdempotencyKeyConflictException;
import com.cyberquant.valiant.web.WebApiSupport.PayloadTooLargeException;
import com.cyberquant.valiant.web.WebApiSupport.ReplayGuard;
import com.cyberquant.valiant.web.WebApiSupport.UnauthorizedException;
import com.sun.net.httpserver.HttpExchange;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * 策略管理器访问的独立管理 API，不包含版本路径段。
 */
@Slf4j
public final class ManagementWebApi implements WebApi {

    private static final String METADATA_PATH = "/management/metadata";
    private static final String HEALTH_PATH = "/management/health";
    private static final String SCHEMA_PATH = "/management/config/schema";
    private static final String CONFIG_PATH = "/management/config";
    private static final String VALIDATE_PATH = "/management/config/validate";
    private static final String REVISIONS_PATH = "/management/config/revisions";
    private static final String ROLLBACK_PATH = "/management/config/rollback";
    private static final String LOG_FILES_PATH = "/management/logs/files";
    private static final String LOG_TAIL_PATH = "/management/logs/tail";
    private static final String LOG_DOWNLOAD_PATH = "/management/logs/download";
    private static final String LOG_STREAM_PATH = "/management/logs/stream";
    private static final long LOG_STREAM_TIMEOUT_MILLIS = TimeUnit.MINUTES.toMillis(30);
    private static final long LOG_STREAM_POLL_MILLIS = 500;
    private static final long LOG_STREAM_HEARTBEAT_MILLIS = TimeUnit.SECONDS.toMillis(15);
    private static final int LOG_STREAM_READ_BUFFER_SIZE = 8 * 1024;
    private static final int MAX_STREAM_LINE_BYTES = 64 * 1024;
    private static final ScheduledExecutorService LOG_STREAM_WATCHDOG =
        Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "management-log-stream-watchdog");
            thread.setDaemon(true);
            return thread;
        });

    private final ApplicationDescriptor descriptor;
    private final ConfigStore configStore;
    private final ConfigSchemaProvider schemaProvider;
    private final RuntimeHealthService healthService;
    private final String authenticationToken;
    private final Runnable healthRefresher;
    private final LogFileService logFileService;
    private final long logStreamTimeoutMillis;
    private final long logStreamHeartbeatMillis;
    private final AtomicReference<HttpExchange> activeLogStream = new AtomicReference<>();
    private final ReplayGuard timestampGuard = new ReplayGuard();
    private final IdempotencyCache idempotencyCache = new IdempotencyCache();

    public ManagementWebApi(ApplicationDescriptor descriptor, ConfigStore configStore,
                            ConfigSchemaProvider schemaProvider, RuntimeHealthService healthService,
                            String authenticationToken) {
        this(descriptor, configStore, schemaProvider, healthService, authenticationToken, () -> {
        });
    }

    public ManagementWebApi(ApplicationDescriptor descriptor, ConfigStore configStore,
                            ConfigSchemaProvider schemaProvider, RuntimeHealthService healthService,
                            String authenticationToken, Runnable healthRefresher) {
        this(descriptor, configStore, schemaProvider, healthService, authenticationToken, healthRefresher,
            defaultLogFileService(configStore), LOG_STREAM_TIMEOUT_MILLIS, LOG_STREAM_HEARTBEAT_MILLIS);
    }

    ManagementWebApi(ApplicationDescriptor descriptor, ConfigStore configStore,
                     ConfigSchemaProvider schemaProvider, RuntimeHealthService healthService,
                     String authenticationToken, Runnable healthRefresher, LogFileService logFileService) {
        this(descriptor, configStore, schemaProvider, healthService, authenticationToken, healthRefresher,
            logFileService, LOG_STREAM_TIMEOUT_MILLIS, LOG_STREAM_HEARTBEAT_MILLIS);
    }

    ManagementWebApi(ApplicationDescriptor descriptor, ConfigStore configStore,
                     ConfigSchemaProvider schemaProvider, RuntimeHealthService healthService,
                     String authenticationToken, Runnable healthRefresher, LogFileService logFileService,
                     long logStreamTimeoutMillis) {
        this(descriptor, configStore, schemaProvider, healthService, authenticationToken, healthRefresher,
            logFileService, logStreamTimeoutMillis, LOG_STREAM_HEARTBEAT_MILLIS);
    }

    ManagementWebApi(ApplicationDescriptor descriptor, ConfigStore configStore,
                     ConfigSchemaProvider schemaProvider, RuntimeHealthService healthService,
                     String authenticationToken, Runnable healthRefresher, LogFileService logFileService,
                     long logStreamTimeoutMillis, long logStreamHeartbeatMillis) {
        this.descriptor = java.util.Objects.requireNonNull(descriptor, "descriptor");
        this.configStore = java.util.Objects.requireNonNull(configStore, "configStore");
        this.schemaProvider = schemaProvider == null ? ConfigSchemaProvider.objectSchema() : schemaProvider;
        this.healthService = java.util.Objects.requireNonNull(healthService, "healthService");
        if (authenticationToken == null || authenticationToken.length() < 32) {
            throw new IllegalArgumentException("management token must contain at least 32 characters");
        }
        this.authenticationToken = authenticationToken;
        this.healthRefresher = java.util.Objects.requireNonNull(healthRefresher, "healthRefresher");
        this.logFileService = java.util.Objects.requireNonNull(logFileService, "logFileService");
        if (logStreamTimeoutMillis < 1 || logStreamHeartbeatMillis < 1) {
            throw new IllegalArgumentException("log stream timeout and heartbeat must be positive");
        }
        this.logStreamTimeoutMillis = logStreamTimeoutMillis;
        this.logStreamHeartbeatMillis = logStreamHeartbeatMillis;
    }

    @Override
    public void registerRoutes(RouteRegistry routes) {
        routes.add(METADATA_PATH, exchange -> handle(exchange, METADATA_PATH, "GET", false, false, this::metadata));
        routes.add(HEALTH_PATH, exchange -> handle(exchange, HEALTH_PATH, "GET", false, false, this::health));
        routes.add(SCHEMA_PATH, exchange -> handle(exchange, SCHEMA_PATH, "GET", false, false, this::schema));
        routes.add(VALIDATE_PATH, exchange -> handle(exchange, VALIDATE_PATH, "POST", true, false, this::validate));
        routes.add(REVISIONS_PATH, exchange -> handle(exchange, REVISIONS_PATH, "GET", false, false, this::revisions));
        routes.add(ROLLBACK_PATH, exchange -> handle(exchange, ROLLBACK_PATH, "POST", true, true, this::rollback));
        routes.add(LOG_FILES_PATH, exchange -> handle(exchange, LOG_FILES_PATH, "GET", false, false, this::logFiles));
        routes.add(LOG_TAIL_PATH, exchange -> handle(exchange, LOG_TAIL_PATH, "GET", false, false, this::tailLog));
        routes.add(LOG_DOWNLOAD_PATH,
            exchange -> handle(exchange, LOG_DOWNLOAD_PATH, "GET", false, false, this::downloadLog));
        routes.add(LOG_STREAM_PATH,
            exchange -> handle(exchange, LOG_STREAM_PATH, "GET", false, false, this::streamLog));
        routes.add(CONFIG_PATH, exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                handle(exchange, CONFIG_PATH, "GET", false, false, this::readConfig);
            } else {
                handle(exchange, CONFIG_PATH, "PUT", true, true, this::saveConfig);
            }
        });
    }

    @Override
    public void onServerStopping() {
        HttpExchange exchange = activeLogStream.getAndSet(null);
        if (exchange != null) {
            exchange.close();
        }
    }

    private void metadata(HttpExchange exchange) throws IOException {
        WebApiSupport.sendJson(exchange, 200, descriptor);
    }

    private void health(HttpExchange exchange) throws IOException {
        try {
            healthRefresher.run();
            healthService.clearRuntimeObservationFailure();
        } catch (RuntimeException e) {
            log.error("Runtime health refresh failed: type={}", e.getClass().getSimpleName(), e);
            healthService.reportRuntimeObservationFailure("runtime health refresh failed");
        }
        try {
            healthService.updateStoredConfigVersion(configStore.currentVersion());
            healthService.clearConfigObservationFailure();
        } catch (ConfigStoreException e) {
            log.error("Unable to refresh stored config version for health: {}", e.getMessage(), e);
            healthService.reportConfigObservationFailure("stored config is unavailable");
        }
        WebApiSupport.sendJson(exchange, 200, healthService.snapshot());
    }

    private void schema(HttpExchange exchange) throws IOException {
        JSONObject response = new JSONObject();
        response.put("schemaVersion", descriptor.schemaVersion());
        response.put("schema", schemaProvider.schema());
        WebApiSupport.sendJson(exchange, 200, response);
    }

    private void readConfig(HttpExchange exchange) throws IOException {
        ConfigSnapshot snapshot = configStore.read();
        exchange.getResponseHeaders().set("ETag", quoteEtag(snapshot.version()));
        JSONObject response = new JSONObject();
        response.put("appConfig", snapshot.config());
        response.put("version", snapshot.version());
        response.put("sha256", snapshot.sha256());
        response.put("updatedAt", snapshot.updatedAt());
        response.put("schemaVersion", descriptor.schemaVersion());
        WebApiSupport.sendJson(exchange, 200, response);
    }

    private void validate(HttpExchange exchange) throws IOException {
        JSONObject candidate = extractAppConfig(readObject(exchange));
        ConfigValidationResult result = configStore.validate(candidate);
        WebApiSupport.sendJson(exchange, 200, result);
    }

    private void saveConfig(HttpExchange exchange) throws IOException {
        JSONObject candidate = extractAppConfig(readObject(exchange));
        String expectedVersion = ifMatch(exchange);
        String fingerprint = WebApiSupport.fingerprint(CONFIG_PATH, expectedVersion, JSON.toJSONString(candidate));
        executeIdempotently(exchange, fingerprint, () -> configStore.save(candidate, expectedVersion), "saved");
    }

    private void revisions(HttpExchange exchange) throws IOException {
        int limit = parseLimit(exchange.getRequestURI().getRawQuery());
        JSONObject response = new JSONObject();
        response.put("revisions", configStore.revisions(limit));
        WebApiSupport.sendJson(exchange, 200, response);
    }

    private void rollback(HttpExchange exchange) throws IOException {
        JSONObject request = readObject(exchange);
        String targetVersion = request.getString("targetVersion");
        String expectedVersion = ifMatch(exchange);
        String fingerprint = WebApiSupport.fingerprint(ROLLBACK_PATH, expectedVersion, targetVersion);
        executeIdempotently(exchange, fingerprint,
            () -> configStore.rollback(targetVersion, expectedVersion), "rolled back");
    }

    private void logFiles(HttpExchange exchange) throws IOException {
        WebApiSupport.sendJson(exchange, 200, Map.of("files", logFileService.files()));
    }

    private void tailLog(HttpExchange exchange) throws IOException {
        String fileName = requiredQueryParameter(exchange, "file");
        String linesValue = queryParameter(exchange, "lines");
        int lines = linesValue == null ? LogFileService.DEFAULT_TAIL_LINES : parseTailLines(linesValue);
        List<String> content = logFileService.tail(fileName, lines);
        WebApiSupport.sendJson(exchange, 200, Map.of("file", fileName, "lines", content));
    }

    private void downloadLog(HttpExchange exchange) throws IOException {
        String fileName = requiredQueryParameter(exchange, "file");
        try (OpenedLogFile file = logFileService.open(fileName)) {
            String contentType = fileName.endsWith(".gz") ? "application/gzip" : "text/plain; charset=utf-8";
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + fileName + "\"");
            WebApiSupport.markResponseStatus(exchange, 200);
            exchange.sendResponseHeaders(200, file.size());
            try (OutputStream output = exchange.getResponseBody()) {
                file.copyTo(output);
            }
        }
    }

    private void streamLog(HttpExchange exchange) throws IOException {
        String fileName = requiredQueryParameter(exchange, "file");
        if (fileName.endsWith(".gz")) {
            throw new IllegalArgumentException("compressed logs cannot be streamed");
        }
        try (OpenedLogFile ignored = logFileService.open(fileName)) {
            // Validate before committing the SSE response.
        }
        if (!activeLogStream.compareAndSet(null, exchange)) {
            throw new LogStreamConflictException("another log stream is already active");
        }
        try {
            streamLogFile(exchange, fileName);
        } finally {
            activeLogStream.compareAndSet(exchange, null);
        }
    }

    private void streamLogFile(HttpExchange exchange, String fileName) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        WebApiSupport.markResponseStatus(exchange, 200);
        exchange.sendResponseHeaders(200, 0);
        long deadline = System.currentTimeMillis() + logStreamTimeoutMillis;
        long nextHeartbeat = System.currentTimeMillis() + logStreamHeartbeatMillis;
        ScheduledFuture<?> timeout = LOG_STREAM_WATCHDOG.schedule(exchange::close,
            logStreamTimeoutMillis, TimeUnit.MILLISECONDS);
        OpenedLogFile file = logFileService.open(fileName);
        PendingLine pendingLine = new PendingLine();
        try (OutputStream output = exchange.getResponseBody()) {
            long position = file.size();
            output.write(": connected\n\n".getBytes(StandardCharsets.UTF_8));
            output.flush();
            while (System.currentTimeMillis() < deadline && !Thread.currentThread().isInterrupted()) {
                if (!logFileService.isCurrent(file)) {
                    OpenedLogFile replacement;
                    try {
                        replacement = logFileService.open(fileName);
                    } catch (LogFileNotFoundException e) {
                        sleepBeforeNextLogPoll();
                        continue;
                    }
                    file.close();
                    file = replacement;
                    position = 0;
                    pendingLine.reset();
                }
                if (file.size() < position) {
                    position = 0;
                    pendingLine.reset();
                }
                long updatedPosition = streamAvailableLines(file, position, pendingLine, output);
                if (updatedPosition > position) {
                    position = updatedPosition;
                    nextHeartbeat = System.currentTimeMillis() + logStreamHeartbeatMillis;
                    continue;
                }
                if (System.currentTimeMillis() >= nextHeartbeat) {
                    output.write(": heartbeat\n\n".getBytes(StandardCharsets.UTF_8));
                    output.flush();
                    nextHeartbeat = System.currentTimeMillis() + logStreamHeartbeatMillis;
                }
                sleepBeforeNextLogPoll();
            }
        } catch (IOException e) {
            log.debug("event={} reason=client-disconnected", LogEvents.LOG_STREAM_CLOSED);
        } finally {
            timeout.cancel(false);
            file.close();
        }
    }

    private static long streamAvailableLines(OpenedLogFile file, long position, PendingLine pendingLine,
                                             OutputStream output) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(LOG_STREAM_READ_BUFFER_SIZE);
        long nextPosition = position;
        int read;
        while ((read = file.read(buffer, nextPosition)) > 0) {
            nextPosition += read;
            buffer.flip();
            while (buffer.hasRemaining()) {
                byte value = buffer.get();
                if (value == '\n') {
                    writeSseLine(output, pendingLine.value());
                    pendingLine.reset();
                } else if (value != '\r') {
                    pendingLine.append(value);
                }
            }
            buffer.clear();
        }
        return nextPosition;
    }

    private static void writeSseLine(OutputStream output, String line) throws IOException {
        output.write(("data: " + line + "\n\n").getBytes(StandardCharsets.UTF_8));
        output.flush();
    }

    private static void sleepBeforeNextLogPoll() {
        try {
            Thread.sleep(LOG_STREAM_POLL_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static Throwable sanitizedDiagnostic(Throwable failure) {
        RuntimeException diagnostic = new RuntimeException(
            "sanitized diagnostic: " + failure.getClass().getSimpleName());
        diagnostic.setStackTrace(failure.getStackTrace());
        return diagnostic;
    }

    private void handle(HttpExchange exchange, String path, String method, boolean timestampRequired,
                        boolean idempotencyRequired, ExchangeAction action) throws IOException {
        try (WebApiSupport.RequestLog request = WebApiSupport.beginRequest(log, exchange,
            descriptor.applicationId(), descriptor.instanceId())) {
            handleRequest(exchange, path, method, timestampRequired, idempotencyRequired, action, request.requestId());
        }
    }

    private void handleRequest(HttpExchange exchange, String path, String method, boolean timestampRequired,
                               boolean idempotencyRequired, ExchangeAction action, String requestId)
        throws IOException {
        try {
            if (!path.equals(exchange.getRequestURI().getPath())) {
                sendError(exchange, 404, "NOT_FOUND", "resource not found", requestId, null);
                return;
            }
            if (!method.equals(exchange.getRequestMethod())) {
                sendError(exchange, 405, "METHOD_NOT_ALLOWED", "method not allowed", requestId, null);
                return;
            }
            WebApiSupport.authenticate(exchange, authenticationToken);
            if (timestampRequired) {
                timestampGuard.validateTimestamp(exchange);
                if (idempotencyRequired
                    && exchange.getRequestHeaders().getFirst("X-Idempotency-Key") == null) {
                    throw new UnauthorizedException("invalid idempotency key");
                }
            }
            action.handle(exchange);
        } catch (PayloadTooLargeException e) {
            sendError(exchange, 413, "PAYLOAD_TOO_LARGE", e.getMessage(), requestId, null);
        } catch (UnauthorizedException e) {
            sendError(exchange, 401, "UNAUTHORIZED", e.getMessage(), requestId, null);
        } catch (IdempotencyKeyConflictException e) {
            sendError(exchange, 409, "IDEMPOTENCY_KEY_CONFLICT", e.getMessage(), requestId, null);
        } catch (ConfigVersionConflictException e) {
            exchange.getResponseHeaders().set("ETag", quoteEtag(e.currentVersion()));
            sendError(exchange, 409, "CONFIG_VERSION_CONFLICT", e.getMessage(), requestId, null);
        } catch (ConfigValidationException e) {
            sendError(exchange, 400, "CONFIG_VALIDATION_FAILED", e.getMessage(), requestId, e.errors());
        } catch (ConfigRevisionNotFoundException e) {
            sendError(exchange, 404, "CONFIG_REVISION_NOT_FOUND", e.getMessage(), requestId, null);
        } catch (LogFileNotFoundException e) {
            sendError(exchange, 404, "LOG_FILE_NOT_FOUND", e.getMessage(), requestId, null);
        } catch (LogStreamConflictException e) {
            sendError(exchange, 409, "LOG_STREAM_CONFLICT", e.getMessage(), requestId, null);
        } catch (ConfigCommitUncertainException e) {
            log.error("event={} requestId={} code=CONFIG_COMMIT_UNCERTAIN candidateVersion={} type={}",
                LogEvents.HTTP_REQUEST_FAILED, requestId, e.candidateVersion(), e.getClass().getSimpleName(),
                sanitizedDiagnostic(e));
            sendError(exchange, 500, "CONFIG_COMMIT_UNCERTAIN", e.getMessage(), requestId, null);
        } catch (IllegalArgumentException e) {
            sendError(exchange, 400, "INVALID_REQUEST", e.getMessage(), requestId, null);
        } catch (ConfigStoreException e) {
            log.error("event={} requestId={} code=CONFIG_STORE_ERROR type={}", LogEvents.HTTP_REQUEST_FAILED,
                requestId, e.getClass().getSimpleName(), sanitizedDiagnostic(e));
            sendError(exchange, 500, "CONFIG_STORE_ERROR", "config operation failed", requestId, null);
        } catch (LogFileException e) {
            log.error("event={} requestId={} code=LOG_FILE_ERROR type={}", LogEvents.HTTP_REQUEST_FAILED,
                requestId, e.getClass().getSimpleName(), e);
            sendError(exchange, 500, "LOG_FILE_ERROR", "log operation failed", requestId, null);
        } catch (IOException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("event={} requestId={} code=INTERNAL_ERROR type={}", LogEvents.HTTP_REQUEST_FAILED,
                requestId, e.getClass().getSimpleName(), e);
            sendError(exchange, 500, "INTERNAL_ERROR", "internal server error", requestId, null);
        }
    }

    private void executeIdempotently(HttpExchange exchange, String fingerprint,
                                     Supplier<ConfigSnapshot> operation, String operationName) throws IOException {
        IdempotencyCache.Permit permit = idempotencyCache.acquire(exchange, fingerprint);
        if (!permit.owner()) {
            WebApiSupport.sendCached(exchange, permit.awaitResponse());
            return;
        }
        CachedResponse response;
        ConfigSnapshot snapshot;
        try {
            snapshot = operation.get();
            healthService.updateStoredConfigVersion(snapshot.version());
            response = WebApiSupport.cachedResponse(200, mutationResponse(snapshot), quoteEtag(snapshot.version()));
        } catch (RuntimeException | Error e) {
            permit.fail(e);
            throw e;
        }
        String event = "saved".equals(operationName) ? LogEvents.CONFIG_SAVED : LogEvents.CONFIG_ROLLED_BACK;
        AuditLog.info(event, "applicationId={} version={}", descriptor.applicationId(), snapshot.version());
        permit.complete(response);
        WebApiSupport.sendCached(exchange, response);
    }

    private static JSONObject readObject(HttpExchange exchange) throws IOException {
        try (InputStream input = exchange.getRequestBody()) {
            JSONObject request = JSON.parseObject(WebApiSupport.readRequestBody(input));
            if (request == null) {
                throw new IllegalArgumentException("JSON object body is required");
            }
            return request;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("request body is not valid JSON", e);
        }
    }

    private static JSONObject extractAppConfig(JSONObject request) {
        Object nested = request.get("appConfig");
        if (nested == null) {
            return request;
        }
        if (!(nested instanceof JSONObject config)) {
            throw new IllegalArgumentException("appConfig must be a JSON object");
        }
        return config;
    }

    private static JSONObject mutationResponse(ConfigSnapshot snapshot) {
        JSONObject response = new JSONObject();
        response.put("version", snapshot.version());
        response.put("sha256", snapshot.sha256());
        response.put("updatedAt", snapshot.updatedAt());
        response.put("restartRequired", true);
        return response;
    }

    private static String ifMatch(HttpExchange exchange) {
        String value = exchange.getRequestHeaders().getFirst("If-Match");
        if (value == null) {
            return null;
        }
        String normalized = value.trim();
        if (normalized.startsWith("W/")) {
            normalized = normalized.substring(2).trim();
        }
        if (normalized.length() >= 2 && normalized.startsWith("\"") && normalized.endsWith("\"")) {
            return normalized.substring(1, normalized.length() - 1);
        }
        return normalized;
    }

    private static String quoteEtag(String version) {
        return "\"" + version + "\"";
    }

    private static int parseLimit(String query) {
        if (query == null || query.isBlank()) {
            return 20;
        }
        for (String pair : query.split("&")) {
            String[] parts = pair.split("=", 2);
            if (parts.length == 2 && "limit".equals(parts[0])) {
                try {
                    return Integer.parseInt(parts[1]);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("limit must be an integer", e);
                }
            }
        }
        return 20;
    }

    private static int parseTailLines(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("lines must be an integer", e);
        }
    }

    private static String requiredQueryParameter(HttpExchange exchange, String name) {
        String value = queryParameter(exchange, name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " query parameter is required");
        }
        return value;
    }

    private static String queryParameter(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isBlank()) {
            return null;
        }
        for (String pair : query.split("&")) {
            String[] parts = pair.split("=", 2);
            String key = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
            if (name.equals(key)) {
                return parts.length == 1 ? "" : URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static LogFileService defaultLogFileService(ConfigStore configStore) {
        Path instanceDirectory = configStore.configPath().getParent().getParent();
        return new LogFileService(instanceDirectory.resolve("log"));
    }

    private static void sendError(HttpExchange exchange, int status, String code, String message,
                                  String requestId, List<?> details) throws IOException {
        JSONObject error = new JSONObject();
        error.put("code", code);
        error.put("message", message == null ? code : message);
        error.put("requestId", requestId);
        if (details != null) {
            error.put("errors", details);
        }
        WebApiSupport.sendJson(exchange, status, error);
    }

    @FunctionalInterface
    private interface ExchangeAction {

        void handle(HttpExchange exchange) throws IOException;
    }

    private static final class LogStreamConflictException extends RuntimeException {

        private LogStreamConflictException(String message) {
            super(message);
        }
    }

    private static final class PendingLine {

        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private boolean truncated;

        private void append(byte value) {
            if (bytes.size() < MAX_STREAM_LINE_BYTES) {
                bytes.write(value);
            } else {
                truncated = true;
            }
        }

        private String value() {
            String line = bytes.toString(StandardCharsets.UTF_8).replace("\u0000", "");
            return truncated ? line + " [truncated]" : line;
        }

        private void reset() {
            bytes.reset();
            truncated = false;
        }
    }
}
