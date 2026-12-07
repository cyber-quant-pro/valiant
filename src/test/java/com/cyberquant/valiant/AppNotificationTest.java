package com.cyberquant.valiant;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.adapter.MdApi;
import com.cyberquant.valiant.adapter.TdApi;
import com.cyberquant.valiant.management.RuntimeHealthSnapshot.LifecycleStatus;
import com.cyberquant.valiant.utils.WebhookNotifier;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;

public class AppNotificationTest {

    @Test
    public void eachAppKeepsItsNotifierThroughDestroyAndClosesItOnStopWithoutManagementHttp() throws Exception {
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        App first = configuredApp("first");
        App second = configuredApp("second");
        List<String> destinations = new CopyOnWriteArrayList<>();
        try {
            WebhookNotifier firstNotifier = first.webhookNotifier();
            WebhookNotifier secondNotifier = second.webhookNotifier();
            assertNotSame(firstNotifier, secondNotifier);
            captureDeliveries(destinations, firstNotifier, secondNotifier);

            assertEquals(-1, first.managementPort());
            assertEquals(-1, second.managementPort());
            first.init();
            assertEquals(LifecycleStatus.ACTIVE, first.runtimeHealth().lifecycleStatus());
            first.destroy();
            assertEquals(LifecycleStatus.DORMANT, first.runtimeHealth().lifecycleStatus());
            assertTrue(firstNotifier.notify("custom", "after destroy", "info", "accepted"));

            first.stop();
            assertFalse(firstNotifier.notify("custom", "after stop", "info", "rejected"));
            assertTrue(secondNotifier.notify("custom", "after first app stopped", "info", "accepted"));
            second.stop();
            // init emits lifecycle_ready to the first App even though the second App is the global default.
            assertEquals(List.of("/first", "/first", "/second"), destinations);
        } finally {
            try {
                first.stop();
                second.stop();
            } finally {
                Thread.setDefaultUncaughtExceptionHandler(previous);
            }
        }
    }

    @Test
    public void stopClosesNotificationsOnlyAfterDelayedMarketDataCallbacksAndTradingResourcesFinish() throws Exception {
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        App app = configuredApp("delayed");
        WebhookNotifier notifier = app.webhookNotifier();
        List<String> destinations = new CopyOnWriteArrayList<>();
        List<Boolean> acceptedDuringDestroy = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> callbacksStopped = new CompletableFuture<>();
        try {
            captureDeliveries(destinations, notifier);
            ExecutorService worker = (ExecutorService) field(WebhookNotifier.class, "executor").get(notifier);
            app.toolList().add(new LifeCycle() {
                @Override
                public void destroy() {
                    acceptedDuringDestroy.add(notifier.notify("custom", "tool destroy", "info", "final notice"));
                }
            });
            app.init();
            field(App.class, "mdApi").set(app, new MdApi(app) {
                @Override
                public void destroy() {
                    throw new IllegalStateException("market data callbacks still running");
                }

                @Override
                public CompletableFuture<Void> shutdownCompletion() {
                    return callbacksStopped;
                }
            });
            field(App.class, "tdApi").set(app, new TdApi(app) {
                @Override
                public void destroy() {
                    super.destroy();
                    acceptedDuringDestroy.add(notifier.notify("custom", "TD destroy", "info", "final notice"));
                }
            });

            app.stop();
            assertTrue(acceptedDuringDestroy.isEmpty());
            assertTrue("in-flight callbacks can still report", notifier.notify("custom", "MD pending", "info", "wait"));

            callbacksStopped.complete(null);
            assertTrue("deferred cleanup must stop the worker", worker.awaitTermination(3, TimeUnit.SECONDS));
            assertEquals(List.of(true, true), acceptedDuringDestroy);
            assertEquals(List.of("/delayed", "/delayed", "/delayed", "/delayed"), destinations);
            assertFalse(notifier.notify("custom", "after release", "info", "rejected"));
        } finally {
            callbacksStopped.complete(null);
            try {
                app.stop();
            } finally {
                notifier.close();
                Thread.setDefaultUncaughtExceptionHandler(previous);
            }
        }
    }

    private static void captureDeliveries(List<String> destinations, WebhookNotifier... notifiers) throws Exception {
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            destinations.add(chain.request().url().encodedPath());
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(ResponseBody.create("{\"errcode\":0}", MediaType.get("application/json")))
                .build();
        }).build();
        Field transport = field(WebhookNotifier.class, "client");
        for (WebhookNotifier notifier : notifiers) {
            transport.set(notifier, client);
        }
    }

    private static Field field(Class<?> type, String name) throws NoSuchFieldException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static App configuredApp(String name) {
        return App.useConfig(name, JSONObject.of("connectInfo", new JSONObject(), "useMd", false, "useTd", false,
            "webhook", JSONObject.of("enabled", true, "provider", "wecom", "url", "https://webhook.invalid/" + name)));
    }
}
