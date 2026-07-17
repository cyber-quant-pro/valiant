package com.cyberquant.valiant.logging;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.After;
import org.junit.Test;
import org.slf4j.MDC;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

public class LoggingContextTest {

    @After
    public void clearMdc() {
        MDC.clear();
    }

    @Test
    public void nestedScopesRestorePreviousContext() {
        LoggingContext.initialize("sar", "instance-1");
        assertEquals("sar", MDC.get(LoggingContext.APP));

        try (LoggingContext.Scope request = LoggingContext.open(LoggingContext.REQUEST_ID, "request-1")) {
            assertEquals("request-1", MDC.get(LoggingContext.REQUEST_ID));
            try (LoggingContext.Scope order = LoggingContext.open(Map.of(LoggingContext.ORDER_REF, "42"))) {
                assertEquals("42", MDC.get(LoggingContext.ORDER_REF));
            }
            assertNull(MDC.get(LoggingContext.ORDER_REF));
        }

        assertEquals("sar", MDC.get(LoggingContext.APP));
        assertNull(MDC.get(LoggingContext.REQUEST_ID));
    }

    @Test
    public void wrappedTaskReceivesLatestBaseAndSubmittedRequestContext() throws Exception {
        LoggingContext.initialize("sar", "instance-1");
        LoggingContext.updateTradingDay("20260716");
        CompletableFuture<Map<String, String>> observed = new CompletableFuture<>();
        Runnable wrapped;
        try (LoggingContext.Scope ignored = LoggingContext.open(LoggingContext.REQUEST_ID, "request-1")) {
            wrapped = LoggingContext.wrap(() -> observed.complete(MDC.getCopyOfContextMap()));
        }
        LoggingContext.updateTradingDay("20260717");

        Thread thread = new Thread(wrapped);
        thread.start();
        thread.join();

        Map<String, String> context = observed.get();
        assertEquals("sar", context.get(LoggingContext.APP));
        assertEquals("instance-1", context.get(LoggingContext.INSTANCE));
        assertEquals("request-1", context.get(LoggingContext.REQUEST_ID));
        assertEquals("20260717", context.get(LoggingContext.TRADING_DAY));
    }
}
