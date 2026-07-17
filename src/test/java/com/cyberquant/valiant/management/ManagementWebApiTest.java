package com.cyberquant.valiant.management;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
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
import java.nio.file.Files;
import java.nio.file.Path;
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
        ApplicationDescriptor descriptor = new ApplicationDescriptor("sar", "instance-1", "1.0.0", "1.2.36",
            1, "1", List.of("config.read", "config.write", "config.rollback", "health"));
        healthService = new RuntimeHealthService(descriptor, initial.version(), initial.version(),
            StrategyStatus.READY, "healthy");
        ManagementWebApi api = new ManagementWebApi(descriptor, configStore, ConfigSchemaProvider.objectSchema(),
            healthService, TOKEN);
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
        appender.start();
        logger.addAppender(appender);
        String configSecret = "config-secret-must-not-be-logged";
        try {
            String body = "{\"appConfig\":{\"password\":\"" + configSecret + "\"}}";
            HttpResponse<String> response = put("/management/config", body, configStore.currentVersion(),
                "sensitive-log-key-0001");
            assertEquals(200, response.statusCode());

            String messages = appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .reduce("", (left, right) -> left + right);
            assertFalse(messages.contains(configSecret));
            assertFalse(messages.contains(TOKEN));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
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

    private HttpResponse<String> put(String path, String body, String ifMatch, String key) throws Exception {
        HttpRequest.Builder builder = writeHeaders(authorized(HttpRequest.newBuilder(baseUri.resolve(path))),
            ifMatch, key).PUT(HttpRequest.BodyPublishers.ofString(body));
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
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
