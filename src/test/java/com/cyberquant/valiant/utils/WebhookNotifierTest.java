package com.cyberquant.valiant.utils;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class WebhookNotifierTest {

    @Test
    public void wecomNotificationIsAsynchronousAndUsesMarkdownPayload() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        CountDownLatch delivered = new CountDownLatch(1);
        HttpServer server = server(exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            Thread.sleep(500);
            respond(exchange, 200, "{\"errcode\":0,\"errmsg\":\"ok\"}");
            delivered.countDown();
        });
        WebhookNotifier notifier = notifier(server, 1, Set.of("trade"));
        try {
            long started = System.nanoTime();
            assertTrue(notifier.notify("trade", "成交回报", "info", "合约：au2608.SHFE；数量：1"));
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

            assertTrue("caller must only enqueue", elapsedMillis < 100);
            assertTrue(delivered.await(2, TimeUnit.SECONDS));
            JSONObject payload = JSON.parseObject(body.get());
            assertEquals("markdown", payload.getString("msgtype"));
            assertTrue(payload.getJSONObject("markdown").getString("content").contains("成交回报"));
        } finally {
            notifier.close();
            server.stop(0);
        }
    }

    @Test
    public void retryableResponseIsRetriedOutsideTheCallerThread() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        CountDownLatch delivered = new CountDownLatch(1);
        HttpServer server = server(exchange -> {
            if (requests.incrementAndGet() == 1) {
                respond(exchange, 503, "temporarily unavailable");
                return;
            }
            respond(exchange, 200, "{\"errcode\":0,\"errmsg\":\"ok\"}");
            delivered.countDown();
        });
        WebhookNotifier notifier = notifier(server, 2, Set.of("runtime_error"));
        try {
            assertTrue(notifier.notify("runtime_error", "策略运行异常", "warning", "测试异常"));
            assertTrue(delivered.await(2, TimeUnit.SECONDS));
            assertEquals(2, requests.get());
        } finally {
            notifier.close();
            server.stop(0);
        }
    }

    @Test
    public void disabledOrFilteredWebhookDoesNotEnqueue() {
        WebhookNotifier.Configuration disabled = WebhookNotifier.Configuration.disabled();
        WebhookNotifier notifier = new WebhookNotifier("test", disabled, null);
        try {
            assertFalse(notifier.notify("trade", "成交回报", "info", "ignored"));
            assertEquals(0, notifier.queueDepth());
        } finally {
            notifier.close();
        }
    }

    @Test
    public void enabledWebhookRequiresAnHttpsUrlAndKnownProvider() {
        JSONObject appConfig = new JSONObject();
        JSONObject webhook = new JSONObject();
        webhook.put("enabled", true);
        webhook.put("provider", "wecom");
        webhook.put("url", "http://127.0.0.1/webhook");
        appConfig.put("webhook", webhook);

        assertEquals("WEBHOOK_URL_INVALID", WebhookNotifier.validateConfiguration(appConfig).getFirst().code());

        webhook.put("url", "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=test");
        assertTrue(WebhookNotifier.validateConfiguration(appConfig).isEmpty());
    }

    private static WebhookNotifier notifier(HttpServer server, int maxAttempts, Set<String> events) {
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/webhook";
        WebhookNotifier.Configuration configuration = new WebhookNotifier.Configuration(true,
            WebhookNotifier.Provider.WECOM, url, events, 5, maxAttempts, 1, 5, 10);
        return new WebhookNotifier("market-structure-hybrid-v5", configuration, null);
    }

    private static HttpServer server(ExchangeHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/webhook", exchange -> {
            try {
                handler.handle(exchange);
            } catch (Exception error) {
                exchange.close();
                throw new IOException("test webhook handler failed", error);
            }
        });
        server.start();
        return server;
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @FunctionalInterface
    private interface ExchangeHandler {
        void handle(HttpExchange exchange) throws Exception;
    }
}
