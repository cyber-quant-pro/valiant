package com.cyberquant.valiant;

import com.cyberquant.valiant.logging.LogEvents;
import com.cyberquant.valiant.logging.LoggingContext;
import com.cyberquant.valiant.type.Bar;
import com.cyberquant.valiant.type.BarType;
import com.cyberquant.valiant.type.Position;
import com.cyberquant.valiant.utils.ContractUtils;
import com.cyberquant.valiant.utils.FileUtils;
import com.cyberquant.valiant.utils.SymbolUtils;
import com.cyberquant.valiant.utils.TestUtils;
import com.cyberquant.valiant.utils.TimeUtils;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;

/** 按交易日和行情时间同步回放历史 Bar。每个策略回调收到独立的行情对象。 */
@Slf4j
final class BarReplay {
    private final List<Strategy> strategies;
    private volatile LocalDateTime tradingDay;

    BarReplay(List<Strategy> strategies) {
        this.strategies = strategies;
    }

    TestAction begin(App owner) {
        tradingDay = null;
        TestUtils.updateTime(null);
        return TestAction.newRun(owner);
    }

    LocalDateTime tradingDay() {
        return tradingDay;
    }

    Map<String, List<Bar>> loadBars(AppConfig config) {
        String directory = config.replayDataPath();
        BarType barType = config.replayBarType();
        Map<String, List<Bar>> bars = FileUtils.loadAll(directory, barType);
        if (bars.isEmpty()) {
            throw new IllegalStateException("no " + barType + " bars could be loaded from " + directory);
        }
        return bars;
    }

    void loadContractsAndNotifyStrategies(Set<String> localSymbols) {
        try {
            TestUtils.fetchAndCacheContracts();
        } catch (Exception failure) {
            throw new IllegalStateException("failed to load replay contract specifications", failure);
        }
        for (String localSymbol : localSymbols) {
            String symbol = SymbolUtils.symbol(localSymbol);
            ContractUtils.put(TestUtils.getContract(symbol));
            for (Strategy strategy : strategies) {
                // getContract 从缓存的合约参数创建新对象，策略修改不会污染缓存或其他策略。
                strategy.onContract(TestUtils.getContract(symbol));
            }
        }
    }

    void run(Map<String, List<Bar>> barsBySymbol, Action action, BooleanSupplier stopRequested) {
        Map<BatchTime, List<Bar>> batches = new TreeMap<>(
            Comparator.comparing(BatchTime::tradingDay).thenComparing(BatchTime::time));
        Map<String, Bar> lastBars = new HashMap<>();
        for (List<Bar> series : barsBySymbol.values()) {
            for (Bar bar : series) {
                BatchTime key = new BatchTime(bar.getTradingDay(), bar.getTime());
                batches.computeIfAbsent(key, ignored -> new ArrayList<>()).add(bar);
                lastBars.merge(bar.getSymbol(), bar,
                    (left, right) -> left.getTime().isAfter(right.getTime()) ? left : right);
            }
        }
        for (var entry : batches.entrySet()) {
            if (stopRequested.getAsBoolean()) {
                return;
            }
            BatchTime key = entry.getKey();
            tradingDay = TimeUtils.parseDate(key.tradingDay());
            LoggingContext.updateTradingDay(key.tradingDay());
            TestUtils.updateTime(key.time());
            List<Bar> batch = entry.getValue();
            batch.sort(Comparator.comparing(Bar::getSymbol));
            dispatch(batch);
        }
        if (!stopRequested.getAsBoolean()) {
            closePositions(action, lastBars);
        }
    }

    private void dispatch(List<Bar> batch) {
        for (Strategy strategy : strategies) {
            for (Bar bar : batch) {
                try {
                    strategy.onBar(Bar.copyOf(bar));
                } catch (Throwable failure) {
                    log.error("event={} callback=onBar strategy={} symbol={} time={}",
                        LogEvents.STRATEGY_CALLBACK_FAILED, strategy.getClass().getName(), bar.getSymbol(),
                        bar.getTime(), failure);
                    throw new IllegalStateException("backtest strategy onBar callback failed", failure);
                }
            }
            try {
                strategy.onBatch(batch.stream().map(Bar::copyOf).toList());
            } catch (Throwable failure) {
                log.error("event={} callback=onBatch strategy={} barCount={}", LogEvents.STRATEGY_CALLBACK_FAILED,
                    strategy.getClass().getName(), batch.size(), failure);
                throw new IllegalStateException("backtest strategy onBatch callback failed", failure);
            }
        }
    }

    private static void closePositions(Action action, Map<String, Bar> lastBars) {
        for (Position position : action.queryPosition(null)) {
            Bar last = lastBars.get(position.getSymbol());
            if (last == null) {
                log.error("event={} symbol={} reason=missing-last-bar", LogEvents.BACKTEST_POSITION_CLOSE_FAILED,
                    position.getSymbol());
                return;
            }
            String localSymbol = SymbolUtils.localSymbol(position.getSymbol(), position.getExchange().name());
            action.close(localSymbol, last.getClose());
        }
    }

    private record BatchTime(String tradingDay, LocalDateTime time) {
    }
}
