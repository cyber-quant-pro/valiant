package com.cyberquant.valiant;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.management.ConfigStore.ConfigStoreException;
import com.cyberquant.valiant.web.WebApiServerConfig;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;

public class AppManagementLifecycleTest {

    private static final String TOKEN = "app-management-token-0123456789abcdef";

    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    private final HttpClient client = HttpClient.newHttpClient();
    private String oldUserHome;
    private String oldPort;
    private String oldToken;
    private String oldApplicationId;
    private String oldInstanceId;
    private App app;

    @Before
    public void setProperties() throws Exception {
        oldUserHome = System.getProperty("user.home");
        oldPort = System.getProperty("valiant.management.port");
        oldToken = System.getProperty("valiant.management.token");
        oldApplicationId = System.getProperty("valiant.application.id");
        oldInstanceId = System.getProperty("valiant.instance.id");
        System.setProperty("user.home", temporaryFolder.newFolder("home").getAbsolutePath());
        System.setProperty("valiant.management.port", "0");
        System.setProperty("valiant.management.token", TOKEN);
    }

    @After
    public void restoreProperties() {
        if (app != null) {
            app.stop();
        }
        restore("user.home", oldUserHome);
        restore("valiant.management.port", oldPort);
        restore("valiant.management.token", oldToken);
        restore("valiant.application.id", oldApplicationId);
        restore("valiant.instance.id", oldInstanceId);
    }

    @Test
    public void configuredApplicationAndInstanceIdentityIsUsedForHealthAndConfigIsolation() throws Exception {
        System.setProperty("valiant.application.id", "sar");
        System.setProperty("valiant.instance.id", "sar-live");
        app = App.useConfig("legacy-bootstrap-name", template(lifecycleConfig()));

        assertEquals("sar", app.runtimeHealth().applicationId());
        assertEquals("sar-live", app.runtimeHealth().instanceId());
        assertTrue(Files.exists(Path.of(System.getProperty("user.home"), ".valiant", "instance", "sar-live",
            "config", "appConfig.json")));
    }

    @Test
    public void missingTemplateAndExternalConfigFailFast() {
        assertThrows(ConfigStoreException.class, () -> App.useConfig("missing-config-app", (URL) null));
    }

    @Test
    public void managementServerSurvivesTradingSessionDestroyAndStopsWithProcess() throws Exception {
        app = App.useConfig("lifecycle-app", template(lifecycleConfig()));
        useRandomManagementPort();
        app.start();
        app.init();
        int managementPort = app.managementPort();
        assertTrue(managementPort > 0);

        URI healthUri = URI.create("http://127.0.0.1:" + managementPort + "/management/health");
        assertEquals(200, get(healthUri).statusCode());

        app.destroy();
        JSONObject afterDestroy = JSON.parseObject(get(healthUri).body());
        assertEquals("DORMANT", afterDestroy.getString("lifecycleStatus"));

        app.stop();
        app = null;
        assertThrows(IOException.class, () -> get(healthUri));
    }

    @Test
    public void invalidExternalConfigKeepsManagementHealthAvailable() throws Exception {
        Path external = Path.of(System.getProperty("user.home"), ".valiant", "instance", "broken-app", "config",
            "appConfig.json");
        Files.createDirectories(external.getParent());
        Files.writeString(external, "{broken");
        app = App.useConfig("broken-app", template(lifecycleConfig()));
        useRandomManagementPort();

        app.start();
        URI healthUri = URI.create("http://127.0.0.1:" + app.managementPort() + "/management/health");
        JSONObject health = JSON.parseObject(get(healthUri).body());
        assertEquals("ERROR", health.getString("strategyStatus"));
        assertEquals("ERROR", health.getString("lifecycleStatus"));
        assertNotNull(health.getString("reason"));
    }

    @Test
    public void explicitManagementPortRequiresStrongToken() throws Exception {
        System.setProperty("valiant.management.token", "short");
        app = App.useConfig("token-app", template(lifecycleConfig()));
        useRandomManagementPort();

        assertThrows(IllegalStateException.class, app::start);
    }

    @Test
    public void managementValidationRejectsShortTradingWebTokenBeforePersistingConfig() throws Exception {
        app = App.useConfig("config-validation-app", template(lifecycleConfig()));
        useRandomManagementPort();
        app.start();

        URI validateUri = URI.create("http://127.0.0.1:" + app.managementPort() + "/management/config/validate");
        HttpRequest request = HttpRequest.newBuilder(validateUri)
            .header("Authorization", "Bearer " + TOKEN)
            .header("Content-Type", "application/json")
            .header("X-Request-Timestamp", String.valueOf(System.currentTimeMillis()))
            .POST(HttpRequest.BodyPublishers.ofString("{\"appConfig\":{\"enableWebServer\":true,\"webAuthToken\":\"short\"}}"))
            .build();
        JSONObject validation = JSON.parseObject(client.send(request, HttpResponse.BodyHandlers.ofString()).body());

        assertEquals(false, validation.getBooleanValue("valid"));
        assertEquals("WEB_AUTH_TOKEN_TOO_SHORT", validation.getJSONArray("errors").getJSONObject(0).getString("code"));
    }

    @Test
    public void strategyInitializationFailureRemainsVisibleThroughManagementHealth() throws Exception {
        app = App.useConfig("failed-strategy-app", template(lifecycleConfig()));
        useRandomManagementPort();
        app.addStrategy(new Strategy() {
            @Override
            public void init() {
                throw new IllegalStateException("expected strategy initialization failure");
            }
        });

        app.start();
        if (app.runtimeHealth().strategyStatus()
            != com.cyberquant.valiant.management.RuntimeHealthSnapshot.StrategyStatus.ERROR) {
            assertThrows(RuntimeException.class, app::init);
        }
        URI healthUri = URI.create("http://127.0.0.1:" + app.managementPort() + "/management/health");
        JSONObject health = JSON.parseObject(get(healthUri).body());
        assertEquals("ERROR", health.getString("strategyStatus"));
        assertEquals("ERROR", health.getString("lifecycleStatus"));
    }

    private HttpResponse<String> get(URI uri) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(uri)
            .header("Authorization", "Bearer " + TOKEN)
            .GET()
            .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private java.net.URL template(String content) throws Exception {
        Path file = temporaryFolder.newFile().toPath();
        Files.writeString(file, content);
        return file.toUri().toURL();
    }

    private void useRandomManagementPort() {
        app.useManagementServerConfigForTesting(WebApiServerConfig.fixed(0, 2, 20, "app-management-lifecycle-test"));
    }

    private static String lifecycleConfig() {
        return "{\"pattern\":\"real\",\"connectInfo\":{},\"useMd\":false,\"useTd\":false,"
            + "\"enableWebServer\":false}";
    }

    private static void restore(String property, String value) {
        if (value == null) {
            System.clearProperty(property);
        } else {
            System.setProperty(property, value);
        }
    }
}
