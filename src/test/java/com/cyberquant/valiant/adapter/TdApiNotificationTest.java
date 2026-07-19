package com.cyberquant.valiant.adapter;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.gallant.CThostFtdcInputOrderField;
import com.cyberquant.gallant.CThostFtdcRspInfoField;
import com.cyberquant.valiant.App;
import com.sun.net.httpserver.HttpServer;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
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
        HttpServer server = createSlowServer(requestStarted, releaseResponse);
        TdApi tdApi = createTdApi(server);
        Logger logger = (Logger) LoggerFactory.getLogger(TdApi.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        CThostFtdcInputOrderField inputOrder = inputOrder();
        CThostFtdcRspInfoField responseInfo = responseInfo();
        registerPendingOrder(tdApi);
        FutureTask<Void> callbackTask = invokeOrderInsertError(tdApi, inputOrder, responseInfo);

        try {
            assertTrue(requestStarted.await(2, TimeUnit.SECONDS));
            long waitStartedNanos = System.nanoTime();
            callbackTask.get(CALLBACK_RETURN_LIMIT_MILLIS, TimeUnit.MILLISECONDS);
            long callbackWaitMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waitStartedNanos);
            assertTrue("CTP callback remained blocked for " + callbackWaitMillis + "ms",
                callbackWaitMillis < CALLBACK_RETURN_LIMIT_MILLIS);
        } finally {
            releaseResponse.countDown();
            callbackTask.get(2, TimeUnit.SECONDS);
            tdApi.destroy();
            server.stop(0);
            logger.detachAppender(appender);
            appender.stop();
        }

        assertTrue(orderNotificationExecutor(tdApi).isTerminated());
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

    private static FutureTask<Void> invokeOrderInsertError(TdApi tdApi, CThostFtdcInputOrderField inputOrder,
        CThostFtdcRspInfoField responseInfo) throws Exception {
        Class<?> callbackClass = Class.forName(TdApi.class.getName() + "$CtpTraderCallback");
        Object callback = allocateWithoutConstructor(callbackClass);
        Field ownerField = callbackClass.getDeclaredField("this$0");
        ownerField.setAccessible(true);
        ownerField.set(callback, tdApi);
        Method method = callbackClass.getDeclaredMethod("OnErrRtnOrderInsert", CThostFtdcInputOrderField.class,
            CThostFtdcRspInfoField.class);
        method.setAccessible(true);

        FutureTask<Void> callbackTask = new FutureTask<>(() -> {
            method.invoke(callback, inputOrder, responseInfo);
            return null;
        });
        Thread callbackThread = new Thread(callbackTask, "ctp-callback-test");
        callbackThread.setDaemon(true);
        callbackThread.start();
        return callbackTask;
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

    private static HttpServer createSlowServer(CountDownLatch requestStarted, CountDownLatch releaseResponse)
        throws Exception {
        InetSocketAddress address = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
        HttpServer server = HttpServer.create(address, 0);
        server.createContext("/webhook", exchange -> {
            requestStarted.countDown();
            try {
                releaseResponse.await(5, TimeUnit.SECONDS);
                exchange.sendResponseHeaders(200, -1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                exchange.sendResponseHeaders(503, -1);
            } finally {
                exchange.close();
            }
        });
        server.start();
        return server;
    }

    private static TdApi createTdApi(HttpServer server) {
        JSONObject config = new JSONObject();
        config.put("connectInfo", new JSONObject());
        config.put("webhook", "http://" + server.getAddress().getHostString() + ":" + server.getAddress().getPort()
            + "/webhook");
        App app = App.useConfig("td-notification-test", config);
        return new TdApi(app);
    }

    private static ThreadPoolExecutor orderNotificationExecutor(TdApi tdApi) throws Exception {
        Field field = TdApi.class.getDeclaredField("orderNotificationExecutor");
        field.setAccessible(true);
        return (ThreadPoolExecutor) field.get(tdApi);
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
