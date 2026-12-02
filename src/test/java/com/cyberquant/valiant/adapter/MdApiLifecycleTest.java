package com.cyberquant.valiant.adapter;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.App;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.CompletionException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class MdApiLifecycleTest {

    @Test
    public void subscribeAfterLifecycleShutdownReturnsFailedFutureInsteadOfNullPointerException() {
        MdApi mdApi = new MdApi(App.useConfig("md-api-lifecycle-test", new JSONObject()));

        try {
            mdApi.subscribe(List.of("SH610")).join();
        } catch (CompletionException expected) {
            assertTrue(expected.getCause() instanceof IllegalStateException);
            assertEquals("market data API is not running", expected.getCause().getMessage());
            return;
        }
        throw new AssertionError("subscription must fail after the market data lifecycle has stopped");
    }
}
