package com.cyberquant.valiant;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.adapter.TdApi;
import com.cyberquant.valiant.tool.TimeoutCanceller;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class TimeoutCancellerTest {
    @Test
    public void delayedOrderChecksUseTheirOwnerAfterAnotherAppIsPublished() throws Exception {
        TimeoutCanceller legacy = new TimeoutCanceller(1);
        App owner = App.useConfig("order-owner", new JSONObject());
        TimeoutCanceller explicit = new TimeoutCanceller(owner, 1);
        CountDownLatch checked = new CountDownLatch(2);
        Set<String> queried = ConcurrentHashMap.newKeySet();
        TdApi td = new TdApi(owner) {
            @Override
            public boolean isSessionReady() {
                return true;
            }

            @Override
            public CompletableFuture<String> qryOrder(String orderId) {
                queried.add(orderId);
                checked.countDown();
                return CompletableFuture.completedFuture(null);
            }
        };
        Field action = App.class.getDeclaredField("action");
        action.setAccessible(true);
        action.set(owner, new Action(owner, null, td));
        legacy.init();
        App replacement = App.useConfig("new-app", new JSONObject());
        try {
            legacy.destroy();
            legacy.init();
            explicit.init();
            legacy.watch(order("legacy"));
            explicit.watch(order("explicit"));

            assertTrue(checked.await(4, TimeUnit.SECONDS));
            assertEquals(Set.of("legacy", "explicit"), queried);
        } finally {
            legacy.destroy();
            explicit.destroy();
            td.destroy();
            owner.stop();
            replacement.stop();
        }
    }

    private static String order(String id) {
        return JSONObject.of("orderSysID", id, "instrumentID", "IF2609", "exchangeID", "CFFEX").toJSONString();
    }
}
