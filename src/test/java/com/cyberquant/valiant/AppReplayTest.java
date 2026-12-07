package com.cyberquant.valiant;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.logging.LoggingContext;
import com.cyberquant.valiant.type.Bar;
import com.cyberquant.valiant.type.BarType;
import com.cyberquant.valiant.type.Exchange;
import com.cyberquant.valiant.type.Position;
import com.cyberquant.valiant.utils.TestUtils;
import org.junit.Test;
import org.slf4j.MDC;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class AppReplayTest {

    @Test
    public void appClearsPriorRoundBeforeLoadingReplayData() {
        JSONObject config = new JSONObject();
        config.put("pattern", "test");
        App app = App.useConfig("restart-clock", config);
        TestAction prior = TestAction.instance();
        LoggingContext.updateTradingDay("20260716");
        TestUtils.updateTime(LocalDateTime.of(2026, 7, 16, 15, 0));

        Thread.UncaughtExceptionHandler previousHandler = Thread.getDefaultUncaughtExceptionHandler();
        try {
            // 省略数据目录，让本轮停在加载 Bar 时。此时尚未读取合约或通知策略。
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, app::init);
            assertEquals("dataPath is empty", failure.getMessage());
            assertNotSame(prior, TestAction.instance());
            assertNull(app.tradingDay());
            assertNull(TestUtils.getTime());
            assertNull(MDC.get(LoggingContext.TRADING_DAY));
            LoggingContext.activateBase();
            assertNull(MDC.get(LoggingContext.TRADING_DAY));
        } finally {
            app.stop();
            Thread.setDefaultUncaughtExceptionHandler(previousHandler);
        }
    }

    @Test
    public void restartingAfterAnInterruptedRoundGetsFreshFundsPositionsIdsAndClock() {
        JSONObject config = new JSONObject();
        config.put("pattern", "test");
        config.put("initBalance", 1000);
        App app = App.useConfig("backtest-restart", config);
        AtomicBoolean interrupted = new AtomicBoolean();
        BarReplay replay = new BarReplay(List.of(new Strategy() {
            @Override
            public void onBar(Bar bar) {
                TestAction.instance().buyOpen("A609.CZCE", 10, 1);
                interrupted.set(true);
            }
        }));
        TestAction first = replay.begin(app);
        assertSame(first, TestAction.instance());
        config.put("initBalance", 2000);
        assertEquals(1000D, first.queryAccount().getBalance(), 0D);

        Bar bar = bar("A609");
        replay.run(Map.of("A609", List.of(bar)), first, interrupted::get);
        assertEquals(bar.getTime(), TestUtils.getTime());
        assertEquals(bar.getTime(), first.queryTrade(null, null, null).getFirst().getTime());
        assertEquals(1, first.queryPosition(null).getFirst().getVolume());

        TestAction second = replay.begin(app);
        assertNotSame(first, second);
        assertSame(second, TestAction.instance());
        assertNull(replay.tradingDay());
        assertNull(TestUtils.getTime());
        assertTrue(second.queryTrade(null, null, null).isEmpty());
        assertTrue(second.queryPosition(null).isEmpty());
        assertEquals(2000D, second.queryAccount().getBalance(), 0D);

        interrupted.set(false);
        replay.run(Map.of("A609", List.of(bar)), second, interrupted::get);
        assertEquals(List.of("TEST_1"), second.queryTrade(null, null, null).stream().map(t -> t.getTradeId()).toList());
        assertEquals(List.of("TEST_1"), first.queryTrade(null, null, null).stream().map(t -> t.getTradeId()).toList());
    }

    @Test
    public void replayBatchIsSortedAndIsolatedAcrossCallbacks() {
        List<Strategy> strategies = new ArrayList<>();
        BarReplay replay = new BarReplay(strategies);
        List<String> firstBatchSymbols = new ArrayList<>();
        List<String> secondBarSymbols = new ArrayList<>();
        strategies.add(new Strategy() {
            @Override
            public void onBar(Bar bar) {
                bar.setSymbol("mutated");
            }

            @Override
            public void onBatch(List<Bar> batch) {
                firstBatchSymbols.addAll(batch.stream().map(Bar::getSymbol).toList());
                assertThrows(UnsupportedOperationException.class, batch::clear);
                batch.getFirst().setSymbol("changed in batch");
            }
        });
        strategies.add(new Strategy() {
            @Override
            public void onBar(Bar bar) {
                secondBarSymbols.add(bar.getSymbol());
            }
        });

        Map<String, List<Bar>> bars = new LinkedHashMap<>();
        bars.put("B609", List.of(bar("B609")));
        bars.put("A609", List.of(bar("A609")));
        replay.run(bars, noPositions(), () -> false);

        assertEquals(List.of("A609", "B609"), firstBatchSymbols);
        assertEquals(List.of("A609", "B609"), secondBarSymbols);
    }

    @Test
    public void replayStopsBeforeBatchWhenOnBarFails() {
        List<Strategy> strategies = new ArrayList<>();
        BarReplay replay = new BarReplay(strategies);
        AtomicInteger batchCallbacks = new AtomicInteger();
        strategies.add(new Strategy() {
            @Override
            public void onBar(Bar bar) {
                throw new IllegalStateException("injected replay failure");
            }

            @Override
            public void onBatch(List<Bar> batch) {
                batchCallbacks.incrementAndGet();
            }
        });

        IllegalStateException failure = assertThrows(IllegalStateException.class,
            () -> replay.run(Map.of("A609", List.of(bar("A609"))), noPositions(), () -> false));
        assertEquals("injected replay failure", failure.getCause().getMessage());
        assertEquals(0, batchCallbacks.get());
    }

    @Test
    public void replayUsesExchangeTradingDayAndClosesAtEachSymbolsLastPrice() {
        List<Strategy> strategies = new ArrayList<>();
        BarReplay replay = new BarReplay(strategies);
        List<LocalDateTime> dates = new ArrayList<>();
        List<LocalDateTime> times = new ArrayList<>();
        strategies.add(new Strategy() {
            @Override
            public void onBatch(List<Bar> batch) {
                dates.add(replay.tradingDay());
                times.add(TestUtils.getTime());
                batch.forEach(bar -> bar.setClose(-1D));
            }
        });

        Bar day = bar("A609");
        day.setClose(10D);
        Bar night = bar("A609");
        night.setTradingDay("20260717");
        night.setTime(LocalDateTime.of(2026, 7, 16, 21, 0));
        night.setClose(12D);
        Bar other = bar("B609");
        other.setClose(20D);

        List<String> closed = new ArrayList<>();
        Action action = new Action() {
            @Override
            public List<Position> queryPosition(String localSymbol) {
                return List.of(position("A609"), position("B609"));
            }

            @Override
            public void close(String localSymbol, double price) {
                closed.add(localSymbol + "=" + price);
            }
        };

        replay.run(Map.of("A609", List.of(night, day), "B609", List.of(other)), action, () -> false);

        assertEquals(List.of(day.getTime().toLocalDate().atStartOfDay(),
            night.getTime().toLocalDate().plusDays(1).atStartOfDay()), dates);
        assertEquals(List.of(day.getTime(), night.getTime()), times);
        assertEquals(List.of("A609.CZCE=12.0", "B609.CZCE=20.0"), closed);
    }

    private static Action noPositions() {
        return new Action() {
            @Override
            public List<Position> queryPosition(String localSymbol) {
                return List.of();
            }
        };
    }

    private static Position position(String symbol) {
        Position position = new Position();
        position.setSymbol(symbol);
        position.setExchange(Exchange.CZCE);
        return position;
    }

    private static Bar bar(String symbol) {
        Bar bar = new Bar();
        bar.setTradingDay("20260716");
        bar.setSymbol(symbol);
        bar.setTime(LocalDateTime.of(2026, 7, 16, 10, 10));
        bar.setType(BarType.MINUTE);
        return bar;
    }
}
