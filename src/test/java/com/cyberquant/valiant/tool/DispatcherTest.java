package com.cyberquant.valiant.tool;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.Strategy;
import com.cyberquant.valiant.type.Bar;
import com.cyberquant.valiant.type.BarType;
import com.cyberquant.valiant.type.Exchange;
import com.cyberquant.valiant.type.Direction;
import com.cyberquant.valiant.type.Offset;
import com.cyberquant.valiant.type.Order;
import com.cyberquant.valiant.type.Tick;
import com.cyberquant.valiant.type.Trade;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DispatcherTest {

    @Test
    public void serialExecutorPreservesSubmissionOrder() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(4);
        Dispatcher.SerialExecutor serialExecutor = new Dispatcher.SerialExecutor(workers);
        List<Integer> order = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch completed = new CountDownLatch(100);

        try {
            for (int i = 0; i < 100; i++) {
                int sequence = i;
                serialExecutor.execute(() -> {
                    order.add(sequence);
                    completed.countDown();
                });
            }

            assertTrue(completed.await(3, TimeUnit.SECONDS));
            assertEquals(100, order.size());
            for (int i = 0; i < order.size(); i++) {
                assertEquals(i, order.get(i).intValue());
            }
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    public void batchCallsAllBarsBeforeOnBatch() throws Exception {
        List<String> callbacks = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch batchCalled = new CountDownLatch(1);
        Strategy strategy = new Strategy() {
            @Override
            public void onBar(Bar bar) {
                callbacks.add(bar.getSymbol());
            }

            @Override
            public void onBatch(List<Bar> batch) {
                callbacks.add("batch");
                batchCalled.countDown();
            }
        };
        Dispatcher dispatcher = dispatcherWithExecutor(List.of(strategy));

        try {
            dispatcher.dispatchBatch(List.of(bar("first", LocalDateTime.now()),
                    bar("second", LocalDateTime.now())));

            assertTrue(batchCalled.await(2, TimeUnit.SECONDS));
            assertEquals(List.of("first", "second", "batch"), callbacks);
        } finally {
            dispatcher.destroy();
        }
    }

    @Test
    public void tickAndBarCallbacksForSameStrategyDoNotOverlap() throws Exception {
        CountDownLatch tickEntered = new CountDownLatch(1);
        CountDownLatch releaseTick = new CountDownLatch(1);
        CountDownLatch barEntered = new CountDownLatch(1);
        Strategy strategy = new Strategy() {
            @Override
            public void onTick(Tick tick) {
                tickEntered.countDown();
                await(releaseTick);
            }

            @Override
            public void onBar(Bar bar) {
                barEntered.countDown();
            }
        };
        Dispatcher dispatcher = dispatcherWithExecutor(List.of(strategy));
        ExecutorService tickCaller = Executors.newSingleThreadExecutor();
        try {
            tickCaller.submit(() -> dispatcher.onTick(tick("FG509", LocalDateTime.now(), 100, 10)));

            assertTrue(tickEntered.await(1, TimeUnit.SECONDS));
            dispatcher.dispatchBatch(List.of(bar("FG509", LocalDateTime.now())));
            assertFalse(barEntered.await(200, TimeUnit.MILLISECONDS));

            releaseTick.countDown();
            assertTrue(barEntered.await(2, TimeUnit.SECONDS));
        } finally {
            releaseTick.countDown();
            tickCaller.shutdownNow();
            dispatcher.destroy();
        }
    }

    @Test
    public void tickOrderAndTradeUseSameStrategyFifo() throws Exception {
        List<String> callbacks = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch completed = new CountDownLatch(3);
        Strategy strategy = new Strategy() {
            @Override
            public void onTick(Tick tick) {
                callbacks.add("tick");
                completed.countDown();
            }

            @Override
            public void onOrder(Order order) {
                callbacks.add("order:" + order.getOrderRef());
                completed.countDown();
            }

            @Override
            public void onTrade(Trade trade) {
                callbacks.add("trade:" + trade.getTradeId());
                completed.countDown();
            }
        };
        Dispatcher dispatcher = dispatcherWithExecutor(List.of(strategy));
        try {
            dispatcher.dispatch(tick("FG509", LocalDateTime.now(), 100, 10));
            dispatcher.dispatch(Order.builder().orderRef("11").symbol("FG509").exchange(Exchange.CZCE)
                .direction(Direction.BUY).offset(Offset.OPEN).volume(1).build());
            dispatcher.dispatch(Trade.builder().orderRef("11").tradeId("T1").symbol("FG509")
                .exchange(Exchange.CZCE).direction(Direction.BUY).offset(Offset.OPEN).volume(1).build());

            assertTrue(completed.await(2, TimeUnit.SECONDS));
            assertEquals(List.of("tick", "order:11", "trade:T1"), callbacks);
        } finally {
            dispatcher.destroy();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void queuedStrategyCallbacksDoNotDelayTickIngestion() throws Exception {
        CountDownLatch firstTickEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstTick = new CountDownLatch(1);
        Strategy strategy = new Strategy() {
            @Override
            public void onTick(Tick tick) {
                firstTickEntered.countDown();
                await(releaseFirstTick);
            }
        };
        Dispatcher dispatcher = dispatcherWithExecutor(List.of(strategy));

        try {
            dispatcher.dispatch(tick("FG509", LocalDateTime.now(), 100, 10));
            assertTrue(firstTickEntered.await(1, TimeUnit.SECONDS));
            dispatcher.dispatch(tick("FG509", LocalDateTime.now(), 101, 11));

            assertEquals(2, recordedTicks(dispatcher, "FG509").size());
        } finally {
            releaseFirstTick.countDown();
            dispatcher.destroy();
        }
    }

    @Test
    public void serializedCtpDispatchKeepsRecordAndCallbackOrderConsistent() throws Exception {
        int tickCount = 100;
        List<Double> callbackPrices = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch callbacksCompleted = new CountDownLatch(tickCount);
        Strategy strategy = new Strategy() {
            @Override
            public void onTick(Tick tick) {
                callbackPrices.add(tick.getLastPrice());
                callbacksCompleted.countDown();
            }
        };
        Dispatcher dispatcher = dispatcherWithExecutor(List.of(strategy));
        LocalDateTime start = LocalDateTime.now();

        try {
            for (int i = 0; i < tickCount; i++) {
                double price = 100 + i;
                dispatcher.dispatch(tick("FG509", start.plusNanos(i), price, 10));
            }
            assertTrue(callbacksCompleted.await(3, TimeUnit.SECONDS));

            List<Double> recordedPrices = recordedTicks(dispatcher, "FG509").stream().map(Tick::getLastPrice)
                    .toList();
            assertEquals(recordedPrices, callbackPrices);
        } finally {
            dispatcher.destroy();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void fullCallbackQueueRejectsTickBeforeRecordingIt() throws Exception {
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CountDownLatch releaseCallback = new CountDownLatch(1);
        Strategy strategy = new Strategy() {
            @Override
            public void onTick(Tick tick) {
                callbackEntered.countDown();
                await(releaseCallback);
            }
        };
        Dispatcher dispatcher = dispatcherWithExecutor(List.of(strategy));

        try {
            dispatcher.dispatch(tick("FG509", LocalDateTime.now(), 100, 10));
            assertTrue(callbackEntered.await(1, TimeUnit.SECONDS));
            for (int i = 1; i < 10_000; i++) {
                dispatcher.dispatch(tick("FG509", LocalDateTime.now(), 100 + i, 10));
            }

            int recordedBeforeRejection = recordedTicks(dispatcher, "FG509").size();
            try {
                dispatcher.dispatch(tick("FG509", LocalDateTime.now(), 20_000, 10));
            } catch (RejectedExecutionException expected) {
                assertEquals(10_000, recordedBeforeRejection);
                assertEquals(recordedBeforeRejection, recordedTicks(dispatcher, "FG509").size());
                return;
            }
            throw new AssertionError("a full callback queue must reject the tick");
        } finally {
            releaseCallback.countDown();
            dispatcher.destroy();
        }
    }

    @Test
    public void destroyTerminatesBarScheduler() throws Exception {
        JSONObject config = new JSONObject();
        config.put("pattern", "test");
        App app = App.useConfig("bar-scheduler-test", config);
        Field tradingDayField = App.class.getDeclaredField("tradingDay");
        tradingDayField.setAccessible(true);
        tradingDayField.set(app, LocalDateTime.now());
        Dispatcher dispatcher = new Dispatcher(List.of());
        dispatcher.init();

        Field schedulerField = Dispatcher.class.getDeclaredField("barScheduler");
        schedulerField.setAccessible(true);
        ScheduledExecutorService scheduler = (ScheduledExecutorService) schedulerField.get(dispatcher);

        dispatcher.destroy();

        assertTrue(scheduler.isShutdown());
        assertTrue(scheduler.isTerminated());
    }

    @Test
    public void repeatedDestroyDoesNotCompletePendingTerminationEarly() throws Exception {
        Dispatcher dispatcher = dispatcher(List.of());
        Field watcherField = Dispatcher.class.getDeclaredField("terminationWatcherStarted");
        watcherField.setAccessible(true);
        watcherField.set(dispatcher, true);

        try {
            dispatcher.destroy();
            throw new AssertionError("repeated destroy must preserve pending termination state");
        } catch (IllegalStateException expected) {
            assertFalse(dispatcher.terminationFuture().isDone());
        }
    }

    @Test
    public void minuteBarUsesCompletedMinuteTimestampAndTickValues() {
        Dispatcher dispatcher = dispatcher(List.of());
        LocalDateTime minute = LocalDateTime.of(2026, 7, 16, 10, 59);
        Tick first = tick("FG509", minute.withSecond(1), 100, 10);
        first.setPrevVolume(7);
        first.setPrevTurnover(7_000D);
        first.setTurnover(10_000D);
        first.setPrevOpenInterest(90);
        first.setOpenInterest(100);
        Tick last = tick("FG509", minute.withSecond(59), 105, 15);
        last.setTurnover(16_500D);
        last.setOpenInterest(103);

        Bar bar = dispatcher.buildBar(List.of(first, last), minute);

        assertEquals(minute, bar.getTime());
        assertEquals(BarType.MINUTE, bar.getType());
        assertEquals(100.0, bar.getOpen(), 0.0);
        assertEquals(105.0, bar.getClose(), 0.0);
        assertEquals(8, bar.getVolume());
        assertEquals(9_500D, bar.getTurnover(), 0D);
        assertEquals(16_500D, bar.getCumulativeTurnover(), 0D);
        assertEquals(13, bar.getNewOpenInterest());
    }

    @Test
    public void fiveMinuteWindowIncludesStartAndExcludesEnd() {
        LocalDateTime start = LocalDateTime.of(2026, 7, 16, 10, 0);
        LocalDateTime end = start.plusMinutes(5);
        List<Bar> bars = List.of(bar("at-start", start), bar("inside", start.plusMinutes(4)),
                bar("at-end", end));

        List<Bar> selected = Dispatcher.barsInWindow(bars, start, end);

        assertEquals(List.of("at-start", "inside"), selected.stream().map(Bar::getSymbol).toList());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void legacyRestoredBarDoesNotOverrideFreshTickTurnoverBaseline() throws Exception {
        Dispatcher dispatcher = dispatcher(List.of());
        LocalDateTime minute = LocalDateTime.of(2026, 7, 16, 11, 0);
        Bar legacy = bar("FG509", minute.minusMinutes(1));
        legacy.setTradingDay("20260716");
        legacy.setCumulativeTurnover(0D);
        legacy.setTurnoverAvailable(false);
        Field field = Dispatcher.class.getDeclaredField("lastMBarMap");
        field.setAccessible(true);
        ((Map<String, Bar>) field.get(dispatcher)).put("FG509", legacy);
        Tick first = tick("FG509", minute.withSecond(1), 100D, 10);
        first.setPrevVolume(7);
        first.setPrevTurnover(7_000D);
        first.setPrevOpenInterest(90);
        first.setTurnover(10_000D);
        Tick last = tick("FG509", minute.withSecond(59), 101D, 15);
        last.setTurnover(16_500D);

        Bar result = dispatcher.buildBar(List.of(first, last), minute);

        assertEquals(9_500D, result.getTurnover(), 0D);
        assertTrue(result.isTurnoverAvailable());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void cumulativeTurnoverResetBuildsTheCurrentMinuteInsteadOfFailingThePipeline() throws Exception {
        Dispatcher dispatcher = dispatcher(List.of());
        LocalDateTime minute = LocalDateTime.of(2026, 7, 16, 11, 1);
        Bar previous = bar("SH610", minute.minusMinutes(1));
        previous.setTradingDay("20260716");
        previous.setCumulativeTurnover(10_000D);
        previous.setTurnoverAvailable(true);
        Field field = Dispatcher.class.getDeclaredField("lastMBarMap");
        field.setAccessible(true);
        ((Map<String, Bar>) field.get(dispatcher)).put("SH610", previous);
        Tick first = tick("SH610", minute.withSecond(1), 100D, 10);
        first.setTurnover(100D);
        Tick last = tick("SH610", minute.withSecond(59), 101D, 15);
        last.setTurnover(125D);

        Bar result = dispatcher.buildBar(List.of(first, last), minute);

        assertEquals(25D, result.getTurnover(), 0D);
        assertTrue(result.isTurnoverAvailable());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void aggregateCursorIgnoresNullRestoredBars() throws Exception {
        Dispatcher dispatcher = dispatcher(List.of());
        LocalDateTime minute = LocalDateTime.of(2026, 7, 16, 11, 5);
        Bar restored = bar("FG509", minute);
        restored.setTradingDay("20260716");
        Field field = Dispatcher.class.getDeclaredField("minuteBarsBySymbol");
        field.setAccessible(true);
        Map<String, List<Bar>> barsBySymbol = (Map<String, List<Bar>>) field.get(dispatcher);
        List<Bar> bars = new ArrayList<>();
        bars.add(null);
        bars.add(restored);
        barsBySymbol.put("FG509", bars);
        Method earliest = Dispatcher.class.getDeclaredMethod("earliestMinuteStart", int.class, String.class);
        earliest.setAccessible(true);

        assertEquals(minute, earliest.invoke(dispatcher, 5, "20260716"));
    }

    private static Dispatcher dispatcherWithExecutor(List<Strategy> strategies) throws Exception {
        Dispatcher dispatcher = dispatcher(strategies);
        Field executorField = Dispatcher.class.getDeclaredField("dispatchExecutor");
        executorField.setAccessible(true);
        executorField.set(dispatcher, Executors.newFixedThreadPool(2));
        Field initField = Dispatcher.class.getDeclaredField("init");
        initField.setAccessible(true);
        initField.set(dispatcher, true);
        markTradingDayRecovered(dispatcher, "20260716");
        return dispatcher;
    }

    @SuppressWarnings("unchecked")
    private static void markTradingDayRecovered(Dispatcher dispatcher, String tradingDay) throws Exception {
        for (String fieldName : List.of("restoredTradingDays", "recoveredDeliveryTradingDays")) {
            Field field = Dispatcher.class.getDeclaredField(fieldName);
            field.setAccessible(true);
            ((java.util.Set<String>) field.get(dispatcher)).add(tradingDay);
        }
        Field activeTradingDay = Dispatcher.class.getDeclaredField("activeTradingDay");
        activeTradingDay.setAccessible(true);
        activeTradingDay.set(dispatcher, tradingDay);
    }

    @SuppressWarnings("unchecked")
    private static List<Tick> recordedTicks(Dispatcher dispatcher, String symbol) throws Exception {
        Field windowsField = Dispatcher.class.getDeclaredField("tickWindows");
        windowsField.setAccessible(true);
        Map<?, java.util.NavigableMap<LocalDateTime, List<Tick>>> windows =
                (Map<?, java.util.NavigableMap<LocalDateTime, List<Tick>>>) windowsField.get(dispatcher);
        return windows.values().stream().flatMap(window -> window.values().stream()).flatMap(List::stream)
                .filter(tick -> symbol.equals(tick.getSymbol())).toList();
    }

    private static Dispatcher dispatcher(List<Strategy> strategies) {
        JSONObject config = new JSONObject();
        config.put("pattern", "dispatcher-test");
        App.useConfig("dispatcher-test", config);
        return new Dispatcher(strategies);
    }

    private static Tick tick(String symbol, LocalDateTime time, double price, int volume) {
        return Tick.builder()
                .tradingDay("20260716")
                .time(time)
                .symbol(symbol)
                .exchange(Exchange.CZCE)
                .lastPrice(price)
                .volume(volume)
                .build();
    }

    private static Bar bar(String symbol, LocalDateTime time) {
        Bar bar = new Bar();
        bar.setSymbol(symbol);
        bar.setTime(time);
        bar.setType(BarType.MINUTE);
        return bar;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
