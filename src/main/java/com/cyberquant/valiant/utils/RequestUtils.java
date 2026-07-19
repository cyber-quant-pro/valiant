package com.cyberquant.valiant.utils;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.cyberquant.gallant.CThostFtdcRspInfoField;
import com.cyberquant.valiant.logging.LogEvents;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

@Slf4j
public class RequestUtils {

    private static final long DEFAULT_REQUEST_TIMEOUT_SECONDS = 15;

    private static final AtomicInteger REQUEST_ID = new AtomicInteger(
            ThreadLocalRandom.current().nextInt(1, 1_000_000_000));

    private static final ConcurrentMap<Integer, PendingRequest<?>> PENDING_REQUESTS = new ConcurrentHashMap<>();

    public static int nextId() {
        return REQUEST_ID.incrementAndGet();
    }

    public static void advanceRequestId(int minimumRequestId) {
        REQUEST_ID.accumulateAndGet(minimumRequestId, Math::max);
    }

    @SneakyThrows
    public static void justDo(CompletableFuture<?> future) {
        future.orTimeout(requestTimeoutSeconds(), TimeUnit.SECONDS).get();
    }

    @SneakyThrows
    public static String justDoCall(CompletableFuture<String> future) {
        return future.orTimeout(requestTimeoutSeconds(), TimeUnit.SECONDS).get();
    }

    public static CompletableFuture<String> call(CTPRequest request, int requestId) {
        return execute(request, requestId, Function.identity());
    }

    public static CompletableFuture<Void> run(CTPRequest request, int requestId) {
        return execute(request, requestId, response -> null);
    }

    private static <T> CompletableFuture<T> execute(CTPRequest request, int requestId,
                                                     Function<String, T> responseConverter) {
        PendingRequest<T> pendingRequest = new PendingRequest<>(responseConverter);
        PendingRequest<?> previous = PENDING_REQUESTS.putIfAbsent(requestId, pendingRequest);
        if (previous != null) {
            throw new IllegalStateException("request id already pending: " + requestId);
        }
        pendingRequest.future().orTimeout(requestTimeoutSeconds(), TimeUnit.SECONDS);
        pendingRequest.future().whenComplete((result, throwable) ->
                PENDING_REQUESTS.remove(requestId, pendingRequest));

        try {
            int result = request.execute(requestId);
            if (result != 0) {
                RuntimeException exception = new RuntimeException(errorMsgOf(result));
                pendingRequest.completeExceptionally(exception);
                throw exception;
            }
        } catch (Exception e) {
            pendingRequest.completeExceptionally(e);
            if (e instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new RuntimeException(e);
        }
        return pendingRequest.future();
    }

    private static long requestTimeoutSeconds() {
        String configured = System.getProperty("valiant.ctp.request.timeoutSeconds");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("VALIANT_CTP_REQUEST_TIMEOUT_SECONDS");
        }
        if (configured == null || configured.isBlank()) {
            return DEFAULT_REQUEST_TIMEOUT_SECONDS;
        }
        try {
            return Math.max(1L, Long.parseLong(configured));
        } catch (NumberFormatException ignored) {
            log.warn("invalid CTP request timeout '{}'; using {} seconds", configured,
                    DEFAULT_REQUEST_TIMEOUT_SECONDS);
            return DEFAULT_REQUEST_TIMEOUT_SECONDS;
        }
    }

    public static <T> void handleResponse(T data, CThostFtdcRspInfoField responseInfo, int requestId, boolean isLast) {
        if (!handleResponseIfPending(data, responseInfo, requestId, isLast)) {
            String dataType = data == null ? "null" : data.getClass().getSimpleName();
            int errorId = responseInfo == null ? 0 : responseInfo.getErrorID();
            if (errorId != 0) {
                log.error("event={} ctpRequestId={} dataType={} errorId={} errorMsg={}",
                    LogEvents.CTP_RESPONSE_ORPHAN, requestId, dataType, errorId, responseInfo.getErrorMsg());
            } else {
                log.warn("event={} ctpRequestId={} dataType={} errorId={}", LogEvents.CTP_RESPONSE_ORPHAN,
                    requestId, dataType, errorId);
            }
        }
    }

    public static <T> boolean handleResponseIfPending(T data, CThostFtdcRspInfoField responseInfo,
                                                      int requestId, boolean isLast) {
        PendingRequest<?> pendingRequest = PENDING_REQUESTS.get(requestId);
        if (pendingRequest == null) {
            return false;
        }
        if (responseInfo != null && responseInfo.getErrorID() != 0) {
            log.error("event={} ctpRequestId={} errorId={} errorMsg={}", LogEvents.CTP_RESPONSE_ERROR,
                requestId, responseInfo.getErrorID(), responseInfo.getErrorMsg());
            completeExceptionallyIfPending(requestId, new RuntimeException(responseInfo.getErrorMsg()));
        } else {
            pendingRequest.handle(data, isLast);
        }
        return true;
    }

    static boolean completeExceptionallyIfPending(int requestId, Throwable throwable) {
        PendingRequest<?> pendingRequest = PENDING_REQUESTS.get(requestId);
        if (pendingRequest == null) {
            return false;
        }
        pendingRequest.completeExceptionally(throwable);
        return true;
    }

    /**
     * 由外部连接生命周期在断线时异常完成指定请求。
     *
     * @param requestId 请求 ID
     * @param throwable 断线原因
     * @return true 表示找到并完成了待处理请求
     */
    public static boolean failIfPending(int requestId, Throwable throwable) {
        return completeExceptionallyIfPending(requestId, throwable);
    }

    static int pendingRequestCount() {
        return PENDING_REQUESTS.size();
    }

    static void clearPendingRequests() {
        PENDING_REQUESTS.values().forEach(pendingRequest ->
                pendingRequest.completeExceptionally(new IllegalStateException("pending request cleared")));
        PENDING_REQUESTS.clear();
    }

    private static String errorMsgOf(int result) {
        if (result == -1) {
            return "网络连接失败";
        }
        if (result == -2) {
            return "未处理请求超过许可数";
        }
        if (result == -3) {
            return "每秒发送请求数超过许可数";
        }
        return "未知错误";
    }

    public interface CTPRequest {

        int execute(int requestId);
    }

    private static final class PendingRequest<T> {

        private final CompletableFuture<T> future = new CompletableFuture<>();

        private final Function<String, T> responseConverter;

        private JSONArray responseData;

        private PendingRequest(Function<String, T> responseConverter) {
            this.responseConverter = responseConverter;
        }

        private CompletableFuture<T> future() {
            return future;
        }

        private synchronized void handle(Object data, boolean isLast) {
            if (future.isDone()) {
                return;
            }
            if (!isLast) {
                if (responseData == null) {
                    responseData = new JSONArray();
                }
                responseData.add(JSON.toJSON(data));
                return;
            }

            String response;
            if (responseData == null) {
                response = JSON.toJSONString(data);
            } else {
                responseData.add(JSON.toJSON(data));
                response = responseData.toJSONString();
            }
            try {
                future.complete(responseConverter.apply(response));
            } catch (Exception e) {
                future.completeExceptionally(e);
            }
        }

        private void completeExceptionally(Throwable throwable) {
            future.completeExceptionally(throwable);
        }
    }
}
