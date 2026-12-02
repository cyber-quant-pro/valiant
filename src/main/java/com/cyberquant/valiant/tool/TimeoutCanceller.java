package com.cyberquant.valiant.tool;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.gallant.ctp4jConstants;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.LifeCycle;
import com.cyberquant.valiant.type.Direction;
import com.cyberquant.valiant.type.Offset;
import com.cyberquant.valiant.type.Order;
import com.cyberquant.valiant.type.Status;
import com.cyberquant.valiant.utils.PostUtils;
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

/** Continuously supervises and cancels orders that remain active beyond the configured timeout. */
@Slf4j
public class TimeoutCanceller implements LifeCycle {

    private static final int RETRY_SECONDS = 2;

    private static final int SESSION_UNAVAILABLE_RETRY_SECONDS = 15;

    private final int timeout;
    private ScheduledExecutorService scheduler;
    private Set<String> cancelPool;
    private Set<String> notifiedPool;
    private Set<String> unavailableLoggedPool;
    private Set<String> failureLoggedPool;

    public TimeoutCanceller(int timeout) {
        if (timeout <= 0) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        this.timeout = timeout;
    }

    @Override
    public void init() {
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "valiant-timeout-canceller");
            thread.setDaemon(true);
            return thread;
        });
        cancelPool = Sets.newConcurrentHashSet();
        notifiedPool = Sets.newConcurrentHashSet();
        unavailableLoggedPool = Sets.newConcurrentHashSet();
        failureLoggedPool = Sets.newConcurrentHashSet();
        log.info("TimeoutCanceller init success");
    }

    @Override
    public void destroy() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        if (cancelPool != null) {
            cancelPool.clear();
        }
        if (notifiedPool != null) {
            notifiedPool.clear();
        }
        if (unavailableLoggedPool != null) {
            unavailableLoggedPool.clear();
        }
        if (failureLoggedPool != null) {
            failureLoggedPool.clear();
        }
        log.info("TimeoutCanceller destroy success");
    }

    public void watch(String rawOrder) {
        JSONObject order = JSON.parseObject(rawOrder);
        String orderId = order.getString("orderSysID");
        String instrumentId = order.getString("instrumentID");
        String exchangeId = order.getString("exchangeID");
        String localSymbol = SymbolUtils.localSymbol(instrumentId, exchangeId);
        if (StringUtils.isBlank(orderId) || StringUtils.isBlank(localSymbol)) {
            return;
        }
        String key = orderId + '-' + localSymbol;
        if (cancelPool.add(key)) {
            scheduleCheck(key, orderId, localSymbol, order, timeout);
        }
    }

    private void scheduleCheck(String key, String orderId, String localSymbol, JSONObject originalOrder,
                               int delaySeconds) {
        ScheduledExecutorService current = scheduler;
        if (current == null || current.isShutdown()) {
            return;
        }
        try {
            current.schedule(() -> checkAndCancel(key, orderId, localSymbol, originalOrder),
                delaySeconds, TimeUnit.SECONDS);
        } catch (RejectedExecutionException ignored) {
            log.debug("timeout cancellation retry skipped during shutdown,orderId={}", orderId);
        }
    }

    private void checkAndCancel(String key, String orderId, String localSymbol, JSONObject originalOrder) {
        if (!tradingSessionReady()) {
            pauseUntilTradingSessionReturns(key, orderId, localSymbol, originalOrder);
            return;
        }
        try {
            Order order = App.instance().action().queryOrder(orderId);
            if (order == null) {
                logFailureOnce(key, "timed-out order cannot be found; will retry,orderId={},symbol={}",
                    orderId, localSymbol, null);
                scheduleCheck(key, orderId, localSymbol, originalOrder, SESSION_UNAVAILABLE_RETRY_SECONDS);
                return;
            }
            if (order.getStatus() == null) {
                logFailureOnce(key, "timed-out order returned an unknown status; will retry,orderId={},symbol={}",
                    orderId, localSymbol, null);
                scheduleCheck(key, orderId, localSymbol, originalOrder, SESSION_UNAVAILABLE_RETRY_SECONDS);
                return;
            }
            if (!order.getStatus().isActive()) {
                clear(key);
                return;
            }
            unavailableLoggedPool.remove(key);
            failureLoggedPool.remove(key);
            notifyTimeoutOnce(key, localSymbol, originalOrder);
            App.instance().action().submitCancel(orderId, localSymbol).whenComplete((ignored, failure) -> {
                if (failure == null) {
                    failureLoggedPool.remove(key);
                    log.warn("timed-out order cancellation accepted; waiting for final status,orderId={},symbol={}",
                        orderId, localSymbol);
                } else {
                    logFailureOnce(key, "timed-out order cancellation rejected; will retry,orderId={},symbol={}",
                        orderId, localSymbol, failure);
                }
                scheduleCheck(key, orderId, localSymbol, originalOrder, RETRY_SECONDS);
            });
        } catch (RuntimeException e) {
            if (!tradingSessionReady()) {
                pauseUntilTradingSessionReturns(key, orderId, localSymbol, originalOrder);
            } else {
                logFailureOnce(key, "timed-out order supervision failed; will retry,orderId={},symbol={}",
                    orderId, localSymbol, e);
                scheduleCheck(key, orderId, localSymbol, originalOrder, SESSION_UNAVAILABLE_RETRY_SECONDS);
            }
        }
    }

    private boolean tradingSessionReady() {
        return App.instance().action() != null && App.instance().action().tdApi() != null
            && App.instance().action().tdApi().isSessionReady();
    }

    private void pauseUntilTradingSessionReturns(String key, String orderId, String localSymbol,
        JSONObject originalOrder) {
        if (unavailableLoggedPool.add(key)) {
            log.warn("timed-out order supervision paused until trading session recovers,orderId={},symbol={}",
                orderId, localSymbol);
        }
        scheduleCheck(key, orderId, localSymbol, originalOrder, SESSION_UNAVAILABLE_RETRY_SECONDS);
    }

    private void logFailureOnce(String key, String message, String orderId, String localSymbol,
        Throwable failure) {
        if (failureLoggedPool.add(key)) {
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
        cancelPool.remove(key);
        notifiedPool.remove(key);
        unavailableLoggedPool.remove(key);
        failureLoggedPool.remove(key);
    }

    private void notifyTimeoutOnce(String key, String localSymbol, JSONObject order) {
        if (!notifiedPool.add(key)) {
            return;
        }
        Direction direction = Objects.equals(order.getString("direction"),
            String.valueOf(ctp4jConstants.THOST_FTDC_D_Buy)) ? Direction.BUY : Direction.SELL;
        Offset offset = Objects.equals(order.getString("combOffsetFlag"),
            String.valueOf(ctp4jConstants.THOST_FTDC_OF_Open)) ? Offset.OPEN : Offset.CLOSE;
        PostUtils.orderTimeout(localSymbol, offset, direction, order.getIntValue("volumeTotalOriginal"),
            "订单超时未成交，正在持续撤单");
    }
}
