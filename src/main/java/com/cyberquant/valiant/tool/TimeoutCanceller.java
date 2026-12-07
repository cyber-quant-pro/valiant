package com.cyberquant.valiant.tool;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.gallant.ctp4jConstants;
import com.cyberquant.valiant.Action;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.LifeCycle;
import com.cyberquant.valiant.adapter.TdApi;
import com.cyberquant.valiant.type.Direction;
import com.cyberquant.valiant.type.Offset;
import com.cyberquant.valiant.type.Order;
import com.cyberquant.valiant.utils.SymbolUtils;
import com.google.common.collect.Sets;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** 从首次收到订单回报开始计时，超时后查询订单，对仍在途的委托发起撤单并复查最终状态。 */
@Slf4j
public class TimeoutCanceller implements LifeCycle {

    private static final int CANCEL_RECHECK_SECONDS = 2;

    private static final int QUERY_RETRY_SECONDS = 15;

    private final int timeoutSeconds;
    private App app;
    private volatile ScheduledExecutorService scheduler;
    private Set<String> watchedOrderKeys;
    private Set<String> timeoutNotifiedKeys;
    private Set<String> tdUnavailableLoggedKeys;
    private Set<String> failureLoggedKeys;

    /** 兼容先创建工具再配置应用的用法，首次初始化时绑定当前 App。 */
    public TimeoutCanceller(int timeoutSeconds) {
        if (timeoutSeconds <= 0) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        this.timeoutSeconds = timeoutSeconds;
    }

    public TimeoutCanceller(App app, int timeoutSeconds) {
        this(timeoutSeconds);
        this.app = Objects.requireNonNull(app, "app");
    }

    @Override
    public synchronized void init() {
        if (scheduler != null) {
            return;
        }
        if (app == null) {
            app = Objects.requireNonNull(App.instance(), "App must be configured before TimeoutCanceller.init");
        }
        watchedOrderKeys = Sets.newConcurrentHashSet();
        timeoutNotifiedKeys = Sets.newConcurrentHashSet();
        tdUnavailableLoggedKeys = Sets.newConcurrentHashSet();
        failureLoggedKeys = Sets.newConcurrentHashSet();
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "valiant-timeout-canceller");
            thread.setDaemon(true);
            return thread;
        });
        log.info("TimeoutCanceller init success");
    }

    @Override
    public synchronized void destroy() {
        ScheduledExecutorService worker = scheduler;
        scheduler = null;
        if (worker != null) {
            worker.shutdownNow();
        }
        if (watchedOrderKeys != null) {
            watchedOrderKeys.clear();
        }
        if (timeoutNotifiedKeys != null) {
            timeoutNotifiedKeys.clear();
        }
        if (tdUnavailableLoggedKeys != null) {
            tdUnavailableLoggedKeys.clear();
        }
        if (failureLoggedKeys != null) {
            failureLoggedKeys.clear();
        }
        log.info("TimeoutCanceller destroy success");
    }

    public void watch(String rawOrder) {
        ScheduledExecutorService worker = scheduler;
        if (worker == null) {
            return;
        }
        JSONObject order = JSON.parseObject(rawOrder);
        String orderId = order.getString("orderSysID");
        String instrumentId = order.getString("instrumentID");
        String exchangeId = order.getString("exchangeID");
        String localSymbol = SymbolUtils.localSymbol(instrumentId, exchangeId);
        if (StringUtils.isBlank(orderId) || StringUtils.isBlank(localSymbol)) {
            return;
        }
        String key = orderId + '-' + localSymbol;
        if (watchedOrderKeys.add(key)) {
            scheduleCheck(worker, key, orderId, localSymbol, order, timeoutSeconds);
        }
    }

    private void scheduleCheck(ScheduledExecutorService worker, String key, String orderId, String localSymbol,
                               JSONObject originalOrder, int delaySeconds) {
        if (worker.isShutdown()) {
            return;
        }
        try {
            worker.schedule(() -> checkAndCancel(worker, key, orderId, localSymbol, originalOrder),
                delaySeconds, TimeUnit.SECONDS);
        } catch (RejectedExecutionException ignored) {
            log.debug("timeout cancellation retry skipped during shutdown,orderId={}", orderId);
        }
    }

    private void checkAndCancel(ScheduledExecutorService worker, String key, String orderId, String localSymbol,
                                JSONObject originalOrder) {
        Action action = app.action();
        if (worker.isShutdown()) {
            return;
        }
        if (!tdReadyForQuery(action)) {
            scheduleTdQueryRetry(worker, key, orderId, localSymbol, originalOrder);
            return;
        }
        try {
            Order order = action.queryOrder(orderId);
            if (worker.isShutdown()) {
                return;
            }
            if (order == null) {
                logFailureOnce(key, "timed-out order cannot be found; will retry,orderId={},symbol={}",
                    orderId, localSymbol, null);
                scheduleCheck(worker, key, orderId, localSymbol, originalOrder, QUERY_RETRY_SECONDS);
                return;
            }
            if (order.getStatus() == null) {
                logFailureOnce(key, "timed-out order returned an unknown status; will retry,orderId={},symbol={}",
                    orderId, localSymbol, null);
                scheduleCheck(worker, key, orderId, localSymbol, originalOrder, QUERY_RETRY_SECONDS);
                return;
            }
            if (!order.getStatus().isActive()) {
                clear(key);
                return;
            }
            tdUnavailableLoggedKeys.remove(key);
            failureLoggedKeys.remove(key);
            notifyTimeoutOnce(key, localSymbol, originalOrder);
            action.submitCancel(orderId, localSymbol).whenComplete((ignored, failure) -> {
                if (worker.isShutdown()) {
                    return;
                }
                if (failure == null) {
                    failureLoggedKeys.remove(key);
                    log.warn("timed-out order cancellation accepted; waiting for final status,orderId={},symbol={}",
                        orderId, localSymbol);
                } else {
                    logFailureOnce(key, "timed-out order cancellation request failed; will retry,orderId={},symbol={}",
                        orderId, localSymbol, failure);
                }
                scheduleCheck(worker, key, orderId, localSymbol, originalOrder, CANCEL_RECHECK_SECONDS);
            });
        } catch (RuntimeException e) {
            if (worker.isShutdown()) {
                return;
            }
            if (!tdReadyForQuery(action)) {
                scheduleTdQueryRetry(worker, key, orderId, localSymbol, originalOrder);
            } else {
                logFailureOnce(key, "timed-out order supervision failed; will retry,orderId={},symbol={}",
                    orderId, localSymbol, e);
                scheduleCheck(worker, key, orderId, localSymbol, originalOrder, QUERY_RETRY_SECONDS);
            }
        }
    }

    private static boolean tdReadyForQuery(Action action) {
        TdApi td = action == null ? null : action.tdApi();
        return td != null && td.isSessionReady();
    }

    private void scheduleTdQueryRetry(ScheduledExecutorService worker, String key, String orderId,
                                      String localSymbol, JSONObject originalOrder) {
        if (tdUnavailableLoggedKeys.add(key)) {
            log.warn("TD query unavailable; checking timed-out order again in {} seconds,orderId={},symbol={}",
                QUERY_RETRY_SECONDS, orderId, localSymbol);
        }
        scheduleCheck(worker, key, orderId, localSymbol, originalOrder, QUERY_RETRY_SECONDS);
    }

    private void logFailureOnce(String key, String message, String orderId, String localSymbol,
        Throwable failure) {
        if (failureLoggedKeys.add(key)) {
            if (failure == null) {
                log.error(message, orderId, localSymbol);
            } else {
                log.error(message, orderId, localSymbol, failure);
            }
        } else {
            log.debug(message, orderId, localSymbol);
        }
    }

    private void clear(String key) {
        watchedOrderKeys.remove(key);
        timeoutNotifiedKeys.remove(key);
        tdUnavailableLoggedKeys.remove(key);
        failureLoggedKeys.remove(key);
    }

    private void notifyTimeoutOnce(String key, String localSymbol, JSONObject order) {
        if (!timeoutNotifiedKeys.add(key)) {
            return;
        }
        Direction direction = Objects.equals(order.getString("direction"),
            String.valueOf(ctp4jConstants.THOST_FTDC_D_Buy)) ? Direction.BUY : Direction.SELL;
        Offset offset = Objects.equals(order.getString("combOffsetFlag"),
            String.valueOf(ctp4jConstants.THOST_FTDC_OF_Open)) ? Offset.OPEN : Offset.CLOSE;
        app.webhookNotifier().orderTimeout(localSymbol, offset, direction, order.getIntValue("volumeTotalOriginal"),
            "委托超时仍在途，正在请求撤单");
    }
}
