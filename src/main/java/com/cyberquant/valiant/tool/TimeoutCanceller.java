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
import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.List;
import java.util.Objects;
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


    public void watch(String rawOrder) {

        //报单已提交的状态下，orderId为null，需要兼容一下
        JSONObject orderObj = JSON.parseObject(rawOrder);
        String orderId = orderObj.getString("orderSysID");
        String instrumentID = orderObj.getString("instrumentID");
        String exchangeID = orderObj.getString("exchangeID");
        String localSymbol = SymbolUtils.localSymbol(instrumentID,exchangeID);

        if (StringUtils.isBlank(orderId) || StringUtils.isBlank(localSymbol)) {
            return;
        }

        String key = orderId + "-" + localSymbol;
        if (cancelPool.add(key)) {

            scheduler.schedule(() -> {

                Order order = App.instance().action().queryOrder(orderId);
                Status status = order.getStatus();
                List<Status> canCancelStatus = Lists.newArrayList(Status.NO_TRADE, Status.PART_TRADED);
                if (canCancelStatus.contains(status)) {
                    App.instance().action().cancel(orderId, localSymbol);
                    log.info("order cancel success. orderId:{}, localSymbol:{}", orderId, localSymbol);
                    Direction direction = Objects.equals(orderObj.getString("direction"), String.valueOf(ctp4jConstants.THOST_FTDC_D_Buy)) ? Direction.BUY : Direction.SELL;
                    int volume = orderObj.getIntValue("volumeTotalOriginal");
                    Offset offset = Objects.equals(orderObj.getString("combOffsetFlag"), String.valueOf(ctp4jConstants.THOST_FTDC_OF_Open)) ? Offset.OPEN : Offset.CLOSE;
                    PostUtils.orderFail(localSymbol, offset, direction, volume, "超时未成交");
                }
            }, timeout, TimeUnit.SECONDS);
        } else {
            log.debug("cancel pool contains key:{}", key);
        }
    }


}
