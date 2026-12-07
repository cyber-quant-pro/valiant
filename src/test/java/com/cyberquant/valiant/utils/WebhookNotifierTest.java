package com.cyberquant.valiant.utils;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.Test;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;

public class WebhookNotifierTest {

    private static final String WEBHOOK_URL = "https://webhook.invalid/webhook";
    private static final String ACCEPTED = "{\"errcode\":0,\"errmsg\":\"ok\"}";

    @Test
    public void wecomNotificationIsAsynchronousAndUsesMarkdownPayload() throws Exception {
        AtomicReference<Request> captured = new AtomicReference<>();
        CountDownLatch requestReceived = new CountDownLatch(1);
        CountDownLatch allowResponse = new CountDownLatch(1);
        WebhookNotifier notifier = notifier(1, Set.of("trade"), chain -> {
            captured.set(chain.request());
            requestReceived.countDown();
            awaitResponsePermission(allowResponse);
            return response(chain.request(), 200, ACCEPTED);
        });
        try {
            String content = "合约：au2608.SHFE；数量：1";
            CompletableFuture<Boolean> submission = CompletableFuture.supplyAsync(
                () -> notifier.notify("trade", "成交回报", "info", content));

            assertTrue(requestReceived.await(3, TimeUnit.SECONDS));
            assertTrue("caller must return while the response is pending", submission.get(3, TimeUnit.SECONDS));
            Request request = captured.get();
            assertEquals("POST", request.method());
            assertEquals(WEBHOOK_URL, request.url().toString());
            assertEquals(MediaType.get("application/json; charset=utf-8"), request.body().contentType());
            Buffer bytes = new Buffer();
            request.body().writeTo(bytes);
            JSONObject payload = JSON.parseObject(bytes.readUtf8());
            assertEquals("markdown", payload.getString("msgtype"));
            String markdown = payload.getJSONObject("markdown").getString("content");
            assertTrue(markdown.contains("成交回报"));
            assertTrue(markdown.contains(content));
        } finally {
            allowResponse.countDown();
            notifier.close();
        }
    }

    @Test
    public void retryableResponseIsRetriedOutsideTheCallerThread() throws Exception {
        List<Thread> attempts = new CopyOnWriteArrayList<>();
        CountDownLatch retried = new CountDownLatch(1);
        try (WebhookNotifier notifier = notifier(2, Set.of("runtime_error"), chain -> {
            attempts.add(Thread.currentThread());
            if (attempts.size() == 1) {
                return response(chain.request(), 503, "temporarily unavailable");
            }
            retried.countDown();
            return response(chain.request(), 200, ACCEPTED);
        })) {
            assertTrue(notifier.notify("runtime_error", "策略运行异常", "warning", "测试异常"));
            assertTrue(retried.await(3, TimeUnit.SECONDS));
        }
        assertEquals(2, attempts.size());
        for (Thread attempt : attempts) {
            assertNotSame(Thread.currentThread(), attempt);
        }
    }

    @Test
    public void fullQueueRejectsImmediatelyAndClosedNotifierRejectsNewEvents() throws Exception {
        CountDownLatch requestReceived = new CountDownLatch(1);
        CountDownLatch allowResponse = new CountDownLatch(1);
        AtomicInteger deliveries = new AtomicInteger();
        WebhookNotifier notifier = notifier(1, Set.of("trade"), chain -> {
            deliveries.incrementAndGet();
            requestReceived.countDown();
            awaitResponsePermission(allowResponse);
            return response(chain.request(), 200, ACCEPTED);
        });
        try {
            assertTrue(notifier.notify("trade", "first", "info", "in flight"));
            assertTrue(requestReceived.await(3, TimeUnit.SECONDS));
            assertTrue(notifier.notify("trade", "second", "info", "queued"));
            assertEquals(1, notifier.queueDepth());
            CompletableFuture<Boolean> third = CompletableFuture.supplyAsync(
                () -> notifier.notify("trade", "third", "info", "queue full"));
            assertFalse("rejection must return while the worker is blocked", third.get(3, TimeUnit.SECONDS));
        } finally {
            allowResponse.countDown();
            notifier.close();
        }
        assertFalse(notifier.notify("trade", "fourth", "info", "closed"));
        assertEquals(0, notifier.queueDepth());
        assertEquals(2, deliveries.get());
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

    private static WebhookNotifier notifier(int maxAttempts, Set<String> events, Interceptor transport) {
        WebhookNotifier.Configuration configuration = new WebhookNotifier.Configuration(true,
            WebhookNotifier.Provider.WECOM, WEBHOOK_URL, events, 5, maxAttempts, 1, 5, 1);
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(transport).build();
        return new WebhookNotifier("market-structure-hybrid-v5", configuration, client);
    }

    private static Response response(Request request, int status, String body) {
        return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(status).message("test response")
            .body(ResponseBody.create(body, MediaType.get("application/json"))).build();
    }

    private static void awaitResponsePermission(CountDownLatch allowResponse) throws IOException {
        try {
            if (!allowResponse.await(10, TimeUnit.SECONDS)) {
                throw new IOException("test did not release the pending response");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(interrupted);
        }
    }
}
