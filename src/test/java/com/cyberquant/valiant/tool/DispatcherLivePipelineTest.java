package com.cyberquant.valiant.tool;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.Strategy;
import com.cyberquant.valiant.adapter.MdApi;
import com.cyberquant.valiant.type.Bar;
import com.cyberquant.valiant.type.BarType;
import com.cyberquant.valiant.type.Contract;
import com.cyberquant.valiant.type.Exchange;
import com.cyberquant.valiant.type.Tick;
import com.cyberquant.valiant.utils.ContractUtils;
import com.cyberquant.valiant.utils.TimeUtils;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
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
    public void mdDispatcherUsesItsOwningAppAfterAnotherAppIsConfigured() throws Exception {
        LocalDateTime now = LocalDateTime.now();
        String tradingDay = TimeUtils.formatDate(now);
        App owner = App.useConfig("dispatcher-owner", JSONObject.of("marketDataMaxTickAgeSeconds", 600));
        AtomicInteger first = new AtomicInteger();
        AtomicInteger second = new AtomicInteger();
        CountDownLatch delivered = new CountDownLatch(2);
        owner.addStrategy(countingMinuteStrategy(first, delivered));
        owner.addStrategy(countingMinuteStrategy(second, delivered));
        MdApi md = new MdApi(owner) {
            @Override
            public String getTradingDay() {
                return tradingDay;
            }
        };
        Field appMd = App.class.getDeclaredField("mdApi");
        appMd.setAccessible(true);
        appMd.set(owner, md);
        App.useConfig("dispatcher-other", JSONObject.of("marketDataMaxTickAgeSeconds", 1));

        Path home = temporaryFolder.newFolder("home").toPath();
        Path journal = home.resolve(".valiant/dispatcher-owner/data/mBar/journal");
        Bar stored = BarFilesTest.bar("FG609", now.minusMinutes(4).withSecond(0).withNano(0), 100D, 10);
        stored.setTradingDay(tradingDay);
        new BarFiles(journal).writeMinutes(List.of(stored));
        String previousHome = System.setProperty("user.home", home.toString());
        try {
            md.startDispatch();
        } finally {
            System.setProperty("user.home", previousHome);
        }
        try {
            assertTrue(delivered.await(2, TimeUnit.SECONDS));
            assertEquals(1, first.get());
            assertEquals(1, second.get());
            Field mdDispatcher = MdApi.class.getDeclaredField("dispatcher");
            mdDispatcher.setAccessible(true);
            Dispatcher dispatcher = (Dispatcher) mdDispatcher.get(md);
            assertTrue(dispatcher.isSymbolBarReady("FG609"));
            Tick tick = tick(now.minusSeconds(90), 101D, 20);
            tick.setTradingDay(tradingDay);
            assertTrue(dispatcher.dispatchIfAccepted(tick));
        } finally {
            md.destroy();
        }
    }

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
            assertTrue(dispatcher.dispatchIfAccepted(tick(NOW.withSecond(1), 100D, 0)));
            assertTrue(dispatcher.dispatchIfAccepted(tick(NOW.withSecond(59), 105D, 10)));

            dispatcher.runMinuteBarCycle(NOW.plusMinutes(1));

            assertTrue(minuteBarDelivered.await(2, TimeUnit.SECONDS));
            Bar bar = delivered.get();
            assertEquals(NOW, bar.getTime());
            assertEquals(100D, bar.getOpen(), 0D);
            assertEquals(105D, bar.getClose(), 0D);
            assertEquals(10, bar.getVolume());
            assertEquals(bar, new BarFiles(root.resolve("journal")).readMinutes("20260716")
                .get("FG609").getFirst());
        } finally {
            dispatcher.destroy();
        }
    }

    @Test
    public void failedMinuteWriteSkipsStrategyCallbacksAndCheckpoint() throws Exception {
        Path root = temporaryFolder.newFolder().toPath();
        AtomicInteger received = new AtomicInteger();
        Strategy strategy = new Strategy() {
            @Override
            public void onBar(Bar bar) {
                received.incrementAndGet();
            }
        };
        Dispatcher dispatcher = initializedDispatcher(List.of(strategy), root);
        try {
            // 批次目录的位置已被普通文件占用，触发真实写入失败。
            Path day = Files.createDirectories(root.resolve("journal/20260716"));
            Files.createFile(day.resolve("batches"));
            assertTrue(dispatcher.dispatchIfAccepted(tick(NOW.withSecond(1), 100D, 0)));
            assertTrue(dispatcher.dispatchIfAccepted(tick(NOW.withSecond(59), 105D, 10)));
            dispatcher.runMinuteBarCycle(NOW.plusMinutes(1));
            assertFalse(dispatcher.isHealthy());
        } finally {
            dispatcher.destroy();
        }
        assertEquals(0, received.get());
        assertFalse(Files.exists(root.resolve("journal/checkpoints/delivery-MINUTE-20260716.checkpoint")));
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
    public void unacknowledgedMinuteIsRedeliveredUntilCheckpointAdvances() throws Exception {
        java.nio.file.Path root = temporaryFolder.newFolder("redelivery").toPath();
        BarFiles files = new BarFiles(root.resolve("journal"));
        Bar persisted = BarFilesTest.bar("FG609", NOW.minusMinutes(1), 100D, 100);
        files.writeMinutes(List.of(persisted));
        AtomicInteger firstDeliveryCount = new AtomicInteger();
        CountDownLatch firstDelivery = new CountDownLatch(1);
        Dispatcher first = initializedDispatcher(List.of(countingMinuteStrategy(firstDeliveryCount, firstDelivery)), root);
        try {
            assertTrue(firstDelivery.await(2, TimeUnit.SECONDS));
            awaitCheckpoint(files, persisted.getTime());
            assertEquals(1, firstDeliveryCount.get());
        } finally {
            first.destroy();
        }

        AtomicInteger secondDeliveryCount = new AtomicInteger();
        Dispatcher second = initializedDispatcher(List.of(countingMinuteStrategy(secondDeliveryCount,
            new CountDownLatch(1))), root);
        try {
            Thread.sleep(250L);
            assertEquals(0, secondDeliveryCount.get());
        } finally {
            second.destroy();
        }
    }

    @Test
    public void startupDiscoversPreviousTradingDayAndWaitsForRedeliveryToDrain() throws Exception {
        java.nio.file.Path root = temporaryFolder.newFolder("cross-day-redelivery").toPath();
        BarFiles files = new BarFiles(root.resolve("journal"));
        Bar previousDay = BarFilesTest.bar("FG609", NOW.minusDays(1).minusMinutes(1), 100D, 100);
        previousDay.setTradingDay("20260715");
        files.writeMinutes(List.of(previousDay));
        CountDownLatch deliveryEntered = new CountDownLatch(1);
        CountDownLatch releaseDelivery = new CountDownLatch(1);
        Strategy strategy = new Strategy() {
            @Override
            public void onBar(Bar bar) {
                if (bar.getType() == BarType.MINUTE && "20260715".equals(bar.getTradingDay())) {
                    deliveryEntered.countDown();
                    await(releaseDelivery);
                }
            }
        };
        Dispatcher dispatcher = dispatcherForTest(List.of(strategy), root);
        ExecutorService initializer = Executors.newSingleThreadExecutor();
        java.util.concurrent.Future<?> initialized = initializer.submit(dispatcher::init);
        try {
            assertTrue(deliveryEntered.await(2, TimeUnit.SECONDS));
            assertFalse("init must not finish before persisted callbacks drain", initialized.isDone());
            assertFalse(dispatcher.isHealthy());

            releaseDelivery.countDown();
            initialized.get(2, TimeUnit.SECONDS);
            assertEquals(previousDay.getTime(), files.loadCheckpoint("delivery-MINUTE-20260715").orElseThrow());
            assertTrue(dispatcher.isHealthy());
        } finally {
            releaseDelivery.countDown();
            initializer.shutdownNow();
            dispatcher.destroy();
        }
    }

    @Test
    public void readyButUndeliveredDayBarBypassesCompletedRecoveryManifest() throws Exception {
        java.nio.file.Path root = temporaryFolder.newFolder("pending-day-redelivery").toPath();
        BarFiles files = new BarFiles(root.resolve("journal"));
        Bar previousDay = BarFilesTest.bar("FG609", NOW.minusDays(1).minusMinutes(1), 100D, 100);
        previousDay.setTradingDay("20260715");
        files.writeMinutes(List.of(previousDay));
        files.saveCheckpoint("delivery-MINUTE-20260715", previousDay.getTime());
        files.saveCheckpoint("recovered-20260715", previousDay.getTime());
        files.saveCheckpoint("ready-DAY-20260715-FG609", NOW.minusDays(1).withHour(15).withMinute(0));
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
            assertTrue(files.loadCheckpoint("delivery-DAY-20260715-FG609").isPresent());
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
        Dispatcher dispatcher = new Dispatcher(List.of(strategy), root, midMinuteClock);
        dispatcher.prepareTradingDay("20260716");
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
        Dispatcher dispatcher = new Dispatcher(List.of(strategy), temporaryFolder.newFolder("delayed-cycle").toPath(),
            CLOCK, 300L);
        dispatcher.prepareTradingDay("20260716");
        dispatcher.init();
        try {
            assertTrue(dispatcher.dispatchIfAccepted(tick(start.withSecond(1), 100D, 0)));
            assertTrue(dispatcher.dispatchIfAccepted(tick(start.withSecond(59), 101D, 10)));
            assertTrue(dispatcher.dispatchIfAccepted(tick(start.plusMinutes(1).withSecond(1), 102D, 10)));
            assertTrue(dispatcher.dispatchIfAccepted(tick(start.plusMinutes(1).withSecond(59), 103D, 20)));
            assertTrue(dispatcher.dispatchIfAccepted(tick(start.plusMinutes(2).withSecond(1), 104D, 20)));
            assertTrue(dispatcher.dispatchIfAccepted(tick(start.plusMinutes(2).withSecond(59), 105D, 30)));

            dispatcher.runMinuteBarCycle(start.plusMinutes(3).plusSeconds(10));

            assertTrue(delivered.await(2, TimeUnit.SECONDS));
            assertEquals(List.of(start, start.plusMinutes(1), start.plusMinutes(2)), deliveredTimes);
        } finally {
            dispatcher.destroy();
        }
    }

    @Test
    public void failedEarlierMinuteCannotBeSkippedByLaterCheckpoint() throws Exception {
        AtomicInteger minuteCallbacks = new AtomicInteger();
        AtomicInteger batchCallbacks = new AtomicInteger();
        CountDownLatch failureObserved = new CountDownLatch(1);
        Strategy strategy = new Strategy() {
            @Override
            public void onBar(Bar bar) {
                if (bar.getType() != BarType.MINUTE) {
                    return;
                }
                if (minuteCallbacks.incrementAndGet() == 1) {
                    failureObserved.countDown();
                    throw new IllegalStateException("injected first-minute failure");
                }
            }

            @Override
            public void onBatch(List<Bar> batch) {
                batchCallbacks.incrementAndGet();
            }
        };
        java.nio.file.Path root = temporaryFolder.newFolder("failed-checkpoint").toPath();
        Dispatcher dispatcher = new Dispatcher(List.of(strategy), root, CLOCK, 300L);
        dispatcher.prepareTradingDay("20260716");
        dispatcher.init();
        BarFiles files = new BarFiles(root.resolve("journal"));
        try {
            assertTrue(dispatcher.dispatchIfAccepted(tick(NOW.withSecond(1), 100D, 0)));
            assertTrue(dispatcher.dispatchIfAccepted(tick(NOW.withSecond(59), 101D, 10)));
            assertTrue(dispatcher.dispatchIfAccepted(tick(NOW.plusMinutes(1).withSecond(1), 102D, 10)));
            assertTrue(dispatcher.dispatchIfAccepted(tick(NOW.plusMinutes(1).withSecond(59), 103D, 20)));

            dispatcher.runMinuteBarCycle(NOW.plusMinutes(2));

            assertTrue(failureObserved.await(2, TimeUnit.SECONDS));
            assertFalse(dispatcher.isHealthy());
            assertEquals(1, minuteCallbacks.get());
            assertEquals(0, batchCallbacks.get());
            assertTrue(files.loadCheckpoint("delivery-MINUTE-20260716").isEmpty());
        } finally {
            dispatcher.destroy();
        }
    }

    @Test
    public void delayedMultiSymbolCycleDeliversOneSortedBatchPerMinute() throws Exception {
        List<List<String>> batches = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        CountDownLatch delivered = new CountDownLatch(2);
        Strategy strategy = new Strategy() {
            @Override
            public void onBatch(List<Bar> batch) {
                if (batch.getFirst().getType() == BarType.MINUTE) {
                    batches.add(batch.stream().map(bar -> bar.getTime() + "|" + bar.getSymbol()).toList());
                    delivered.countDown();
                }
            }
        };
        Dispatcher dispatcher = new Dispatcher(List.of(strategy), temporaryFolder.newFolder("sorted-batch").toPath(),
            CLOCK, 300L);
        dispatcher.prepareTradingDay("20260716");
        dispatcher.init();
        try {
            for (String symbol : List.of("B609", "A609")) {
                assertTrue(dispatcher.dispatchIfAccepted(tick(symbol, NOW.withSecond(1), 100D, 0)));
                assertTrue(dispatcher.dispatchIfAccepted(tick(symbol, NOW.withSecond(59), 101D, 10)));
                assertTrue(dispatcher.dispatchIfAccepted(tick(symbol, NOW.plusMinutes(1).withSecond(1), 102D, 10)));
                assertTrue(dispatcher.dispatchIfAccepted(tick(symbol, NOW.plusMinutes(1).withSecond(59), 103D, 20)));
            }

            dispatcher.runMinuteBarCycle(NOW.plusMinutes(2));

            assertTrue(delivered.await(2, TimeUnit.SECONDS));
            assertEquals(List.of(
                List.of(NOW + "|A609", NOW + "|B609"),
                List.of(NOW.plusMinutes(1) + "|A609", NOW.plusMinutes(1) + "|B609")), batches);
        } finally {
            dispatcher.destroy();
        }
    }

    @Test
    public void knownZeroBaselineProducesCorrectNextMinuteVolume() throws Exception {
        Clock midMinuteClock = Clock.fixed(Instant.parse("2026-07-16T02:10:30Z"), ZoneId.of("Asia/Shanghai"));
        AtomicReference<Bar> delivered = new AtomicReference<>();
        CountDownLatch completed = new CountDownLatch(1);
        Strategy strategy = new Strategy() {
            @Override
            public void onBar(Bar bar) {
                if (bar.getType() == BarType.MINUTE) {
                    delivered.set(Bar.copyOf(bar));
                    completed.countDown();
                }
            }
        };
        Dispatcher dispatcher = new Dispatcher(List.of(strategy), temporaryFolder.newFolder("zero-baseline").toPath(),
            midMinuteClock, 300L);
        dispatcher.prepareTradingDay("20260716");
        dispatcher.init();
        try {
            assertTrue(dispatcher.dispatchIfAccepted(tick(NOW.withSecond(30), 100D, 0)));
            dispatcher.runMinuteBarCycle(NOW.plusMinutes(1));
            assertTrue(dispatcher.dispatchIfAccepted(tick(NOW.plusMinutes(1).withSecond(1), 101D, 0)));
            assertTrue(dispatcher.dispatchIfAccepted(tick(NOW.plusMinutes(1).withSecond(59), 102D, 5)));

            dispatcher.runMinuteBarCycle(NOW.plusMinutes(2));

            assertTrue(completed.await(2, TimeUnit.SECONDS));
            assertEquals(5, delivered.get().getVolume());
        } finally {
            dispatcher.destroy();
        }
    }

    @Test
    public void serializedCtpStreamRejectsBackwardEventTime() throws Exception {
        Clock midMinuteClock = Clock.fixed(Instant.parse("2026-07-16T02:10:30Z"), ZoneId.of("Asia/Shanghai"));
        Dispatcher dispatcher = new Dispatcher(List.of(), temporaryFolder.newFolder("ordered-ctp-stream").toPath(),
            midMinuteClock, 300L);
        dispatcher.prepareTradingDay("20260716");
        dispatcher.init();
        try {
            assertTrue(dispatcher.dispatchIfAccepted(tick(NOW.plusMinutes(1).withSecond(50), 103D, 120)));
            assertFalse(dispatcher.dispatchIfAccepted(tick(NOW.plusMinutes(1).withSecond(10), 101D, 110)));

            assertFalse(dispatcher.isHealthy());
            assertEquals(1L, dispatcher.healthSnapshot().rejectedTicks());
        } finally {
            dispatcher.destroy();
        }
    }

    @Test
    public void tradingDaySwitchEvictsCompletedSeriesState() throws Exception {
        Dispatcher dispatcher = initializedDispatcher(List.of(),
            temporaryFolder.newFolder("trading-day-state-eviction").toPath());
        try {
            assertTrue(dispatcher.dispatchIfAccepted(tick(NOW.withSecond(1), 100D, 0)));
            dispatcher.runMinuteBarCycle(NOW.plusMinutes(1));
            assertEquals(1, mapSize(dispatcher, "lastAcceptedTicks"));
            assertEquals(1, mapSize(dispatcher, "symbolLocks"));

            dispatcher.prepareTradingDay("20260717");

            assertEquals(0, mapSize(dispatcher, "lastAcceptedTicks"));
            assertEquals(0, mapSize(dispatcher, "symbolLocks"));
        } finally {
            dispatcher.destroy();
        }
    }

    @Test
    public void positivePriceBelowOneIsAccepted() throws Exception {
        Dispatcher dispatcher = initializedDispatcher(List.of(), temporaryFolder.newFolder("sub-unit-price").toPath());
        try {
            assertTrue(dispatcher.dispatchIfAccepted(tick("OPT609", NOW, 0.2D, 0)));
        } finally {
            dispatcher.destroy();
        }
    }

    @Test
    public void cffexTreasuryDayBarWaitsUntilFifteenFifteen() throws Exception {
        String symbol = "T9912";
        Clock fifteenHundred = Clock.fixed(Instant.parse("2026-07-16T07:00:00Z"), ZoneId.of("Asia/Shanghai"));
        java.nio.file.Path root = temporaryFolder.newFolder("treasury-close").toPath();
        BarFiles files = new BarFiles(root.resolve("journal"));
        Bar minute = BarFilesTest.bar(symbol, LocalDateTime.of(2026, 7, 16, 14, 59), 100D, 10);
        minute.setExchange(Exchange.CFFEX);
        files.writeMinutes(List.of(minute));
        files.saveCheckpoint("delivery-MINUTE-20260716", minute.getTime());
        ContractUtils.put(Contract.builder().symbol(symbol).exchange(Exchange.CFFEX)
            .expireDate(LocalDateTime.of(2099, 12, 10, 0, 0)).build());
        AtomicInteger deliveredDays = new AtomicInteger();
        CountDownLatch delivered = new CountDownLatch(1);
        Strategy strategy = new Strategy() {
            @Override
            public void onBar(Bar bar) {
                if (bar.getType() == BarType.DAY) {
                    deliveredDays.incrementAndGet();
                    delivered.countDown();
                }
            }
        };
        Dispatcher dispatcher = new Dispatcher(List.of(strategy), root, fifteenHundred, 3600L);
        dispatcher.prepareTradingDay("20260716");
        dispatcher.init();
        try {
            assertEquals(0, deliveredDays.get());

            dispatcher.runMinuteBarCycle(LocalDateTime.of(2026, 7, 16, 15, 15));

            assertTrue(delivered.await(2, TimeUnit.SECONDS));
            assertEquals(1, deliveredDays.get());
        } finally {
            dispatcher.destroy();
        }
    }

    @Test
    public void persistedReadinessCutoffControlsRecoveryContent() throws Exception {
        Clock afterPersistedCutoff = Clock.fixed(Instant.parse("2026-07-16T06:30:00Z"),
            ZoneId.of("Asia/Shanghai"));
        java.nio.file.Path root = temporaryFolder.newFolder("persisted-cutoff").toPath();
        BarFiles files = new BarFiles(root.resolve("journal"));
        Bar included = BarFilesTest.bar("FG609", LocalDateTime.of(2026, 7, 16, 13, 59), 100D, 10);
        Bar excluded = BarFilesTest.bar("FG609", LocalDateTime.of(2026, 7, 16, 14, 1), 101D, 20);
        files.writeMinutes(List.of(included, excluded));
        files.saveCheckpoint("delivery-MINUTE-20260716", excluded.getTime());
        files.saveCheckpoint("ready-DAY-20260716-FG609", LocalDateTime.of(2026, 7, 16, 14, 0));
        AtomicReference<Bar> deliveredDay = new AtomicReference<>();
        Strategy strategy = new Strategy() {
            @Override
            public void onBar(Bar bar) {
                if (bar.getType() == BarType.DAY) {
                    deliveredDay.set(Bar.copyOf(bar));
                }
            }
        };
        Dispatcher dispatcher = new Dispatcher(List.of(strategy), root, afterPersistedCutoff);
        dispatcher.prepareTradingDay("20260716");
        dispatcher.init();
        try {
            assertEquals(100D, deliveredDay.get().getClose(), 0D);
            assertTrue(files.loadCheckpoint("delivery-DAY-20260716-FG609").isPresent());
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
        Dispatcher dispatcher = new Dispatcher(strategies, root, CLOCK);
        dispatcher.prepareTradingDay("20260716");
        return dispatcher;
    }

    private static int mapSize(Dispatcher dispatcher, String fieldName) throws Exception {
        Field field = Dispatcher.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        return ((java.util.Map<?, ?>) field.get(dispatcher)).size();
    }

    private static Tick tick(LocalDateTime time, double price, int volume) {
        return tick("FG609", time, price, volume);
    }

    private static Tick tick(String symbol, LocalDateTime time, double price, int volume) {
        return Tick.builder().tradingDay("20260716").time(time).symbol(symbol).exchange(Exchange.CZCE)
            .lastPrice(price).volume(volume).openInterest(100).build();
    }

    private static void awaitCheckpoint(BarFiles files, LocalDateTime expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            if (files.loadCheckpoint("delivery-MINUTE-20260716").filter(expected::equals).isPresent()) {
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
