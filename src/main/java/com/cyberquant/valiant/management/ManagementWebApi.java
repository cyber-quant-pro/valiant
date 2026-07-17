package com.cyberquant.valiant.management;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.management.ConfigStore.ConfigCommitUncertainException;
import com.cyberquant.valiant.management.ConfigStore.ConfigRevisionNotFoundException;
import com.cyberquant.valiant.management.ConfigStore.ConfigStoreException;
import com.cyberquant.valiant.management.ConfigStore.ConfigValidationException;
import com.cyberquant.valiant.management.ConfigStore.ConfigVersionConflictException;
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

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.UUID;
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

    private final ApplicationDescriptor descriptor;
    private final ConfigStore configStore;
    private final ConfigSchemaProvider schemaProvider;
    private final RuntimeHealthService healthService;
    private final String authenticationToken;
    private final Runnable healthRefresher;
    private final ReplayGuard replayGuard = new ReplayGuard();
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
        this.descriptor = java.util.Objects.requireNonNull(descriptor, "descriptor");
        this.configStore = java.util.Objects.requireNonNull(configStore, "configStore");
        this.schemaProvider = schemaProvider == null ? ConfigSchemaProvider.objectSchema() : schemaProvider;
        this.healthService = java.util.Objects.requireNonNull(healthService, "healthService");
        if (authenticationToken == null || authenticationToken.length() < 32) {
            throw new IllegalArgumentException("management token must contain at least 32 characters");
        }
        this.authenticationToken = authenticationToken;
        this.healthRefresher = java.util.Objects.requireNonNull(healthRefresher, "healthRefresher");
    }

    @Override
    public void registerRoutes(RouteRegistry routes) {
        routes.add(METADATA_PATH, exchange -> handle(exchange, METADATA_PATH, "GET", false, false, this::metadata));
        routes.add(HEALTH_PATH, exchange -> handle(exchange, HEALTH_PATH, "GET", false, false, this::health));
        routes.add(SCHEMA_PATH, exchange -> handle(exchange, SCHEMA_PATH, "GET", false, false, this::schema));
        routes.add(VALIDATE_PATH, exchange -> handle(exchange, VALIDATE_PATH, "POST", true, false, this::validate));
        routes.add(REVISIONS_PATH, exchange -> handle(exchange, REVISIONS_PATH, "GET", false, false, this::revisions));
        routes.add(ROLLBACK_PATH, exchange -> handle(exchange, ROLLBACK_PATH, "POST", true, true, this::rollback));
        routes.add(CONFIG_PATH, exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                handle(exchange, CONFIG_PATH, "GET", false, false, this::readConfig);
            } else {
                handle(exchange, CONFIG_PATH, "PUT", true, true, this::saveConfig);
            }
        });
    }

    private void metadata(HttpExchange exchange) throws IOException {
        WebApiSupport.sendJson(exchange, 200, descriptor);
    }

    private void health(HttpExchange exchange) throws IOException {
        try {
            healthRefresher.run();
            healthService.clearRuntimeObservationFailure();
        } catch (RuntimeException e) {
            log.warn("Runtime health refresh failed: type={}", e.getClass().getSimpleName());
            healthService.reportRuntimeObservationFailure("runtime health refresh failed");
        }
        try {
            healthService.updateStoredConfigVersion(configStore.currentVersion());
            healthService.clearConfigObservationFailure();
        } catch (ConfigStoreException e) {
            log.warn("Unable to refresh stored config version for health: {}", e.getMessage());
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

    private void handle(HttpExchange exchange, String path, String method, boolean replayProtected,
                        boolean idempotencyRequired, ExchangeAction action) throws IOException {
        String requestId = requestId(exchange);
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
            if (replayProtected) {
                replayGuard.validateTimestamp(exchange);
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
        } catch (ConfigCommitUncertainException e) {
            sendError(exchange, 500, "CONFIG_COMMIT_UNCERTAIN", e.getMessage(), requestId, null);
        } catch (IllegalArgumentException e) {
            sendError(exchange, 400, "INVALID_REQUEST", e.getMessage(), requestId, null);
        } catch (ConfigStoreException e) {
            log.error("Management config operation failed: requestId={}, code=CONFIG_STORE_ERROR, type={}",
                requestId, e.getClass().getSimpleName());
            sendError(exchange, 500, "CONFIG_STORE_ERROR", "config operation failed", requestId, null);
        } catch (IOException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Management request failed: requestId={}, type={}", requestId, e.getClass().getSimpleName());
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
        permit.complete(response);
        WebApiSupport.sendCached(exchange, response);
        log.info("Management config {}: applicationId={}, version={}", operationName,
            descriptor.applicationId(), snapshot.version());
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

    private static String requestId(HttpExchange exchange) {
        String supplied = exchange.getRequestHeaders().getFirst("X-Request-ID");
        if (supplied != null && supplied.matches("[A-Za-z0-9._-]{1,128}")) {
            return supplied;
        }
        return UUID.randomUUID().toString();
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
}
