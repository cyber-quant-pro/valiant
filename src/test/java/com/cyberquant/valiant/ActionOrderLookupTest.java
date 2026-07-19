package com.cyberquant.valiant;

import com.cyberquant.valiant.type.Order;
import org.junit.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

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
}
