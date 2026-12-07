package com.cyberquant.valiant;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.adapter.TdApi;
import com.cyberquant.valiant.type.Order;
import org.junit.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class ActionOrderLookupTest {

    @Test
    public void clientOrderRefLookupDoesNotConfuseExchangeOrderId() {
        Order expected = new Order();
        expected.setOrderRef("client-42");
        expected.setOrderId("exchange-9001");
        Action action = new Action() {
            @Override
            public synchronized List<Order> queryOrder(String localSymbol, LocalDateTime from, LocalDateTime to) {
                return List.of(expected);
            }
        };

        assertEquals(expected, action.queryOrderByRef("client-42"));
        assertNull(action.queryOrderByRef("exchange-9001"));
        assertNull(action.queryOrderByRef(" "));
    }

    @Test
    public void accountAndPositionQueriesReportDisabledTdApi() {
        Action action = new Action();

        IllegalStateException accountError = assertThrows(IllegalStateException.class, action::queryAccount);
        IllegalStateException positionError = assertThrows(IllegalStateException.class,
            () -> action.queryPosition(null));

        assertEquals("query account is unavailable because the trading API is disabled", accountError.getMessage());
        assertEquals("query position is unavailable because the trading API is disabled", positionError.getMessage());
    }

    @Test
    public void clientOrderRefLookupFailsClosedWhenTheReferenceIsAmbiguous() {
        Order first = Order.builder().orderRef("42").orderId("INDEX-1").symbol("IF2609").build();
        Order second = Order.builder().orderRef("42").orderId("MANUAL-1").symbol("sc2609").build();
        Action action = new Action() {
            @Override
            public synchronized List<Order> queryOrder(String localSymbol, LocalDateTime from, LocalDateTime to) {
                return List.of(first, second);
            }
        };

        IllegalStateException failure = assertThrows(IllegalStateException.class,
            () -> action.queryOrderByRef("42"));
        assertTrue(failure.getMessage().contains("multiple broker orders share OrderRef"));
    }

    @Test
    public void reconciledTdAllowsQueriesButBlocksSubmissionAndCancellationBeforeStrategyDispatch() {
        JSONObject config = new JSONObject();
        config.put("connectInfo", new JSONObject());
        App app = App.useConfig("query-during-strategy-init-test", config);
        TdApi tdApi = new TdApi(app) {
            @Override
            public synchronized boolean isSessionReady() {
                return true;
            }

            @Override
            public TradingHealthSnapshot healthSnapshot() {
                return new TradingHealthSnapshot(TradingState.READY, false, false, "awaiting strategy dispatch");
            }

            @Override
            public CompletableFuture<String> qryOrder(String instrumentId, String insertTimeStart,
                                                       String insertTimeEnd) {
                return CompletableFuture.completedFuture(null);
            }
        };
        try {
            Action action = new Action(app, null, tdApi);
            assertEquals(List.of(), action.queryOrder(null, null, null));
            IllegalStateException close = assertThrows(IllegalStateException.class,
                () -> action.submitCloseLong("IF2609.CFFEX", 100, 1));
            assertTrue(close.getMessage().startsWith("close position is unavailable because the trading API is not ready:"));
            IllegalStateException cancel = assertThrows(IllegalStateException.class,
                () -> action.submitCancel("123", "IF2609.CFFEX"));
            assertTrue(cancel.getMessage().startsWith("cancel order is unavailable because the trading API is not ready:"));
        } finally {
            tdApi.destroy();
        }
    }
}
