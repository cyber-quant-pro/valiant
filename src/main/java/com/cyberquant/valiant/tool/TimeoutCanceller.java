package com.cyberquant.valiant.tool;


import com.cyberquant.valiant.App;
import com.cyberquant.valiant.LifeCycle;
import com.google.common.collect.Sets;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 报单后超时未成交则自动取消
 */
@Slf4j
public class TimeoutCanceller implements LifeCycle {

    /**
     * 超时时间，单位秒
     */
    private final int timeout;


    private ScheduledExecutorService scheduler;
    private  Set<String> cancelPool;


    public TimeoutCanceller(int timeout) {
        this.timeout = timeout;
    }

    @Override
    public void init() {
        scheduler = Executors.newScheduledThreadPool(1);
        cancelPool = Sets.newConcurrentHashSet();
        log.info("TimeoutCanceller init success");
    }

    @Override
    public void destroy() {
        scheduler.shutdown();
        cancelPool.clear();
        log.info("TimeoutCanceller destroy success");
    }


    public void watch(String orderId, String localSymbol) {

        //报单已提交的状态下，orderId为null，需要兼容一下
        if (StringUtils.isBlank(orderId) || StringUtils.isBlank(localSymbol)) {
            return;
        }
        String key = orderId + "-" + localSymbol;
        if (cancelPool.add(key)) {
            scheduler.schedule(() -> {
                App.instance().action().cancel(orderId, localSymbol);
                log.info("order cancel success. orderId:{}, localSymbol:{}", orderId, localSymbol);
            },timeout, TimeUnit.SECONDS);
        } else {
            log.debug("cancel pool contains key:{}", key);
        }
    }


}
