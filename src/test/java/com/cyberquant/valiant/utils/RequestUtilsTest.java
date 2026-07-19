package com.cyberquant.valiant.utils;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class RequestUtilsTest {

    private String oldRequestTimeout;

    @Before
    public void setUp() {
        oldRequestTimeout = System.getProperty("valiant.ctp.request.timeoutSeconds");
        System.setProperty("valiant.ctp.request.timeoutSeconds", "1");
        RequestUtils.clearPendingRequests();
    }

    @After
    public void tearDown() {
        RequestUtils.clearPendingRequests();
        if (oldRequestTimeout == null) {
            System.clearProperty("valiant.ctp.request.timeoutSeconds");
        } else {
            System.setProperty("valiant.ctp.request.timeoutSeconds", oldRequestTimeout);
        }
    }

    @Test
    public void successfulResponseCompletesAndRemovesPendingRequest() throws Exception {
        int requestId = RequestUtils.nextId();
        CompletableFuture<String> future = RequestUtils.call(ignored -> 0, requestId);

        RequestUtils.handleResponse("ok", null, requestId, true);

        assertEquals("\"ok\"", future.get(1, TimeUnit.SECONDS));
        assertEquals(0, RequestUtils.pendingRequestCount());
    }

    @Test
    public void errorResponseCompletesExceptionallyAndRemovesPendingRequest() throws Exception {
        int requestId = RequestUtils.nextId();
        CompletableFuture<Void> future = RequestUtils.run(ignored -> 0, requestId);

        assertTrue(RequestUtils.completeExceptionallyIfPending(requestId,
                new RuntimeException("rejected")));

        try {
            future.get(1, TimeUnit.SECONDS);
            fail("error response should fail the future");
        } catch (ExecutionException expected) {
            assertEquals("rejected", expected.getCause().getMessage());
        }
        assertEquals(0, RequestUtils.pendingRequestCount());
    }

    @Test
    public void synchronousSubmissionFailureDoesNotLeakPendingRequest() {
        int requestId = RequestUtils.nextId();

        try {
            RequestUtils.call(ignored -> -1, requestId);
            fail("submission failure should be propagated");
        } catch (RuntimeException expected) {
            assertTrue(expected.getMessage().contains("网络连接失败"));
        }
        assertEquals(0, RequestUtils.pendingRequestCount());
    }

    @Test
    public void timeoutCompletesAndRemovesPendingRequest() throws Exception {
        int requestId = RequestUtils.nextId();
        CompletableFuture<String> future = RequestUtils.call(ignored -> 0, requestId);

        try {
            future.get(2, TimeUnit.SECONDS);
            fail("request should time out");
        } catch (ExecutionException expected) {
            assertTrue(expected.getCause() instanceof TimeoutException);
        }
        assertEquals(0, RequestUtils.pendingRequestCount());
    }

    @Test
    public void duplicateRequestIdIsRejectedUntilFirstRequestCompletes() throws Exception {
        int requestId = RequestUtils.nextId();
        CompletableFuture<Void> first = RequestUtils.run(ignored -> 0, requestId);

        try {
            RequestUtils.run(ignored -> 0, requestId);
            fail("duplicate pending request id should be rejected");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains(String.valueOf(requestId)));
        }

        RequestUtils.handleResponse(null, null, requestId, true);
        first.get(1, TimeUnit.SECONDS);
        assertEquals(0, RequestUtils.pendingRequestCount());
    }

    @Test
    public void requestIdCanAdvanceBeyondBrokerMaximumOrderRef() {
        RequestUtils.advanceRequestId(100_000);

        assertTrue(RequestUtils.nextId() > 100_000);
    }
}
