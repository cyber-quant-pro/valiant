package com.cyberquant.valiant.management;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import ch.qos.logback.core.read.ListAppender;
import com.cyberquant.valiant.logging.AuditLog;
import com.cyberquant.valiant.logging.LogEvents;
import com.cyberquant.valiant.management.RuntimeHealthSnapshot.StrategyStatus;
import com.cyberquant.valiant.web.WebApiServer;
import com.cyberquant.valiant.web.WebApiServerConfig;
import com.cyberquant.valiant.web.WebApiSupport;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class ManagementWebApiTest {

    private static final String TOKEN = "management-token-0123456789abcdef";

    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    private final HttpClient client = HttpClient.newHttpClient();
    private ConfigStore configStore;
    private Path logDirectory;
    private RuntimeHealthService healthService;
    private WebApiServer server;
    private URI baseUri;

    @Before
    public void startServer() throws Exception {
        Path root = temporaryFolder.newFolder("valiant").toPath();
        Path template = temporaryFolder.newFile("appConfig.json").toPath();
        Files.writeString(template, "{\"value\":1}");
        configStore = new ConfigStore(root, "sar", ConfigValidator.acceptingAll());
        ConfigSnapshot initial = configStore.initializeIfMissing(template.toUri().toURL());
        logDirectory = configStore.configPath().getParent().getParent().resolve("log");
        Files.createDirectories(logDirectory);
        Files.writeString(logDirectory.resolve("application.log"), "first\nsecond\n");
        ApplicationDescriptor descriptor = new ApplicationDescriptor("sar", "instance-1", "1.0.0", "1.2.36",
            1, "1", List.of("config.read", "config.write", "config.rollback", "health"));
        healthService = new RuntimeHealthService(descriptor, initial.version(), initial.version(),
            StrategyStatus.READY, "healthy");
        ManagementWebApi api = new ManagementWebApi(descriptor, configStore, ConfigSchemaProvider.objectSchema(),
            healthService, TOKEN, () -> {
            }, new LogFileService(logDirectory), TimeUnit.MINUTES.toMillis(30), 100);
        server = new WebApiServer(api, WebApiServerConfig.fixed(0, 2, 20, "management-web-test"));
        server.init();
        baseUri = URI.create("http://127.0.0.1:" + server.port());
    }

    @After
    public void stopServer() {
        if (server != null) {
            server.destroy();
        }
    }

    @Test
    public void allReadAndValidationRoutesReturnProtocolData() throws Exception {
        JSONObject metadata = json(get("/management/metadata"));
        assertEquals("sar", metadata.getString("applicationId"));
        assertEquals(1, metadata.getIntValue("protocolVersion"));

        JSONObject health = json(get("/management/health"));
        assertEquals("READY", health.getString("strategyStatus"));
        assertNotNull(health.getString("configVersion"));

        JSONObject schema = json(get("/management/config/schema"));
        assertEquals("object", schema.getJSONObject("schema").getString("type"));

        HttpResponse<String> configResponse = get("/management/config");
        JSONObject config = json(configResponse);
        assertEquals(1, config.getJSONObject("appConfig").getIntValue("value"));
        assertTrue(configResponse.headers().firstValue("ETag").orElseThrow().startsWith("\""));

        JSONObject validation = json(post("/management/config/validate", "{\"appConfig\":{\"value\":2}}", null, null));
        assertTrue(validation.getBooleanValue("valid"));

        JSONObject revisions = json(get("/management/config/revisions?limit=10"));
        assertFalse(revisions.getJSONArray("revisions").isEmpty());
    }

    @Test
    public void logRoutesListTailDownloadAndRejectTraversal() throws Exception {
        JSONObject files = json(get("/management/logs/files"));
        assertEquals("application.log", files.getJSONArray("files").getJSONObject(0).getString("name"));

        JSONObject tail = json(get("/management/logs/tail?file=application.log&lines=1"));
        assertEquals("second", tail.getJSONArray("lines").getString(0));

        HttpResponse<String> download = get("/management/logs/download?file=application.log");
        assertEquals(200, download.statusCode());
        assertTrue(download.body().contains("first"));

        HttpResponse<String> traversal = get("/management/logs/tail?file=..%2Fapplication.log");
        assertEquals(400, traversal.statusCode());
        assertEquals("INVALID_REQUEST", json(traversal).getString("code"));
    }

    @Test
    public void logStreamFollowsAppendAndFileRolloverAndReleasesAfterDisconnect() throws Exception {
        HttpResponse<InputStream> stream = openLogStream(baseUri);
        assertEquals(200, stream.statusCode());
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream.body()))) {
            assertEquals(": connected", readLine(reader));
            assertEquals("", readLine(reader));
            HttpResponse<InputStream> conflict = openLogStream(baseUri);
            assertEquals(409, conflict.statusCode());
            conflict.body().close();

            Files.writeString(logDirectory.resolve("application.log"), "third\n", StandardOpenOption.APPEND);
            assertEquals("data: third", readUntilData(reader));

            Files.move(logDirectory.resolve("application.log"), logDirectory.resolve("application.old.log"));
            Files.writeString(logDirectory.resolve("application.log"), "after-rollover\n");
            assertEquals("data: after-rollover", readUntilData(reader));
        }

        Files.writeString(logDirectory.resolve("application.log"), "release-client\n", StandardOpenOption.APPEND);
        awaitLogStreamRelease();
    }

    @Test
    public void logStreamWatchdogClosesConnectionAndReleasesSlot() throws Exception {
        ApplicationDescriptor descriptor = new ApplicationDescriptor("sar", "stream-timeout", "1.0.0", "1.2.36",
            1, "1", List.of("logs.stream"));
        RuntimeHealthService isolatedHealth = new RuntimeHealthService(descriptor, configStore.currentVersion(),
            configStore.currentVersion(), StrategyStatus.READY, "healthy");
        ManagementWebApi api = new ManagementWebApi(descriptor, configStore, ConfigSchemaProvider.objectSchema(),
            isolatedHealth, TOKEN, () -> {
            }, new LogFileService(logDirectory), 500);
        WebApiServer isolatedServer = new WebApiServer(api,
            WebApiServerConfig.fixed(0, 2, 10, "log-stream-timeout-test"));
        isolatedServer.init();
        URI isolatedBase = URI.create("http://127.0.0.1:" + isolatedServer.port());
        try {
            HttpResponse<InputStream> first = openLogStream(isolatedBase);
            assertEquals(200, first.statusCode());
            assertEquals(": connected", readLine(new BufferedReader(new InputStreamReader(first.body()))));
            Thread.sleep(1_000);

            HttpResponse<InputStream> second = openLogStream(isolatedBase);
            assertEquals(200, second.statusCode());
            first.body().close();
            second.body().close();
        } finally {
            isolatedServer.destroy();
        }
    }

    @Test
    public void accessLogContainsStableEventRequestIdStatusAndPath() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(ManagementWebApi.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            HttpRequest request = authorized(HttpRequest.newBuilder(baseUri.resolve("/management/health")))
                .header("X-Request-ID", "access-log-test")
                .GET()
                .build();
            assertEquals(200, client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());

            String messages = appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .reduce("", (left, right) -> left + right);
            assertTrue(messages.contains("event=" + LogEvents.HTTP_REQUEST_COMPLETED));
            assertTrue(messages.contains("requestId=access-log-test"));
            assertTrue(messages.contains("path=/management/health"));
            assertTrue(messages.contains("status=200"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    public void saveConflictDuplicateAndRollbackUseEtagContract() throws Exception {
        String initialVersion = configStore.currentVersion();
        HttpResponse<String> savedResponse = put("/management/config", "{\"appConfig\":{\"value\":2}}",
            initialVersion, "save-request-key-0001");
        assertEquals(200, savedResponse.statusCode());
        JSONObject saved = json(savedResponse);
        String savedVersion = saved.getString("version");
        assertTrue(saved.getBooleanValue("restartRequired"));
        assertEquals(savedVersion, healthService.snapshot().storedConfigVersion());

        HttpResponse<String> duplicate = put("/management/config", "{\"appConfig\":{\"value\":2}}",
            initialVersion, "save-request-key-0001");
        assertEquals(200, duplicate.statusCode());
        assertEquals(savedVersion, json(duplicate).getString("version"));

        HttpResponse<String> conflict = put("/management/config", "{\"appConfig\":{\"value\":3}}",
            initialVersion, "save-request-key-0002");
        assertEquals(409, conflict.statusCode());
        assertEquals("CONFIG_VERSION_CONFLICT", json(conflict).getString("code"));

        HttpResponse<String> rolledBack = post("/management/config/rollback",
            "{\"targetVersion\":\"" + initialVersion + "\"}", savedVersion, "rollback-key-0001");
        assertEquals(200, rolledBack.statusCode());
        assertEquals(1, configStore.read().config().getIntValue("value"));
    }

    @Test
    public void concurrentIdempotentSuccessWaitsForAuditWrite() throws Exception {
        Logger auditLogger = (Logger) LoggerFactory.getLogger(AuditLog.LOGGER_NAME);
        CountDownLatch auditEntered = new CountDownLatch(1);
        CountDownLatch releaseAudit = new CountDownLatch(1);
        AppenderBase<ILoggingEvent> blockingAppender = new AppenderBase<>() {
            @Override
            protected void append(ILoggingEvent event) {
                if (!event.getFormattedMessage().contains("event=" + LogEvents.CONFIG_SAVED)) {
                    return;
                }
                auditEntered.countDown();
                try {
                    releaseAudit.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        blockingAppender.start();
        auditLogger.addAppender(blockingAppender);
        try {
            String version = configStore.currentVersion();
            HttpRequest firstRequest = putRequest("{\"appConfig\":{\"value\":8}}", version,
                "concurrent-audit-key-0001");
            CompletableFuture<HttpResponse<String>> first = client.sendAsync(firstRequest,
                HttpResponse.BodyHandlers.ofString());
            assertTrue(auditEntered.await(2, TimeUnit.SECONDS));

            HttpRequest duplicateRequest = putRequest("{\"appConfig\":{\"value\":8}}", version,
                "concurrent-audit-key-0001");
            CompletableFuture<HttpResponse<String>> duplicate = client.sendAsync(duplicateRequest,
                HttpResponse.BodyHandlers.ofString());
            Thread.sleep(250);
            assertFalse(duplicate.isDone());

            releaseAudit.countDown();
            assertEquals(200, first.get(2, TimeUnit.SECONDS).statusCode());
            assertEquals(200, duplicate.get(2, TimeUnit.SECONDS).statusCode());
        } finally {
            releaseAudit.countDown();
            auditLogger.detachAppender(blockingAppender);
            blockingAppender.stop();
        }
    }

    @Test
    public void authenticationErrorsAndInvalidPathsUseSafeErrorShape() throws Exception {
        HttpRequest unauthorized = HttpRequest.newBuilder(baseUri.resolve("/management/health")).GET().build();
        HttpResponse<String> response = client.send(unauthorized, HttpResponse.BodyHandlers.ofString());
        assertEquals(401, response.statusCode());
        JSONObject error = json(response);
        assertEquals("UNAUTHORIZED", error.getString("code"));
        assertNotNull(error.getString("requestId"));
        assertFalse(response.body().contains(TOKEN));

        HttpResponse<String> oldVersionPath = get("/management/v1/health");
        assertEquals(404, oldVersionPath.statusCode());
    }

    @Test
    public void invalidExternalJsonCanBeRepairedThroughPut() throws Exception {
        Files.writeString(configStore.configPath(), "{broken");
        String brokenVersion = configStore.currentVersion();
        assertEquals(500, get("/management/config").statusCode());

        HttpResponse<String> repaired = put("/management/config", "{\"appConfig\":{\"value\":9}}",
            brokenVersion, "repair-request-key-0001");
        assertEquals(200, repaired.statusCode());
        assertEquals(9, configStore.read().config().getIntValue("value"));
    }

    @Test
    public void blockedTradingExecutorDoesNotBlockManagementHealth() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        WebApiServer tradingServer = new WebApiServer(routes -> routes.add("/block", exchange -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
                WebApiSupport.sendJson(exchange, 200, JSONObject.of("completed", true));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                WebApiSupport.sendJson(exchange, 500, JSONObject.of("completed", false));
            }
        }), WebApiServerConfig.fixed(0, 1, 1, "blocked-trading-test"));
        tradingServer.init();
        try {
            URI blockedUri = URI.create("http://127.0.0.1:" + tradingServer.port() + "/block");
            CompletableFuture<HttpResponse<String>> blocked = client.sendAsync(
                HttpRequest.newBuilder(blockedUri).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertTrue(entered.await(2, TimeUnit.SECONDS));

            assertEquals(200, get("/management/health").statusCode());
            release.countDown();
            assertEquals(200, blocked.get(2, TimeUnit.SECONDS).statusCode());
        } finally {
            release.countDown();
            tradingServer.destroy();
        }
    }

    @Test
    public void managementLogsNeverContainConfigOrAuthenticationSecrets() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(ManagementWebApi.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        Logger auditLogger = (Logger) LoggerFactory.getLogger(AuditLog.LOGGER_NAME);
        ListAppender<ILoggingEvent> auditAppender = new ListAppender<>();
        appender.start();
        auditAppender.start();
        logger.addAppender(appender);
        auditLogger.addAppender(auditAppender);
        String configSecret = "config-secret-must-not-be-logged";
        try {
            String body = "{\"appConfig\":{\"password\":\"" + configSecret + "\"}}";
            HttpResponse<String> response = put("/management/config", body, configStore.currentVersion(),
                "sensitive-log-key-0001");
            assertEquals(200, response.statusCode());

            Files.writeString(configStore.configPath(), "{" + configSecret);
            assertEquals(500, get("/management/config").statusCode());
            post("/management/config/validate", "{\"appConfig\":{\"password\":\"" + configSecret, null, null);

            String managementMessages = appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .reduce("", (left, right) -> left + right);
            String auditMessages = auditAppender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .reduce("", (left, right) -> left + right);
            assertFalse(managementMessages.contains(configSecret));
            assertFalse(managementMessages.contains(TOKEN));
            assertFalse(auditMessages.contains(configSecret));
            assertFalse(auditMessages.contains(TOKEN));
            assertTrue(appender.list.stream().anyMatch(event -> event.getThrowableProxy() != null));
        } finally {
            logger.detachAppender(appender);
            auditLogger.detachAppender(auditAppender);
            appender.stop();
            auditAppender.stop();
        }
    }

    @Test
    public void healthObservationFailuresReturn200AndRecoverAfterSourceRecovery() throws Exception {
        byte[] currentConfig = Files.readAllBytes(configStore.configPath());
        Files.delete(configStore.configPath());
        JSONObject missingConfigHealth = json(get("/management/health"));
        assertEquals("stored config is unavailable", missingConfigHealth.getString("reason"));

        Files.write(configStore.configPath(), currentConfig);
        JSONObject recoveredConfigHealth = json(get("/management/health"));
        assertEquals("healthy", recoveredConfigHealth.getString("reason"));

        AtomicBoolean failRuntimeRefresh = new AtomicBoolean(true);
        ApplicationDescriptor descriptor = new ApplicationDescriptor("sar", "runtime-failure", "1.0.0", "1.2.36",
            1, "1", List.of("health"));
        RuntimeHealthService isolatedHealth = new RuntimeHealthService(descriptor, configStore.currentVersion(),
            configStore.currentVersion(), StrategyStatus.READY, "healthy");
        ManagementWebApi api = new ManagementWebApi(descriptor, configStore, ConfigSchemaProvider.objectSchema(),
            isolatedHealth, TOKEN, () -> {
                if (failRuntimeRefresh.get()) {
                    throw new IllegalStateException("expected refresh failure");
                }
            });
        WebApiServer isolatedServer = new WebApiServer(api,
            WebApiServerConfig.fixed(0, 1, 10, "health-observation-test"));
        isolatedServer.init();
        try {
            URI uri = URI.create("http://127.0.0.1:" + isolatedServer.port() + "/management/health");
            HttpRequest request = authorized(HttpRequest.newBuilder(uri)).GET().build();
            JSONObject failed = json(client.send(request, HttpResponse.BodyHandlers.ofString()));
            assertEquals("runtime health refresh failed", failed.getString("reason"));

            failRuntimeRefresh.set(false);
            JSONObject recovered = json(client.send(request, HttpResponse.BodyHandlers.ofString()));
            assertEquals("healthy", recovered.getString("reason"));
        } finally {
            isolatedServer.destroy();
        }
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpRequest request = authorized(HttpRequest.newBuilder(baseUri.resolve(path))).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<InputStream> openLogStream(URI root) throws Exception {
        HttpRequest request = authorized(HttpRequest.newBuilder(
            root.resolve("/management/logs/stream?file=application.log"))).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofInputStream());
    }

    private void awaitLogStreamRelease() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            HttpResponse<InputStream> candidate = openLogStream(baseUri);
            if (candidate.statusCode() == 200) {
                candidate.body().close();
                return;
            }
            candidate.body().close();
            Thread.sleep(100);
        }
        throw new AssertionError("log stream slot was not released after client disconnect");
    }

    private static String readUntilData(BufferedReader reader) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            String line = readLine(reader);
            if (line != null && line.startsWith("data: ")) {
                return line;
            }
        }
        throw new AssertionError("SSE data was not received");
    }

    private static String readLine(BufferedReader reader) throws Exception {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return reader.readLine();
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }).get(5, TimeUnit.SECONDS);
    }

    private HttpResponse<String> put(String path, String body, String ifMatch, String key) throws Exception {
        return client.send(putRequest(path, body, ifMatch, key), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest putRequest(String body, String ifMatch, String key) {
        return putRequest("/management/config", body, ifMatch, key);
    }

    private HttpRequest putRequest(String path, String body, String ifMatch, String key) {
        return writeHeaders(authorized(HttpRequest.newBuilder(baseUri.resolve(path))), ifMatch, key)
            .PUT(HttpRequest.BodyPublishers.ofString(body))
            .build();
    }

    private HttpResponse<String> post(String path, String body, String ifMatch, String key) throws Exception {
        HttpRequest.Builder builder = authorized(HttpRequest.newBuilder(baseUri.resolve(path)))
            .header("X-Request-Timestamp", Long.toString(System.currentTimeMillis()));
        if (ifMatch != null) {
            builder.header("If-Match", "\"" + ifMatch + "\"");
        }
        if (key != null) {
            builder.header("X-Idempotency-Key", key);
        }
        return client.send(builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private static HttpRequest.Builder authorized(HttpRequest.Builder builder) {
        return builder.header("Authorization", "Bearer " + TOKEN);
    }

    private static HttpRequest.Builder writeHeaders(HttpRequest.Builder builder, String ifMatch, String key) {
        builder.header("X-Request-Timestamp", Long.toString(System.currentTimeMillis()));
        if (ifMatch != null) {
            builder.header("If-Match", "\"" + ifMatch + "\"");
        }
        if (key != null) {
            builder.header("X-Idempotency-Key", key);
        }
        return builder;
    }

    private static JSONObject json(HttpResponse<String> response) {
        return JSON.parseObject(response.body());
    }
}
