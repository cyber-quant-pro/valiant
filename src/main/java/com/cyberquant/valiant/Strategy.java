package com.cyberquant.valiant;

import com.cyberquant.valiant.type.Bar;
import com.cyberquant.valiant.type.Contract;
import com.cyberquant.valiant.type.Order;
import com.cyberquant.valiant.type.Tick;
import com.cyberquant.valiant.type.Trade;

import java.util.List;

/**
 * 交易策略回调接口。
 *
 * <p>行情与 Bar 在单个 Strategy 内按 FIFO 顺序交付。持久化 Bar 在进程崩溃后采用至少一次语义重放，
 * Strategy 必须使用 {@code tradingDay + symbol + type + time} 作为业务幂等键。</p>
 */
public interface Strategy extends LifeCycle {

    default void onTick(Tick tick) {
    }

    default void onBar(Bar bar) {
    }

    default void onBatch(List<Bar> batch) {
    }

    default void onOrder(Order order) {
    }

    default void onTrade(Trade trade) {
    }

    default void onContract(Contract contract) {
    }
}
