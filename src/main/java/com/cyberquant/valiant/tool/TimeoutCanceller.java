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

    private final int timeout;
    private ScheduledExecutorService scheduler;
    private Set<String> cancelPool;
    private Set<String> notifiedPool;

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
        try {
            Order order = App.instance().action().queryOrder(orderId);
            if (order == null) {
                log.error("timed-out order cannot be found; will retry,orderId={},localSymbol={}",
                    orderId, localSymbol);
                scheduleCheck(key, orderId, localSymbol, originalOrder, RETRY_SECONDS);
                return;
            }
            if (order.getStatus() == null || !order.getStatus().isQueueing()) {
                cancelPool.remove(key);
                notifiedPool.remove(key);
                return;
            }
            notifyTimeoutOnce(key, localSymbol, originalOrder);
            App.instance().action().submitCancel(orderId, localSymbol).whenComplete((ignored, failure) -> {
                if (failure == null) {
                    log.warn("timed-out order cancellation accepted; waiting for final status,orderId={},symbol={}",
                        orderId, localSymbol);
                } else {
                    log.error("timed-out order cancellation rejected; will retry,orderId={},symbol={}",
                        orderId, localSymbol, failure);
                }
                scheduleCheck(key, orderId, localSymbol, originalOrder, RETRY_SECONDS);
            });
        } catch (RuntimeException e) {
            log.error("timed-out order supervision failed; will retry,orderId={},symbol={}",
                orderId, localSymbol, e);
            scheduleCheck(key, orderId, localSymbol, originalOrder, RETRY_SECONDS);
        }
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
