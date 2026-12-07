package com.cyberquant.valiant.adapter;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.gallant.CThostFtdcInputOrderField;
import com.cyberquant.gallant.CThostFtdcRspInfoField;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.utils.WebhookNotifier;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TdApiNotificationTest {

    private static final long CALLBACK_RETURN_LIMIT_MILLIS = 500;

    private static final int REQUEST_ID = 1001;

    @Test
    public void tradingIsFailClosedBeforeReadyAndAfterDisconnect() throws Exception {
        JSONObject config = new JSONObject();
        config.put("connectInfo", new JSONObject());
        TdApi tdApi = new TdApi(App.useConfig("td-health-test", config));
        try {
            assertFalse(tdApi.isTradingReady());
            invokeCallback(tdApi, "OnFrontDisconnected", new Class<?>[] {int.class}, 0x1001);
            assertEquals(TdApi.TradingState.DISCONNECTED, tdApi.healthSnapshot().state());
            assertFalse(tdApi.healthSnapshot().ready());
        } finally {
            tdApi.destroy();
        }
    }

    @Test
    public void slowWebhookDoesNotBlockCtpCallbackSubmission() throws Exception {
        CountDownLatch requestStarted = new CountDownLatch(1);
        CountDownLatch releaseResponse = new CountDownLatch(1);
        CompletableFuture<String> deliveredBody = new CompletableFuture<>();
        App app = App.useConfig("td-notification-test", JSONObject.of("connectInfo", new JSONObject(),
            "webhook", JSONObject.of("enabled", true, "provider", "wecom", "url", "https://example.invalid/webhook")));
        interceptDelivery(app.webhookNotifier(), requestStarted, releaseResponse, deliveredBody);
        TdApi tdApi = new TdApi(app);
        // 重设进程默认实例后，旧 TD 回调仍须投递给创建它的 App。
        App currentDefault = App.useConfig("other-td-app", new JSONObject());
        Logger logger = (Logger) LoggerFactory.getLogger(TdApi.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            registerPendingOrder(tdApi);
            CThostFtdcInputOrderField inputOrder = inputOrder();
            CThostFtdcRspInfoField responseInfo = responseInfo();
            FutureTask<Void> callbackTask = new FutureTask<>(() -> {
                invokeCallback(tdApi, "OnErrRtnOrderInsert",
                    new Class<?>[] {CThostFtdcInputOrderField.class, CThostFtdcRspInfoField.class},
                    inputOrder, responseInfo);
                return null;
            });
            Thread callbackThread = new Thread(callbackTask, "ctp-callback-test");
            callbackThread.setDaemon(true);
            callbackThread.start();

            assertTrue(requestStarted.await(2, TimeUnit.SECONDS));
            callbackTask.get(CALLBACK_RETURN_LIMIT_MILLIS, TimeUnit.MILLISECONDS);
            assertFalse(deliveredBody.isDone());
            releaseResponse.countDown();
            String payload = deliveredBody.get(2, TimeUnit.SECONDS);
            String content = JSONObject.parseObject(payload).getJSONObject("markdown").getString("content");
            assertTrue(content.contains("td-notification-test"));
            assertTrue(content.contains("order_rejected"));
            assertTrue(content.contains("FG609.CZCE"));
            assertTrue(content.contains("原因：rejected"));
        } finally {
            releaseResponse.countDown();
            tdApi.destroy();
            app.webhookNotifier().close();
            currentDefault.webhookNotifier().close();
            logger.detachAppender(appender);
            appender.stop();
        }

        assertTrue("CTP order-insert rejections must be logged as errors", appender.list.stream()
            .anyMatch(event -> event.getLevel() == Level.ERROR
                && event.getFormattedMessage().contains("callback=OnErrRtnOrderInsert")
                && event.getFormattedMessage().contains("errorId=1")
                && event.getFormattedMessage().contains("errorMsg=rejected")));
    }

    private static CThostFtdcInputOrderField inputOrder() throws Exception {
        StubInputOrderField inputOrder = allocateWithoutConstructor(StubInputOrderField.class);
        inputOrder.orderRef = String.valueOf(REQUEST_ID);
        inputOrder.requestId = REQUEST_ID;
        inputOrder.instrumentId = "FG609";
        inputOrder.exchangeId = "CZCE";
        inputOrder.direction = '0';
        inputOrder.offset = "0";
        inputOrder.volume = 1;
        return inputOrder;
    }

    private static CThostFtdcRspInfoField responseInfo() throws Exception {
        StubResponseInfoField responseInfo = allocateWithoutConstructor(StubResponseInfoField.class);
        responseInfo.errorId = 1;
        responseInfo.errorMessage = "rejected";
        return responseInfo;
    }

    @SuppressWarnings("unchecked")
    private static void registerPendingOrder(TdApi tdApi) throws Exception {
        Class<?> contextClass = Class.forName(TdApi.class.getName() + "$OrderContext");
        Constructor<?> constructor = contextClass.getDeclaredConstructor(String.class);
        constructor.setAccessible(true);
        Object context = constructor.newInstance(String.valueOf(REQUEST_ID));

        Field pendingOrdersField = TdApi.class.getDeclaredField("pendingOrders");
        pendingOrdersField.setAccessible(true);
        ConcurrentMap<Integer, Object> pendingOrders =
            (ConcurrentMap<Integer, Object>) pendingOrdersField.get(tdApi);
        pendingOrders.put(REQUEST_ID, context);
    }

    private static void invokeCallback(TdApi tdApi, String name, Class<?>[] parameterTypes, Object... arguments)
        throws Exception {
        Class<?> callbackClass = Class.forName(TdApi.class.getName() + "$CtpTraderCallback");
        Object callback = allocateWithoutConstructor(callbackClass);
        Field ownerField = callbackClass.getDeclaredField("this$0");
        ownerField.setAccessible(true);
        ownerField.set(callback, tdApi);
        Method method = callbackClass.getDeclaredMethod(name, parameterTypes);
        method.setAccessible(true);
        method.invoke(callback, arguments);
    }

    private static <T> T allocateWithoutConstructor(Class<T> type) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field unsafeField = unsafeClass.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        Object unsafe = unsafeField.get(null);
        Method allocateInstance = unsafeClass.getMethod("allocateInstance", Class.class);
        return type.cast(allocateInstance.invoke(unsafe, type));
    }

    private static void interceptDelivery(WebhookNotifier notifier, CountDownLatch requestStarted,
        CountDownLatch releaseResponse, CompletableFuture<String> deliveredBody) throws ReflectiveOperationException {
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            Buffer body = new Buffer();
            chain.request().body().writeTo(body);
            requestStarted.countDown();
            try {
                if (!releaseResponse.await(5, TimeUnit.SECONDS)) {
                    throw new IOException("test did not release the webhook response");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(interrupted);
            }
            deliveredBody.complete(body.readUtf8());
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(ResponseBody.create("{\"errcode\":0}", null)).build();
        }).build();
        Field clientField = WebhookNotifier.class.getDeclaredField("client");
        clientField.setAccessible(true);
        clientField.set(notifier, client);
    }

    private static final class StubInputOrderField extends CThostFtdcInputOrderField {

        private String orderRef;
        private int requestId;
        private String instrumentId;
        private String exchangeId;
        private char direction;
        private String offset;
        private int volume;

        private StubInputOrderField() {
            throw new UnsupportedOperationException("constructor must not run");
        }

        @Override
        public String getOrderRef() {
            return orderRef;
        }

        @Override
        public int getRequestID() {
            return requestId;
        }

        @Override
        public String getInstrumentID() {
            return instrumentId;
        }

        @Override
        public String getExchangeID() {
            return exchangeId;
        }

        @Override
        public char getDirection() {
            return direction;
        }

        @Override
        public String getCombOffsetFlag() {
            return offset;
        }

        @Override
        public int getVolumeTotalOriginal() {
            return volume;
        }
    }

    private static final class StubResponseInfoField extends CThostFtdcRspInfoField {

        private int errorId;
        private String errorMessage;

        private StubResponseInfoField() {
            throw new UnsupportedOperationException("constructor must not run");
        }

        @Override
        public int getErrorID() {
            return errorId;
        }

        @Override
        public String getErrorMsg() {
            return errorMessage;
        }
    }
}
