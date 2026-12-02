package com.cyberquant.valiant.adapter;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.gallant.CThostFtdcOrderField;
import com.cyberquant.gallant.CThostFtdcTradeField;
import com.cyberquant.valiant.App;
import org.junit.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Set;
import java.util.concurrent.ConcurrentMap;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TdApiOrderOwnershipTest {

    @Test
    @SuppressWarnings("unchecked")
    public void orderOwnershipUsesSessionAndThenExchangeOrderId() throws Exception {
        TdApi tdApi = tdApi("order-ownership-test");
        try {
            setInt(tdApi, "frontId", 10);
            setInt(tdApi, "sessionId", 20);
            Field refsField = TdApi.class.getDeclaredField("ownedOrderRefs");
            refsField.setAccessible(true);
            ((Set<String>) refsField.get(tdApi)).add("1");

            StubOrderField external = order("1", "  MANUAL  ", 99, 99);
            assertFalse(invokeBoolean(tdApi, "isOwnedOrderUpdate", CThostFtdcOrderField.class, external));

            StubOrderField local = order("1", "  LOCAL  ", 10, 20);
            assertTrue(invokeBoolean(tdApi, "isOwnedOrderUpdate", CThostFtdcOrderField.class, local));

            StubOrderField replayedAfterReconnect = order("1", "LOCAL", 11, 21);
            assertTrue(invokeBoolean(tdApi, "isOwnedOrderUpdate", CThostFtdcOrderField.class,
                replayedAfterReconnect));
        } finally {
            tdApi.destroy();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void manualTradeCannotStealAOwnedOrderRefFromAnotherInstrument() throws Exception {
        TdApi tdApi = tdApi("trade-ownership-test");
        try {
            Class<?> contextClass = Class.forName(TdApi.class.getName() + "$OrderContext");
            Constructor<?> constructor = contextClass.getDeclaredConstructor(String.class, String.class,
                String.class, String.class, String.class);
            constructor.setAccessible(true);
            Object context = constructor.newInstance("7", "CFFEX", "IF2609", "0", "0");
            Field pendingField = TdApi.class.getDeclaredField("pendingOrders");
            pendingField.setAccessible(true);
            ((ConcurrentMap<Integer, Object>) pendingField.get(tdApi)).put(7, context);

            StubTradeField manualSc = trade("7", "MANUAL-SC", "INE", "sc2609", '0', '0');
            assertFalse(invokeBoolean(tdApi, "isOwnedTrade", CThostFtdcTradeField.class, manualSc));

            StubTradeField localIf = trade("7", "LOCAL-IF", "CFFEX", "IF2609", '0', '0');
            assertTrue(invokeBoolean(tdApi, "isOwnedTrade", CThostFtdcTradeField.class, localIf));
            ((ConcurrentMap<Integer, Object>) pendingField.get(tdApi)).clear();
            assertTrue(invokeBoolean(tdApi, "isOwnedTrade", CThostFtdcTradeField.class, localIf));
        } finally {
            tdApi.destroy();
        }
    }

    private static TdApi tdApi(String name) {
        JSONObject config = new JSONObject();
        config.put("connectInfo", new JSONObject());
        return new TdApi(App.useConfig(name, config));
    }

    private static boolean invokeBoolean(TdApi tdApi, String name, Class<?> argumentType, Object argument)
        throws Exception {
        Method method = TdApi.class.getDeclaredMethod(name, argumentType);
        method.setAccessible(true);
        return (boolean) method.invoke(tdApi, argument);
    }

    private static void setInt(TdApi tdApi, String name, int value) throws Exception {
        Field field = TdApi.class.getDeclaredField(name);
        field.setAccessible(true);
        field.setInt(tdApi, value);
    }

    private static StubOrderField order(String orderRef, String orderId, int frontId, int sessionId)
        throws Exception {
        StubOrderField value = allocateWithoutConstructor(StubOrderField.class);
        value.orderRef = orderRef;
        value.orderId = orderId;
        value.frontId = frontId;
        value.sessionId = sessionId;
        return value;
    }

    private static StubTradeField trade(String orderRef, String orderId, String exchange, String instrument,
        char direction, char offset) throws Exception {
        StubTradeField value = allocateWithoutConstructor(StubTradeField.class);
        value.orderRef = orderRef;
        value.orderId = orderId;
        value.exchange = exchange;
        value.instrument = instrument;
        value.direction = direction;
        value.offset = offset;
        return value;
    }

    private static <T> T allocateWithoutConstructor(Class<T> type) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field unsafeField = unsafeClass.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        Object unsafe = unsafeField.get(null);
        Method allocateInstance = unsafeClass.getMethod("allocateInstance", Class.class);
        return type.cast(allocateInstance.invoke(unsafe, type));
    }

    private static final class StubOrderField extends CThostFtdcOrderField {
        private String orderRef;
        private String orderId;
        private int frontId;
        private int sessionId;

        private StubOrderField() { throw new UnsupportedOperationException(); }
        @Override public String getOrderRef() { return orderRef; }
        @Override public String getOrderSysID() { return orderId; }
        @Override public int getFrontID() { return frontId; }
        @Override public int getSessionID() { return sessionId; }
    }

    private static final class StubTradeField extends CThostFtdcTradeField {
        private String orderRef;
        private String orderId;
        private String exchange;
        private String instrument;
        private char direction;
        private char offset;

        private StubTradeField() { throw new UnsupportedOperationException(); }
        @Override public String getOrderRef() { return orderRef; }
        @Override public String getOrderSysID() { return orderId; }
        @Override public String getExchangeID() { return exchange; }
        @Override public String getInstrumentID() { return instrument; }
        @Override public char getDirection() { return direction; }
        @Override public char getOffsetFlag() { return offset; }
    }
}
