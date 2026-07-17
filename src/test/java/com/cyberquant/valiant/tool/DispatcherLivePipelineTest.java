package com.cyberquant.valiant.tool;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.Strategy;
import com.cyberquant.valiant.type.Bar;
import com.cyberquant.valiant.type.BarType;
import com.cyberquant.valiant.type.Exchange;
import com.cyberquant.valiant.type.Tick;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DispatcherLivePipelineTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 7, 16, 10, 10);

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-07-16T02:10:00Z"),
        ZoneId.of("Asia/Shanghai"));

    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void minuteBarIsPersistedBeforeOrderedStrategyCallback() throws Exception {
        CountDownLatch minuteBarDelivered = new CountDownLatch(1);
        AtomicReference<Bar> delivered = new AtomicReference<>();
        Strategy strategy = new Strategy() {
            @Override
            public void onBar(Bar bar) {
                if (bar.getType() == BarType.MINUTE) {
                    delivered.set(Bar.copyOf(bar));
                    minuteBarDelivered.countDown();
                }
            }
        };
        java.nio.file.Path root = temporaryFolder.newFolder("minute-pipeline").toPath();
        Dispatcher dispatcher = initializedDispatcher(List.of(strategy), root);

        try {
            assertTrue(dispatcher.dispatchIfAccepted(tick(NOW.withSecond(1), 100D, 100)));
            assertTrue(dispatcher.dispatchIfAccepted(tick(NOW.withSecond(59), 105D, 110)));

            dispatcher.runMinuteBarCycle(NOW.plusMinutes(1));

            assertTrue(minuteBarDelivered.await(2, TimeUnit.SECONDS));
            Bar bar = delivered.get();
            assertEquals(NOW, bar.getTime());
            assertEquals(100D, bar.getOpen(), 0D);
            assertEquals(105D, bar.getClose(), 0D);
            assertEquals(10, bar.getVolume());
            assertEquals(bar, new MinuteBarStore(root.resolve("journal")).loadTradingDay("20260716")
                .get("FG609").getFirst());
        } finally {
            dispatcher.destroy();
        }
    }

    @Test
    public void cumulativeVolumeRegressionIsRejectedAndDegradesPipeline() throws Exception {
        Dispatcher dispatcher = initializedDispatcher(List.of(), temporaryFolder.newFolder("regression").toPath());
        try {
            assertTrue(dispatcher.dispatchIfAccepted(tick(NOW.minusSeconds(2), 100D, 100)));
            assertFalse(dispatcher.dispatchIfAccepted(tick(NOW.minusSeconds(1), 101D, 99)));

            assertFalse(dispatcher.isHealthy());
            assertEquals(1L, dispatcher.healthSnapshot().rejectedTicks());
        } finally {
            dispatcher.destroy();
        }
    }

    @Test
    public void eachStrategyReceivesIndependentTickSnapshot() throws Exception {
        CountDownLatch callbacks = new CountDownLatch(2);
        AtomicReference<Double> observedBySecond = new AtomicReference<>();
        Strategy mutatingStrategy = new Strategy() {
            @Override
            public void onTick(Tick tick) {
                tick.setLastPrice(-1D);
                callbacks.countDown();
            }
        };
        Strategy observingStrategy = new Strategy() {
            @Override
            public void onTick(Tick tick) {
                observedBySecond.set(tick.getLastPrice());
                callbacks.countDown();
            }
        };
        Dispatcher dispatcher = initializedDispatcher(List.of(mutatingStrategy, observingStrategy),
            temporaryFolder.newFolder("snapshots").toPath());

        try {
            assertTrue(dispatcher.dispatchIfAccepted(tick(NOW, 100D, 100)));
            assertTrue(callbacks.await(2, TimeUnit.SECONDS));
            assertEquals(100D, observedBySecond.get(), 0D);
        } finally {
            dispatcher.destroy();
        }
    }

    @Test
    public void unacknowledgedPersistedMinuteBarReplaysOnceThenAdvancesCheckpoint() throws Exception {
        java.nio.file.Path root = temporaryFolder.newFolder("replay").toPath();
        MinuteBarStore store = new MinuteBarStore(root.resolve("journal"));
        Bar persisted = MinuteBarStoreTest.bar("FG609", NOW.minusMinutes(1), 100D, 100);
        store.persistAll(List.of(persisted));
        AtomicInteger firstReplayCount = new AtomicInteger();
        CountDownLatch firstReplay = new CountDownLatch(1);
        Dispatcher first = initializedDispatcher(List.of(countingMinuteStrategy(firstReplayCount, firstReplay)), root);
        try {
            assertTrue(firstReplay.await(2, TimeUnit.SECONDS));
            awaitCheckpoint(store, persisted.getTime());
            assertEquals(1, firstReplayCount.get());
        } finally {
            first.destroy();
        }

        AtomicInteger secondReplayCount = new AtomicInteger();
        Dispatcher second = initializedDispatcher(List.of(countingMinuteStrategy(secondReplayCount,
            new CountDownLatch(1))), root);
        try {
            Thread.sleep(250L);
            assertEquals(0, secondReplayCount.get());
        } finally {
            second.destroy();
        }
    }

    @Test
    public void startupDiscoversPreviousTradingDayAndWaitsForReplayToDrain() throws Exception {
        java.nio.file.Path root = temporaryFolder.newFolder("cross-day-replay").toPath();
        MinuteBarStore store = new MinuteBarStore(root.resolve("journal"));
        Bar previousDay = MinuteBarStoreTest.bar("FG609", NOW.minusDays(1).minusMinutes(1), 100D, 100);
        previousDay.setTradingDay("20260715");
        store.persistAll(List.of(previousDay));
        CountDownLatch replayEntered = new CountDownLatch(1);
        CountDownLatch releaseReplay = new CountDownLatch(1);
        Strategy strategy = new Strategy() {
            @Override
            public void onBar(Bar bar) {
                if (bar.getType() == BarType.MINUTE && "20260715".equals(bar.getTradingDay())) {
                    replayEntered.countDown();
                    await(releaseReplay);
                }
            }
        };
        Dispatcher dispatcher = dispatcherForTest(List.of(strategy), root);
        ExecutorService initializer = Executors.newSingleThreadExecutor();
        java.util.concurrent.Future<?> initialized = initializer.submit(dispatcher::init);
        try {
            assertTrue(replayEntered.await(2, TimeUnit.SECONDS));
            assertFalse("init must not finish before persisted callbacks drain", initialized.isDone());
            assertFalse(dispatcher.isHealthy());

            releaseReplay.countDown();
            initialized.get(2, TimeUnit.SECONDS);
            assertEquals(previousDay.getTime(), store.loadCheckpoint("delivery-MINUTE-20260715").orElseThrow());
            assertTrue(dispatcher.isHealthy());
        } finally {
            releaseReplay.countDown();
            initializer.shutdownNow();
            dispatcher.destroy();
        }
    }

    @Test
    public void readyButUndeliveredDayBarBypassesCompletedRecoveryManifest() throws Exception {
        java.nio.file.Path root = temporaryFolder.newFolder("pending-day-replay").toPath();
        MinuteBarStore store = new MinuteBarStore(root.resolve("journal"));
        Bar previousDay = MinuteBarStoreTest.bar("FG609", NOW.minusDays(1).minusMinutes(1), 100D, 100);
        previousDay.setTradingDay("20260715");
        store.persistAll(List.of(previousDay));
        store.saveCheckpoint("delivery-MINUTE-20260715", previousDay.getTime());
        store.saveCheckpoint("recovered-20260715", previousDay.getTime());
        store.saveCheckpoint("ready-DAY-20260715", NOW.minusDays(1).withHour(15).withMinute(0));
        AtomicInteger deliveredDays = new AtomicInteger();
        Strategy strategy = new Strategy() {
            @Override
            public void onBar(Bar bar) {
                if (bar.getType() == BarType.DAY && "20260715".equals(bar.getTradingDay())) {
                    deliveredDays.incrementAndGet();
                }
            }
        };
        Dispatcher dispatcher = initializedDispatcher(List.of(strategy), root);
        try {
            assertEquals(1, deliveredDays.get());
            assertTrue(store.loadCheckpoint("delivery-DAY-20260715").isPresent());
        } finally {
            dispatcher.destroy();
        }
    }

    @Test
    public void midMinuteStartupDiscardsOnlyStartupWindowAndBlocksBarReadiness() throws Exception {
        Clock midMinuteClock = Clock.fixed(Instant.parse("2026-07-16T02:10:30Z"),
            ZoneId.of("Asia/Shanghai"));
        CountDownLatch completeMinute = new CountDownLatch(1);
        AtomicInteger deliveredMinutes = new AtomicInteger();
        Strategy strategy = new Strategy() {
            @Override
            public void onBar(Bar bar) {
                if (bar.getType() == BarType.MINUTE) {
                    deliveredMinutes.incrementAndGet();
                    completeMinute.countDown();
                }
            }
        };
        java.nio.file.Path root = temporaryFolder.newFolder("partial-startup").toPath();
        configureTradingDay();
        Dispatcher dispatcher = new Dispatcher(List.of(strategy), root, midMinuteClock);
        dispatcher.init();
        try {
            assertTrue(dispatcher.dispatchIfAccepted(tick(NOW.withSecond(30), 100D, 100)));
            assertTrue(dispatcher.dispatchIfAccepted(tick(NOW.withSecond(50), 101D, 105)));
            dispatcher.runMinuteBarCycle(NOW.plusMinutes(1));
            assertEquals(0, deliveredMinutes.get());
            assertFalse(dispatcher.isSymbolBarReady("FG609"));

            assertTrue(dispatcher.dispatchIfAccepted(tick(NOW.plusMinutes(1).withSecond(1), 102D, 105)));
            assertTrue(dispatcher.dispatchIfAccepted(tick(NOW.plusMinutes(1).withSecond(20), 103D, 110)));
            dispatcher.runMinuteBarCycle(NOW.plusMinutes(2));
            assertTrue(completeMinute.await(2, TimeUnit.SECONDS));
            assertEquals(1, deliveredMinutes.get());
            assertTrue(dispatcher.isSymbolBarReady("FG609"));
        } finally {
            dispatcher.destroy();
        }
    }

    @Test
    public void delayedMinuteCycleEmitsEachNaturalMinuteWithoutMerging() throws Exception {
        List<LocalDateTime> deliveredTimes = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        CountDownLatch delivered = new CountDownLatch(3);
        Strategy strategy = new Strategy() {
            @Override
            public void onBar(Bar bar) {
                if (bar.getType() == BarType.MINUTE) {
                    deliveredTimes.add(bar.getTime());
                    delivered.countDown();
                }
            }
        };
        LocalDateTime start = NOW;
        configureTradingDay();
        Dispatcher dispatcher = new Dispatcher(List.of(strategy), temporaryFolder.newFolder("delayed-cycle").toPath(),
            CLOCK, 300L);
        dispatcher.init();
        try {
            assertTrue(dispatcher.dispatchIfAccepted(tick(start.withSecond(1), 100D, 100)));
            assertTrue(dispatcher.dispatchIfAccepted(tick(start.withSecond(59), 101D, 110)));
            assertTrue(dispatcher.dispatchIfAccepted(tick(start.plusMinutes(1).withSecond(1), 102D, 110)));
            assertTrue(dispatcher.dispatchIfAccepted(tick(start.plusMinutes(1).withSecond(59), 103D, 120)));
            assertTrue(dispatcher.dispatchIfAccepted(tick(start.plusMinutes(2).withSecond(1), 104D, 120)));
            assertTrue(dispatcher.dispatchIfAccepted(tick(start.plusMinutes(2).withSecond(59), 105D, 130)));

            dispatcher.runMinuteBarCycle(start.plusMinutes(3).plusSeconds(10));

            assertTrue(delivered.await(2, TimeUnit.SECONDS));
            assertEquals(List.of(start, start.plusMinutes(1), start.plusMinutes(2)), deliveredTimes);
        } finally {
            dispatcher.destroy();
        }
    }

    private static Strategy countingMinuteStrategy(AtomicInteger counter, CountDownLatch latch) {
        return new Strategy() {
            @Override
            public void onBar(Bar bar) {
                if (bar.getType() == BarType.MINUTE) {
                    counter.incrementAndGet();
                    latch.countDown();
                }
            }
        };
    }

    private Dispatcher initializedDispatcher(List<Strategy> strategies, java.nio.file.Path root) throws Exception {
        Dispatcher dispatcher = dispatcherForTest(strategies, root);
        dispatcher.init();
        return dispatcher;
    }

    private Dispatcher dispatcherForTest(List<Strategy> strategies, java.nio.file.Path root) throws Exception {
        configureTradingDay();
        return new Dispatcher(strategies, root, CLOCK);
    }

    private static void configureTradingDay() throws Exception {
        JSONObject config = new JSONObject();
        config.put("pattern", "test");
        App app = App.useConfig("live-pipeline-test", config);
        Field tradingDay = App.class.getDeclaredField("tradingDay");
        tradingDay.setAccessible(true);
        tradingDay.set(app, NOW);
    }

    private static Tick tick(LocalDateTime time, double price, int volume) {
        return Tick.builder().tradingDay("20260716").time(time).symbol("FG609").exchange(Exchange.CZCE)
            .lastPrice(price).volume(volume).openInterest(100).build();
    }

    private static void awaitCheckpoint(MinuteBarStore store, LocalDateTime expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            if (store.loadCheckpoint("delivery-MINUTE-20260716").filter(expected::equals).isPresent()) {
                return;
            }
            Thread.sleep(10L);
        }
        throw new AssertionError("minute delivery checkpoint was not saved");
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
