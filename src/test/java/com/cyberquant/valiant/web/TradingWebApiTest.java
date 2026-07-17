package com.cyberquant.valiant.web;

import static org.junit.Assert.assertEquals;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.TestAction;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

public class TradingWebApiTest {

    private static final String TOKEN = "0123456789abcdef0123456789abcdef";

    private final HttpClient client = HttpClient.newHttpClient();
    private WebApiServer server;
    private URI actionUri;

    @Before
    public void startServer() throws Exception {
        JSONObject config = new JSONObject();
        config.put("pattern", "web-test");
        config.put("webAuthToken", TOKEN);
        App app = App.useConfig("web-test", config);
        java.lang.reflect.Field actionField = App.class.getDeclaredField("action");
        actionField.setAccessible(true);
        actionField.set(app, TestAction.instance());
        server = new WebApiServer(new TradingWebApi(app, TOKEN),
            WebApiServerConfig.fixed(0, 1, 10, "trading-web-test"));
        server.init();
        actionUri = URI.create("http://127.0.0.1:" + server.port() + "/action");
    }

    @After
    public void stopServer() {
        if (server != null) {
            server.destroy();
        }
    }

    @Test
    public void methodAndAuthenticationAreEnforced() throws Exception {
        HttpResponse<String> methodResponse = client.send(HttpRequest.newBuilder(actionUri).GET().build(),
            HttpResponse.BodyHandlers.ofString());
        assertEquals(405, methodResponse.statusCode());

        HttpRequest unauthorized = HttpRequest.newBuilder(actionUri)
            .POST(HttpRequest.BodyPublishers.ofString("{\"method\":\"queryAccount\"}"))
            .build();
        assertEquals(401, client.send(unauthorized, HttpResponse.BodyHandlers.ofString()).statusCode());
    }

    @Test
    public void unknownActionAndStaleTimestampAreRejected() throws Exception {
        HttpResponse<String> unknown = send("{\"method\":\"dropEverything\"}", System.currentTimeMillis(), null);
        assertEquals(404, unknown.statusCode());

        HttpResponse<String> stale = send("{\"method\":\"queryAccount\"}", 1L, null);
        assertEquals(401, stale.statusCode());
    }

    @Test
    public void duplicateWriteReturnsCachedSuccessfulResponse() throws Exception {
        String body = "{\"method\":\"cancelAll\"}";
        String key = "duplicate-key-0001";
        HttpResponse<String> first = send(body, System.currentTimeMillis(), key);
        assertEquals(200, first.statusCode());

        HttpResponse<String> second = send(body, System.currentTimeMillis(), key);
        assertEquals(200, second.statusCode());
        assertEquals(first.body(), second.body());
    }

    @Test
    public void requestBodyLimitIsEnforced() throws Exception {
        String body = "x".repeat(WebApiSupport.MAX_REQUEST_BODY_BYTES + 1);
        assertEquals(413, send(body, System.currentTimeMillis(), null).statusCode());
    }

    private HttpResponse<String> send(String body, long timestamp, String idempotencyKey) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(actionUri)
            .header("Authorization", "Bearer " + TOKEN)
            .header("X-Request-Timestamp", Long.toString(timestamp))
            .POST(HttpRequest.BodyPublishers.ofString(body));
        if (idempotencyKey != null) {
            builder.header("X-Idempotency-Key", idempotencyKey);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
