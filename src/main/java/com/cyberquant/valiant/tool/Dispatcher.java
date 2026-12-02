package com.cyberquant.valiant.tool;

import com.alibaba.fastjson2.JSON;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.LifeCycle;
import com.cyberquant.valiant.Strategy;
import com.cyberquant.valiant.logging.LogEvents;
import com.cyberquant.valiant.logging.LoggingContext;
import com.cyberquant.valiant.type.Bar;
import com.cyberquant.valiant.type.BarType;
import com.cyberquant.valiant.type.Contract;
import com.cyberquant.valiant.type.Tick;
import com.cyberquant.valiant.type.Order;
import com.cyberquant.valiant.type.Product;
import com.cyberquant.valiant.type.Trade;
import com.cyberquant.valiant.utils.ContractUtils;
import com.cyberquant.valiant.utils.TimeUtils;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.TimerTask;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;

/**
 * 分发行情、按事件时间合成 Bar，并通过每 Strategy 独立 FIFO 交付事件。
 */
@Slf4j
public class Dispatcher implements LifeCycle {

    private static final int MAX_PENDING_EVENTS_PER_STRATEGY = 10_000;

    private static final int MAX_PENDING_TICKS = 100_000;

    private static final int MAX_PENDING_EVENTS_BEFORE_DEGRADED = 1_000;

    private static final long MAX_STRATEGY_CALLBACK_LAG_MILLIS = 5_000;

    private static final long DEFAULT_MAX_TICK_AGE_SECONDS = 60;

    private static final long EXECUTOR_SHUTDOWN_TIMEOUT_SECONDS = 30;

    private static final long MINUTE_MILLIS = TimeUnit.MINUTES.toMillis(1);

    private static final long FIVE_MINUTE_MILLIS = TimeUnit.MINUTES.toMillis(5);

    private static final long HOUR_MILLIS = TimeUnit.HOURS.toMillis(1);

    private final List<Strategy> strategyList;

    private final Map<MinuteSeriesKey, NavigableMap<LocalDateTime, List<Tick>>> tickWindows = new HashMap<>();

    private final Map<MinuteSeriesKey, Tick> lastAcceptedTicks = new HashMap<>();

    private final Map<String, Bar> lastMBarMap = new HashMap<>();

    private final Map<String, List<Bar>> minuteBarsBySymbol = new HashMap<>();

    private final Map<MinuteSeriesKey, Object> symbolLocks = new HashMap<>();

    private final Map<Strategy, SerialExecutor> strategyMailboxes = new HashMap<>();

    private final Map<String, LocalDateTime> lastTickTimes = new HashMap<>();

    private final Map<BarType, LocalDateTime> aggregateCursors = new EnumMap<>(BarType.class);

    private final Map<String, Optional<LocalDateTime>> readinessCutoffCache = new HashMap<>();

    private final Set<String> emittedAggregateKeys = new java.util.HashSet<>();

    private final Set<String> restoredTradingDays = new java.util.HashSet<>();

    private final Set<String> recoveredDeliveryTradingDays = new java.util.HashSet<>();

    private final Set<MinuteWindowKey> partialMinuteWindows = new java.util.HashSet<>();

    private final Map<MinuteWindowKey, TickBaseline> tickBaselines = new ConcurrentHashMap<>();

    private final AtomicBoolean deliveryCheckpointBlocked = new AtomicBoolean();

    private final Object publicationLock = new Object();

    private final Object aggregationLock = new Object();

    private final Object healthCommitLock = new Object();

    private final Clock clock;

    private final MinuteBarStore minuteBarStore;

    private final BarSessionCalendar sessionCalendar;

    private final long maxTickAgeSeconds;

    private final AtomicLong rejectedTickCount = new AtomicLong();

    private final AtomicLong duplicateTickCount = new AtomicLong();

    private final AtomicLong lateTickCount = new AtomicLong();

    private final AtomicLong strategyErrorCount = new AtomicLong();

    private final AtomicLong persistedMinuteBarCount = new AtomicLong();

    private final AtomicLong pendingTickCount = new AtomicLong();

    private final AtomicLong lastPersistenceDurationMillis = new AtomicLong();

    private final AtomicLong lastSchedulerDelayMillis = new AtomicLong();

    private final CompletableFuture<Void> terminationFuture = new CompletableFuture<>();

    private volatile boolean init;

    private volatile boolean pipelineHealthy = true;

    private volatile boolean minuteBarStorageHealthy = true;

    private volatile boolean deliveryRecoveryInProgress;

    private volatile String healthReason = "initializing";

    private final Map<String, LocalDateTime> closedBeforeByTradingDay = new HashMap<>();

    private final Map<String, LocalDateTime> closingBeforeByTradingDay = new HashMap<>();

    private volatile LocalDateTime lastMinuteCycleEnd;

    private volatile String activeTradingDay;

    private volatile LocalDateTime startedAt;

    private ScheduledExecutorService barScheduler;

    private ExecutorService dispatchExecutor;

    private boolean terminationWatcherStarted;

    /**
     * 使用默认实盘数据目录创建 Dispatcher。
     *
     * @param strategyList Strategy 列表
     */
    public Dispatcher(List<Strategy> strategyList) {
        this(strategyList, defaultStoreRoot(), Clock.systemDefaultZone(), configuredMaxTickAgeSeconds());
    }

    Dispatcher(List<Strategy> strategyList, java.nio.file.Path storeRoot, Clock clock) {
        this(strategyList, storeRoot, clock, DEFAULT_MAX_TICK_AGE_SECONDS);
    }

    Dispatcher(List<Strategy> strategyList, java.nio.file.Path storeRoot, Clock clock, long maxTickAgeSeconds) {
        this(strategyList, storeRoot, clock, maxTickAgeSeconds, new BarSessionCalendar());
    }

    Dispatcher(List<Strategy> strategyList, java.nio.file.Path storeRoot, Clock clock, long maxTickAgeSeconds,
        BarSessionCalendar sessionCalendar) {
        this.strategyList = List.copyOf(strategyList);
        this.clock = clock;
        this.minuteBarStore = new MinuteBarStore(storeRoot.resolve("journal"));
        this.maxTickAgeSeconds = maxTickAgeSeconds;
        this.sessionCalendar = sessionCalendar;
    }

    /**
     * 同步接收 Tick，主要供兼容调用与测试使用。
     *
     * @param tick Tick
     */
    public void onTick(Tick tick) {
        acceptTick(tick, false);
    }

    /**
     * 接收实盘 Tick。方法保持原签名；拒绝原因通过健康快照暴露。
     *
     * @param tick Tick
     */
    public void dispatch(Tick tick) {
        dispatchIfAccepted(tick);
    }

    /** Deliver an order update through the same per-strategy FIFO used by market data. */
    public void dispatch(Order order) {
        Objects.requireNonNull(order, "order");
        publishStrategyEvent(strategy -> strategy.onOrder(Order.copyOf(order)), "onOrder");
    }

    /** Deliver a fill through the same per-strategy FIFO used by market data. */
    public void dispatch(Trade trade) {
        Objects.requireNonNull(trade, "trade");
        publishStrategyEvent(strategy -> strategy.onTrade(Trade.copyOf(trade)), "onTrade");
    }

    private void publishStrategyEvent(java.util.function.Consumer<Strategy> callback, String callbackName) {
        List<SerialExecutor> mailboxes = reserveStrategyMailboxes();
        for (int i = 0; i < strategyList.size(); i++) {
            Strategy strategy = strategyList.get(i);
            SerialExecutor mailbox = mailboxes.get(i);
            mailbox.executeReserved(() -> {
                try {
                    callback.accept(strategy);
                } catch (Throwable throwable) {
                    strategyErrorCount.incrementAndGet();
                    failStrategyCallback("strategy " + callbackName + " callback failed");
                    log.error("strategy {} failed, strategy={}", callbackName, strategy.getClass().getName(),
                        throwable);
                }
            });
        }
    }

    /**
     * 接收 Tick 并返回是否成功进入聚合与回调管线。
     *
     * @param tick Tick
     * @return true 表示已接受
     */
    public boolean dispatchIfAccepted(Tick tick) {
        return acceptTick(tick, true);
    }

    private boolean acceptTick(Tick source, boolean requireInitialized) {
        if (requireInitialized && !init) {
            return false;
        }
        if (deliveryRecoveryInProgress) {
            return false;
        }
        if (!pipelineHealthy) {
            rejectedTickCount.incrementAndGet();
            return false;
        }
        Tick tick = Tick.copyOf(source);
        if (!isValidTick(tick)) {
            rejectedTickCount.incrementAndGet();
            return false;
        }
        if (!minuteBarStorageHealthy) {
            rejectedTickCount.incrementAndGet();
            return false;
        }
        if (pendingTickCount.get() >= MAX_PENDING_TICKS) {
            rejectedTickCount.incrementAndGet();
            markPipelineUnhealthy("pending tick capacity exceeded");
            return false;
        }
        prepareTradingDay(tick.getTradingDay());

        synchronized (publicationLock) {
            if (requireInitialized && !init) {
                return false;
            }
            if (isTickOnlyInstrument(tick)) return publishTickWithoutBar(tick);
            LocalDateTime minute = minuteOf(tick.getTime());
            LocalDateTime rejectionBoundary = max(closedBeforeByTradingDay.get(tick.getTradingDay()),
                closingBeforeByTradingDay.get(tick.getTradingDay()));
            rejectionBoundary = max(rejectionBoundary, lastMinuteCycleEnd);
            if (rejectionBoundary != null && minute.isBefore(rejectionBoundary)) {
                lateTickCount.incrementAndGet();
                // CTP often delivers an initial snapshot from the preceding minute while a
                // large subscription set is being registered.  The quote is still within the
                // configured tick-age guard and must reach tick collectors, but it cannot
                // retroactively alter an already closed minute bar.
                return publishTickWithoutBar(tick);
            }

            List<SerialExecutor> reservedMailboxes = reserveStrategyMailboxes();
            try {
                MinuteSeriesKey seriesKey = new MinuteSeriesKey(tick.getTradingDay(), tick.getSymbol());
                if (!recordTick(tick, minute, seriesKey)) {
                    releaseReservations(reservedMailboxes);
                    return false;
                }
                publishReservedTick(reservedMailboxes, tick);
                return true;
            } catch (RuntimeException e) {
                releaseReservations(reservedMailboxes);
                throw e;
            }
        }
    }

    private boolean recordTick(Tick tick, LocalDateTime minute, MinuteSeriesKey seriesKey) {
        Object lock = symbolLock(seriesKey);
        synchronized (lock) {
            NavigableMap<LocalDateTime, List<Tick>> symbolWindows = tickWindows.computeIfAbsent(seriesKey,
                ignored -> new TreeMap<>());
            List<Tick> ticks = symbolWindows.getOrDefault(minute, List.of());
            Tick previous = lastAcceptedTicks.get(seriesKey);
            if (previous != null && tick.getTime().isBefore(previous.getTime())) {
                rejectedTickCount.incrementAndGet();
                markPipelineUnhealthy("out-of-order tick on serialized CTP stream: " + tick.getSymbol()
                    + "@" + tick.getTime());
                return false;
            }
            if (ticks.stream().anyMatch(existing -> isSameMarketEvent(existing, tick))) {
                duplicateTickCount.incrementAndGet();
                return false;
            }
            if (hasCumulativeVolumeRegression(symbolWindows, tick, seriesKey)) {
                rejectedTickCount.incrementAndGet();
                markPipelineUnhealthy("cumulative volume regression: " + tick.getSymbol() + "@" + tick.getTime());
                return false;
            }
            ticks = symbolWindows.computeIfAbsent(minute, ignored -> new ArrayList<>());

            if (ticks.isEmpty() && previous == null && (isStartupPartialMinute(minute) || tick.getVolume() > 0)) {
                partialMinuteWindows.add(new MinuteWindowKey(seriesKey, minute));
            }
            if (previous != null && previous.getTime().isBefore(tick.getTime())
                && Objects.equals(previous.getTradingDay(), tick.getTradingDay())) {
                tick.setPrevVolume(previous.getVolume());
                tick.setPrevTurnover(previous.getTurnover());
                tick.setPrevOpenInterest(previous.getOpenInterest());
                if (ticks.isEmpty()) {
                    tickBaselines.put(new MinuteWindowKey(seriesKey, minute),
                        new TickBaseline(previous.getVolume(), previous.getTurnover(), previous.getOpenInterest()));
                }
            }
            lastAcceptedTicks.put(seriesKey, Tick.copyOf(tick));
            ticks.add(Tick.copyOf(tick));
            pendingTickCount.incrementAndGet();
            lastTickTimes.put(tick.getSymbol(), tick.getTime());
            return true;
        }
    }

    private boolean hasCumulativeVolumeRegression(NavigableMap<LocalDateTime, List<Tick>> windows, Tick tick,
        MinuteSeriesKey seriesKey) {
        Tick sameTimestamp = windows.values().stream().flatMap(List::stream)
            .filter(existing -> existing.getTime().equals(tick.getTime())).reduce((left, right) -> right).orElse(null);
        if (sameTimestamp != null && tick.getVolume() < sameTimestamp.getVolume()) {
            return true;
        }
        Tick earlier = windows.values().stream().flatMap(List::stream)
            .filter(existing -> existing.getTime().isBefore(tick.getTime()))
            .max(Comparator.comparing(Tick::getTime)).orElse(null);
        Tick later = windows.values().stream().flatMap(List::stream)
            .filter(existing -> existing.getTime().isAfter(tick.getTime()))
            .min(Comparator.comparing(Tick::getTime)).orElse(null);
        if (earlier == null) {
            Tick latest = lastAcceptedTicks.get(seriesKey);
            if (latest != null && latest.getTime().isBefore(tick.getTime())) {
                earlier = latest;
            }
        }
        if (earlier == null) {
            Bar previousBar = lastMBarMap.get(seriesKey.symbol());
            if (previousBar != null && seriesKey.tradingDay().equals(previousBar.getTradingDay())) {
                return tick.getVolume() < previousBar.getCumulativeVolume();
            }
        }
        return earlier != null && tick.getVolume() < earlier.getVolume()
            || later != null && tick.getVolume() > later.getVolume();
    }

    private boolean isValidTick(Tick tick) {
        if (tick == null || tick.getTime() == null || tick.getExchange() == null || tick.getSymbol() == null
            || tick.getTradingDay() == null) {
            return false;
        }
        if (!tick.getTradingDay().matches("\\d{8}") || tick.getVolume() < 0 || tick.getOpenInterest() < 0
            || !isValidPrice(tick)) {
            return false;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        return Duration.between(tick.getTime(), now).abs().getSeconds() <= maxTickAgeSeconds;
    }

    private static boolean isValidPrice(Tick tick) {
        double price = tick.getLastPrice();
        if (!Double.isFinite(price) || price <= 0D || price >= 1.0E100) {
            return false;
        }
        Contract contract = ContractUtils.get(tick.getSymbol());
        return contract == null || contract.getPriceTick() <= 0D || price >= contract.getPriceTick();
    }

    private boolean isStartupPartialMinute(LocalDateTime minute) {
        LocalDateTime initializationTime = startedAt;
        if (initializationTime == null) {
            return true;
        }
        LocalDateTime receivingMinute = minuteOf(initializationTime);
        return minute.isBefore(receivingMinute)
            || minute.equals(receivingMinute) && initializationTime.isAfter(minute.plusSeconds(2));
    }

    private static boolean isSameMarketEvent(Tick left, Tick right) {
        return Objects.equals(left.getTime(), right.getTime()) && left.getVolume() == right.getVolume()
            && left.getOpenInterest() == right.getOpenInterest()
            && Double.compare(left.getLastPrice(), right.getLastPrice()) == 0
            && Double.compare(left.getTurnover(), right.getTurnover()) == 0;
    }

    /**
     * 创建分钟 Bar 定时任务。
     *
     * @return TimerTask
     */
    public TimerTask mBarTask() {
        return timerTask("minute bar", () -> runMinuteBarCycle(minuteOf(LocalDateTime.now(clock))));
    }

    void runMinuteBarCycle(LocalDateTime endExclusive) {
        if (!init) {
            return;
        }
        LocalDateTime alignedEnd = minuteOf(endExclusive);
        synchronized (aggregationLock) {
            synchronized (publicationLock) {
                LocalDateTime previousCycleEnd = lastMinuteCycleEnd;
                if (previousCycleEnd != null) {
                    long delayMillis = Duration.between(previousCycleEnd.plusMinutes(1), alignedEnd).toMillis();
                    lastSchedulerDelayMillis.set(Math.max(0L, delayMillis));
                }
                lastMinuteCycleEnd = max(lastMinuteCycleEnd, alignedEnd);
                tickWindows.keySet().stream().map(MinuteSeriesKey::tradingDay).distinct().forEach(tradingDay ->
                    closingBeforeByTradingDay.merge(tradingDay, alignedEnd, Dispatcher::max));
            }
            List<MinuteCandidate> candidates = snapshotClosedWindows(alignedEnd);
            List<MinuteCandidate> partialCandidates = findPartialCandidates(candidates);
            if (!partialCandidates.isEmpty()) {
                discardPartialWindows(partialCandidates, alignedEnd);
                candidates = candidates.stream().filter(candidate -> !partialCandidates.contains(candidate)).toList();
            }
            if (candidates.isEmpty()) {
                synchronized (publicationLock) {
                    closingBeforeByTradingDay.forEach((tradingDay, boundary) ->
                        closedBeforeByTradingDay.merge(tradingDay, boundary, Dispatcher::max));
                }
                emitDueTradingDayAggregates(alignedEnd);
                return;
            }

            List<Bar> bars;
            try {
                bars = buildMinuteBars(candidates);
            } catch (RuntimeException e) {
                markPipelineUnhealthy("minute bar invariant failed: " + e.getMessage());
                log.error("failed to build minute bars ending at {}", alignedEnd, e);
                return;
            }

            CompletableFuture<List<Bar>> persistedBatch = new CompletableFuture<>();
            synchronized (publicationLock) {
                enqueueDeferredMinuteBatches(persistedBatch, bars);
            }
            long persistenceStartedNanos = System.nanoTime();
            try {
                minuteBarStore.persistAll(bars);
                lastPersistenceDurationMillis.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()
                    - persistenceStartedNanos));
                updateStorageHealth(true, "healthy");
            } catch (RuntimeException e) {
                updateStorageHealth(false, "minute bar persistence failed: " + e.getMessage());
                persistedBatch.completeExceptionally(e);
                log.error("failed to persist minute bars ending at {}", alignedEnd, e);
                return;
            }

            synchronized (publicationLock) {
                commitMinuteBars(candidates, bars, alignedEnd);
                persistedBatch.complete(bars.stream().map(Bar::copyOf).toList());
            }
            emitDueTradingDayAggregates(alignedEnd);
        }
    }

    private List<MinuteCandidate> findPartialCandidates(List<MinuteCandidate> candidates) {
        synchronized (publicationLock) {
            return candidates.stream().filter(candidate -> partialMinuteWindows.contains(
                new MinuteWindowKey(candidate.seriesKey(), candidate.minute()))).toList();
        }
    }

    private void discardPartialWindows(List<MinuteCandidate> candidates, LocalDateTime endExclusive) {
        synchronized (publicationLock) {
            for (MinuteCandidate candidate : candidates) {
                MinuteSeriesKey seriesKey = candidate.seriesKey();
                Object lock = symbolLock(seriesKey);
                synchronized (lock) {
                    NavigableMap<LocalDateTime, List<Tick>> windows = tickWindows.get(seriesKey);
                    if (windows != null) {
                        List<Tick> removed = windows.remove(candidate.minute());
                        if (removed != null) {
                            pendingTickCount.addAndGet(-removed.size());
                        }
                        if (windows.isEmpty()) {
                            tickWindows.remove(seriesKey);
                        }
                    }
                    partialMinuteWindows.remove(new MinuteWindowKey(seriesKey, candidate.minute()));
                    tickBaselines.remove(new MinuteWindowKey(seriesKey, candidate.minute()));
                }
                closedBeforeByTradingDay.merge(seriesKey.tradingDay(), endExclusive, Dispatcher::max);
                closingBeforeByTradingDay.merge(seriesKey.tradingDay(), endExclusive, Dispatcher::max);
                log.info("discard startup partial minute, tradingDay={}, symbol={}, minute={}",
                    seriesKey.tradingDay(), seriesKey.symbol(), candidate.minute());
            }
            evictInactiveSeriesStateLocked();
        }
    }

    private List<MinuteCandidate> snapshotClosedWindows(LocalDateTime endExclusive) {
        List<MinuteCandidate> candidates = new ArrayList<>();
        synchronized (publicationLock) {
            List<MinuteSeriesKey> seriesKeys = new ArrayList<>(tickWindows.keySet());
            seriesKeys.sort(Comparator.comparing(MinuteSeriesKey::tradingDay).thenComparing(MinuteSeriesKey::symbol));
            for (MinuteSeriesKey seriesKey : seriesKeys) {
                Object lock = symbolLock(seriesKey);
                synchronized (lock) {
                    NavigableMap<LocalDateTime, List<Tick>> windows = tickWindows.get(seriesKey);
                    if (windows == null) {
                        continue;
                    }
                    for (Map.Entry<LocalDateTime, List<Tick>> entry
                        : windows.headMap(endExclusive, false).entrySet()) {
                        List<Tick> ticks = entry.getValue().stream().map(Tick::copyOf).toList();
                        MinuteWindowKey windowKey = new MinuteWindowKey(seriesKey, entry.getKey());
                        candidates.add(new MinuteCandidate(seriesKey, entry.getKey(), ticks,
                            tickBaselines.get(windowKey)));
                    }
                }
            }
        }
        candidates.sort(Comparator.comparing((MinuteCandidate item) -> item.seriesKey().tradingDay())
            .thenComparing(MinuteCandidate::minute).thenComparing(item -> item.seriesKey().symbol()));
        return candidates;
    }

    private List<Bar> buildMinuteBars(List<MinuteCandidate> candidates) {
        List<Bar> bars = new ArrayList<>(candidates.size());
        Map<String, Bar> previousBars = new HashMap<>(lastMBarMap);
        for (MinuteCandidate candidate : candidates) {
            String symbol = candidate.seriesKey().symbol();
            Bar previous = previousBars.get(symbol);
            Bar bar = buildBar(candidate.ticks(), candidate.minute(), previous, candidate.baseline());
            bars.add(bar);
            previousBars.put(symbol, bar);
        }
        return bars;
    }

    private void commitMinuteBars(List<MinuteCandidate> candidates, List<Bar> bars, LocalDateTime endExclusive) {
        for (int i = 0; i < candidates.size(); i++) {
            MinuteCandidate candidate = candidates.get(i);
            Bar bar = bars.get(i);
            MinuteSeriesKey seriesKey = candidate.seriesKey();
            Object lock = symbolLock(seriesKey);
            synchronized (lock) {
                NavigableMap<LocalDateTime, List<Tick>> windows = tickWindows.get(seriesKey);
                if (windows != null) {
                    List<Tick> removed = windows.remove(candidate.minute());
                    if (removed != null) {
                        pendingTickCount.addAndGet(-removed.size());
                    }
                    if (windows.isEmpty()) {
                        tickWindows.remove(seriesKey);
                    }
                }
                lastMBarMap.put(seriesKey.symbol(), Bar.copyOf(bar));
                minuteBarsBySymbol.computeIfAbsent(seriesKey.symbol(), ignored -> new ArrayList<>())
                    .add(Bar.copyOf(bar));
                tickBaselines.remove(new MinuteWindowKey(seriesKey, candidate.minute()));
            }
            closedBeforeByTradingDay.merge(seriesKey.tradingDay(), endExclusive, Dispatcher::max);
            closingBeforeByTradingDay.merge(seriesKey.tradingDay(), endExclusive, Dispatcher::max);
        }
        evictInactiveSeriesStateLocked();
        persistedMinuteBarCount.addAndGet(bars.size());
        healthReason = pipelineHealthy ? "healthy" : healthReason;
    }

    Bar buildBar(List<Tick> sourceTicks, LocalDateTime barTime) {
        Bar previous = sourceTicks == null || sourceTicks.isEmpty() ? null
            : lastMBarMap.get(sourceTicks.getFirst().getSymbol());
        TickBaseline baseline = sourceTicks != null && !sourceTicks.isEmpty()
            && (sourceTicks.getFirst().getPrevVolume() > 0 || sourceTicks.getFirst().getPrevOpenInterest() > 0)
            ? new TickBaseline(sourceTicks.getFirst().getPrevVolume(), sourceTicks.getFirst().getPrevTurnover(),
                sourceTicks.getFirst().getPrevOpenInterest())
            : null;
        return buildBar(sourceTicks, barTime, previous, baseline);
    }

    private Bar buildBar(List<Tick> sourceTicks, LocalDateTime barTime, Bar previousBar, TickBaseline baseline) {
        if (sourceTicks == null || sourceTicks.isEmpty()) {
            throw new IllegalArgumentException("minute tick window is empty");
        }
        List<Tick> ticks = sourceTicks.stream().map(Tick::copyOf).sorted(Comparator.comparing(Tick::getTime)).toList();
        Tick first = ticks.getFirst();
        Tick last = ticks.getLast();
        if (!Objects.equals(first.getTradingDay(), last.getTradingDay())) {
            throw new IllegalStateException("minute window crosses trading day");
        }

        int previousVolume = baselineVolume(first, previousBar, baseline);
        int volume = last.getVolume() - previousVolume;
        if (volume < 0) {
            log.warn("cumulative volume reset detected; rebuilding minute from its first tick, symbol={}, time={}",
                first.getSymbol(), barTime);
            previousVolume = first.getVolume();
            volume = Math.max(0, last.getVolume() - previousVolume);
        }
        int previousOpenInterest = baselineOpenInterest(first, previousBar, baseline);
        double previousTurnover = baselineTurnover(first, previousBar, baseline);
        double turnover = last.getTurnover() - previousTurnover;
        boolean turnoverAvailable = Double.isFinite(first.getTurnover()) && Double.isFinite(last.getTurnover());
        if (!turnoverAvailable) {
            turnover = 0D;
        } else if (!Double.isFinite(turnover) || turnover < 0) {
            log.warn("cumulative turnover reset detected; rebuilding minute from its first tick, symbol={}, time={}",
                first.getSymbol(), barTime);
            previousTurnover = first.getTurnover();
            turnover = Math.max(0D, last.getTurnover() - previousTurnover);
        }

        Bar bar = new Bar();
        bar.setTradingDay(first.getTradingDay());
        bar.setSymbol(first.getSymbol());
        bar.setExchange(first.getExchange());
        bar.setTime(minuteOf(barTime));
        bar.setType(BarType.MINUTE);
        bar.setOpen(first.getLastPrice());
        bar.setClose(last.getLastPrice());
        bar.setHigh(ticks.stream().mapToDouble(Tick::getLastPrice).max().orElseThrow());
        bar.setLow(ticks.stream().mapToDouble(Tick::getLastPrice).min().orElseThrow());
        bar.setVolume(volume);
        bar.setCumulativeVolume(last.getVolume());
        bar.setTurnover(turnover);
        bar.setCumulativeTurnover(last.getTurnover());
        bar.setTurnoverAvailable(turnoverAvailable);
        bar.setOpenInterest(last.getOpenInterest());
        bar.setNewOpenInterest(last.getOpenInterest() - previousOpenInterest);
        return bar;
    }

    private static int baselineVolume(Tick first, Bar previousBar, TickBaseline baseline) {
        if (previousBar != null && Objects.equals(previousBar.getTradingDay(), first.getTradingDay())) {
            return previousBar.getCumulativeVolume();
        }
        return baseline == null ? first.getVolume() : baseline.volume();
    }

    private static int baselineOpenInterest(Tick first, Bar previousBar, TickBaseline baseline) {
        if (previousBar != null && Objects.equals(previousBar.getTradingDay(), first.getTradingDay())) {
            return previousBar.getOpenInterest();
        }
        return baseline == null ? first.getOpenInterest() : baseline.openInterest();
    }

    private static boolean isTickOnlyInstrument(Tick tick) {
        Contract contract = ContractUtils.get(tick.getSymbol());
        return contract != null && contract.getProduct() == Product.OPTION;
    }

    private boolean publishTickWithoutBar(Tick tick) {
        List<SerialExecutor> reservedMailboxes = reserveStrategyMailboxes();
        try {
            publishReservedTick(reservedMailboxes, tick);
            lastTickTimes.put(tick.getSymbol(), tick.getTime());
            return true;
        } catch (RuntimeException e) {
            releaseReservations(reservedMailboxes);
            throw e;
        }
    }

    private static double baselineTurnover(Tick first, Bar previousBar, TickBaseline baseline) {
        if (previousBar != null && previousBar.isTurnoverAvailable()
            && Objects.equals(previousBar.getTradingDay(), first.getTradingDay())) {
            return previousBar.getCumulativeTurnover();
        }
        return baseline == null ? first.getTurnover() : baseline.turnover();
    }

    /**
     * 创建 5 分钟 Bar 定时任务。
     *
     * @return TimerTask
     */
    public TimerTask m_5BarTask() {
        return timerTask("five-minute bar", () -> runFixedAggregateCycles(BarType.MINUTE_5, 5));
    }

    /**
     * 创建小时 Bar 定时任务。
     *
     * @return TimerTask
     */
    public TimerTask hBarTask() {
        return timerTask("hour bar", () -> runFixedAggregateCycles(BarType.HOUR, 60));
    }

    /**
     * 创建尾盘 Bar 定时任务。
     *
     * @return TimerTask
     */
    public TimerTask tBarTask() {
        return timerTask("tail bar", () -> runTradingDayAggregate(BarType.TAIL));
    }

    /**
     * 创建日 Bar 定时任务。
     *
     * @return TimerTask
     */
    public TimerTask dBarTask() {
        return timerTask("day bar", () -> runTradingDayAggregate(BarType.DAY));
    }

    private void runFixedAggregateCycles(BarType type, int periodMinutes) {
        synchronized (aggregationLock) {
            runFixedAggregateCyclesLocked(type, periodMinutes, floorToPeriod(LocalDateTime.now(clock), periodMinutes));
        }
    }

    private void runFixedAggregateCyclesLocked(BarType type, int periodMinutes, LocalDateTime currentEnd) {
        if (!canBuildAggregatedBar()) {
            return;
        }
        LocalDateTime cursor = aggregateCursors.get(type);
        if (cursor == null) {
            cursor = earliestMinuteStart(periodMinutes);
        }
        while (cursor != null && !cursor.plusMinutes(periodMinutes).isAfter(currentEnd)) {
            LocalDateTime end = cursor.plusMinutes(periodMinutes);
            emitAggregateWindow(type, cursor, end);
            cursor = end;
        }
        if (cursor != null) {
            aggregateCursors.put(type, cursor);
        }
    }

    private LocalDateTime earliestMinuteStart(int periodMinutes) {
        return minuteBarsBySymbol.values().stream().filter(Objects::nonNull).flatMap(List::stream)
            .filter(Objects::nonNull).map(Bar::getTime)
            .min(LocalDateTime::compareTo)
            .map(time -> floorToPeriod(time, periodMinutes)).orElse(null);
    }

    private LocalDateTime earliestMinuteStart(int periodMinutes, String tradingDay) {
        return minuteBarsBySymbol.values().stream().filter(Objects::nonNull).flatMap(List::stream)
            .filter(Objects::nonNull).filter(bar -> tradingDay.equals(bar.getTradingDay())).map(Bar::getTime)
            .min(LocalDateTime::compareTo)
            .map(time -> floorToPeriod(time, periodMinutes)).orElse(null);
    }

    private void emitAggregateWindow(BarType type, LocalDateTime start, LocalDateTime end) {
        List<Bar> batch = new ArrayList<>();
        List<String> emittedKeys = new ArrayList<>();
        List<String> symbols = new ArrayList<>(minuteBarsBySymbol.keySet());
        symbols.sort(String::compareTo);
        for (String symbol : symbols) {
            String key = aggregateKey(type, symbol, start);
            if (emittedAggregateKeys.contains(key)) {
                continue;
            }
            List<Bar> bars = barsInWindow(minuteBarsBySymbol.get(symbol), start, end);
            if (bars.isEmpty()) {
                continue;
            }
            batch.add(buildAggregateBar(bars, type, start));
            emittedKeys.add(key);
        }
        CompletableFuture<Void> delivery = dispatchBatchTracked(batch);
        if (deliveryRecoveryInProgress) {
            delivery.join();
        }
        emittedAggregateKeys.addAll(emittedKeys);
    }

    private void runTradingDayAggregate(BarType type) {
        synchronized (aggregationLock) {
            emitDueTradingDayAggregates(type, LocalDateTime.now(clock), null);
        }
    }

    private void emitDueTradingDayAggregates(LocalDateTime now) {
        emitDueTradingDayAggregates(BarType.TAIL, now, null);
        emitDueTradingDayAggregates(BarType.DAY, now, null);
    }

    private void emitDueTradingDayAggregates(BarType type, LocalDateTime now, String requiredTradingDay) {
        if (!canBuildAggregatedBar()) {
            return;
        }
        Map<TradingDayAggregateWindow, List<Bar>> batches = new HashMap<>();
        List<String> symbols = new ArrayList<>(minuteBarsBySymbol.keySet());
        symbols.sort(String::compareTo);
        for (String symbol : symbols) {
            collectDueTradingDayAggregates(type, now, requiredTradingDay, symbol, batches);
        }
        batches.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            CompletableFuture<Void> delivery = dispatchBatchTracked(entry.getValue());
            if (deliveryRecoveryInProgress) {
                delivery.join();
            }
            entry.getValue().forEach(bar -> emittedAggregateKeys.add(
                aggregateKey(type, bar.getSymbol(), bar.getTime())));
        });
    }

    private void collectDueTradingDayAggregates(BarType type, LocalDateTime now, String requiredTradingDay,
        String symbol, Map<TradingDayAggregateWindow, List<Bar>> batches) {
        List<Bar> allBars = minuteBarsBySymbol.getOrDefault(symbol, List.of()).stream()
            .filter(Objects::nonNull).toList();
        if (requiredTradingDay != null) {
            List<Bar> tradingDayBars = allBars.stream()
                .filter(bar -> requiredTradingDay.equals(bar.getTradingDay())).toList();
            collectDueTradingDayAggregate(type, now, symbol, requiredTradingDay, tradingDayBars, batches);
            return;
        }
        Bar latest = lastMBarMap.get(symbol);
        if (latest != null) {
            collectDueTradingDayAggregate(type, now, symbol, latest.getTradingDay(), allBars, batches);
        }
    }

    private void collectDueTradingDayAggregate(BarType type, LocalDateTime now, String symbol, String tradingDay,
        List<Bar> tradingDayBars, Map<TradingDayAggregateWindow, List<Bar>> batches) {
        if (tradingDayBars.isEmpty()) {
            return;
        }
        LocalDateTime barTime = LocalDate.parse(tradingDay,
            java.time.format.DateTimeFormatter.BASIC_ISO_DATE).atStartOfDay();
        String emittedKey = aggregateKey(type, symbol, barTime);
        if (emittedAggregateKeys.contains(emittedKey)) {
            return;
        }
        String readinessKey = readinessCheckpointKey(type, tradingDay, symbol);
        Optional<LocalDateTime> persistedCutoff = readinessCutoffCache.computeIfAbsent(readinessKey,
            minuteBarStore::loadCheckpoint);
        Bar first = tradingDayBars.getFirst();
        LocalDateTime cutoff = persistedCutoff.orElseGet(() -> sessionCalendar.aggregateCutoff(type, tradingDay,
            first.getExchange(), symbol, ContractUtils.get(symbol)));
        if (now.isBefore(cutoff) || isDelivered(type, tradingDay, symbol)) {
            return;
        }
        if (persistedCutoff.isEmpty()) {
            minuteBarStore.saveCheckpoint(readinessKey, cutoff);
            readinessCutoffCache.put(readinessKey, Optional.of(cutoff));
        }
        List<Bar> sourceBars = tradingDayBars.stream()
            .filter(bar -> tradingDay.equals(bar.getTradingDay()) && bar.getTime().isBefore(cutoff)).toList();
        if (!sourceBars.isEmpty()) {
            TradingDayAggregateWindow window = new TradingDayAggregateWindow(type, tradingDay, cutoff);
            batches.computeIfAbsent(window, ignored -> new ArrayList<>())
                .add(buildAggregateBar(sourceBars, type, barTime));
        }
    }

    private boolean isDelivered(BarType type, String tradingDay, String symbol) {
        Optional<LocalDateTime> symbolCheckpoint = minuteBarStore.loadCheckpoint(
            checkpointKey(type, tradingDay, symbol));
        return symbolCheckpoint.isPresent()
            || minuteBarStore.loadCheckpoint(checkpointKey(type, tradingDay)).isPresent();
    }

    private Bar buildAggregateBar(List<Bar> sourceBars, BarType type, LocalDateTime barTime) {
        List<Bar> bars = sourceBars.stream().map(Bar::copyOf).sorted(Comparator.comparing(Bar::getTime)).toList();
        Bar first = bars.getFirst();
        Bar last = bars.getLast();
        Bar bar = new Bar();
        bar.setTradingDay(first.getTradingDay());
        bar.setSymbol(first.getSymbol());
        bar.setExchange(first.getExchange());
        bar.setTime(barTime);
        bar.setType(type);
        bar.setOpen(first.getOpen());
        bar.setClose(last.getClose());
        bar.setHigh(bars.stream().mapToDouble(Bar::getHigh).max().orElseThrow());
        bar.setLow(bars.stream().mapToDouble(Bar::getLow).min().orElseThrow());
        bar.setVolume(bars.stream().mapToInt(Bar::getVolume).sum());
        bar.setCumulativeVolume(last.getCumulativeVolume());
        bar.setTurnover(bars.stream().mapToDouble(Bar::getTurnover).sum());
        bar.setCumulativeTurnover(last.getCumulativeTurnover());
        bar.setTurnoverAvailable(bars.stream().allMatch(Bar::isTurnoverAvailable));
        bar.setOpenInterest(last.getOpenInterest());
        bar.setNewOpenInterest(bars.stream().mapToInt(Bar::getNewOpenInterest).sum());
        return bar;
    }

    static List<Bar> barsInWindow(List<Bar> bars, LocalDateTime startTime, LocalDateTime endTime) {
        if (bars == null || bars.isEmpty()) {
            return List.of();
        }
        return bars.stream().filter(Objects::nonNull)
            .filter(bar -> !bar.getTime().isBefore(startTime) && bar.getTime().isBefore(endTime))
            .map(Bar::copyOf).toList();
    }

    void dispatchBatch(List<Bar> sourceBatch) {
        dispatchBatchTracked(sourceBatch);
    }

    private CompletableFuture<Void> dispatchBatchTracked(List<Bar> sourceBatch) {
        if (sourceBatch == null || sourceBatch.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        List<Bar> batch = sourceBatch.stream().map(Bar::copyOf).toList();
        synchronized (publicationLock) {
            List<SerialExecutor> reservedMailboxes = reserveStrategyMailboxes();
            return publishReservedBatch(reservedMailboxes, batch);
        }
    }

    private List<SerialExecutor> reserveStrategyMailboxes() {
        return reserveStrategyMailboxes(1);
    }

    private List<SerialExecutor> reserveStrategyMailboxes(int eventCount) {
        if (strategyList.isEmpty()) {
            return List.of();
        }
        if (dispatchExecutor == null) {
            throw new IllegalStateException("dispatch executor is not initialized");
        }
        List<SerialExecutor> reserved = new ArrayList<>(strategyList.size());
        try {
            for (Strategy strategy : strategyList) {
                SerialExecutor mailbox = strategyMailboxes.computeIfAbsent(strategy,
                    ignored -> new SerialExecutor(dispatchExecutor, MAX_PENDING_EVENTS_PER_STRATEGY));
                mailbox.reserveCapacity(eventCount);
                reserved.add(mailbox);
            }
            return reserved;
        } catch (RejectedExecutionException e) {
            releaseReservations(reserved, eventCount);
            markPipelineUnhealthy("strategy callback queue is full");
            throw e;
        }
    }

    private void publishReservedTick(List<SerialExecutor> mailboxes, Tick tick) {
        for (int i = 0; i < strategyList.size(); i++) {
            Strategy strategy = strategyList.get(i);
            SerialExecutor mailbox = mailboxes.get(i);
            mailbox.executeReserved(() -> {
                try {
                    strategy.onTick(Tick.copyOf(tick));
                } catch (Throwable throwable) {
                    strategyErrorCount.incrementAndGet();
                    failStrategyCallback("strategy onTick callback failed");
                    log.error("strategy onTick failed, strategy={}, symbol={}, time={}", strategy.getClass().getName(),
                        tick.getSymbol(), tick.getTime(), throwable);
                }
            });
        }
    }

    private CompletableFuture<Void> publishReservedBatch(List<SerialExecutor> mailboxes, List<Bar> batch) {
        BatchAcknowledgement acknowledgement = new BatchAcknowledgement(batch, strategyList.size());
        if (strategyList.isEmpty()) {
            acknowledgement.complete(true);
            return acknowledgement.completion();
        }
        for (int i = 0; i < strategyList.size(); i++) {
            Strategy strategy = strategyList.get(i);
            SerialExecutor mailbox = mailboxes.get(i);
            List<Bar> strategyBatch = Collections.unmodifiableList(batch.stream().map(Bar::copyOf).toList());
            mailbox.executeReserved(() -> acknowledgement.complete(invokeStrategyBatch(strategy, strategyBatch)));
        }
        return acknowledgement.completion();
    }

    private void enqueueDeferredMinuteBatches(CompletableFuture<List<Bar>> persistedBatch, List<Bar> bars) {
        List<List<Bar>> minuteBatches = groupMinuteBatches(bars);
        int batchCount = minuteBatches.size();
        List<SerialExecutor> mailboxes = reserveStrategyMailboxes(batchCount);
        List<BatchAcknowledgement> acknowledgements = minuteBatches.stream()
            .map(batch -> new BatchAcknowledgement(batch, strategyList.size())).toList();
        if (strategyList.isEmpty()) {
            persistedBatch.whenComplete((committed, throwable) ->
                acknowledgements.forEach(acknowledgement -> acknowledgement.complete(throwable == null)));
            return;
        }
        for (int i = 0; i < strategyList.size(); i++) {
            Strategy strategy = strategyList.get(i);
            SerialExecutor mailbox = mailboxes.get(i);
            mailbox.executeReserved(() -> {
                try {
                    List<Bar> committed = persistedBatch.join();
                    List<List<Bar>> committedBatches = groupMinuteBatches(committed);
                    for (int batchIndex = 0; batchIndex < committedBatches.size(); batchIndex++) {
                        List<Bar> strategyBatch = immutableBarCopies(committedBatches.get(batchIndex));
                        boolean successful = invokeStrategyBatch(strategy, strategyBatch);
                        acknowledgements.get(batchIndex).complete(successful);
                        if (!successful) {
                            for (int remainingIndex = batchIndex + 1;
                                remainingIndex < acknowledgements.size(); remainingIndex++) {
                                acknowledgements.get(remainingIndex).complete(false);
                            }
                            break;
                        }
                    }
                } catch (java.util.concurrent.CompletionException e) {
                    acknowledgements.forEach(acknowledgement -> acknowledgement.complete(false));
                    log.error("skip minute bar callback because persistence failed, strategy={}, barCount={}",
                        strategy.getClass().getName(), bars.size(), e.getCause());
                }
            }, batchCount);
        }
    }

    private static List<List<Bar>> groupMinuteBatches(List<Bar> bars) {
        Map<MinuteBatchKey, List<Bar>> grouped = new TreeMap<>();
        bars.stream().sorted(Comparator.comparing(Bar::getTradingDay).thenComparing(Bar::getTime)
            .thenComparing(Bar::getSymbol)).forEach(bar -> {
                MinuteBatchKey key = new MinuteBatchKey(bar.getTradingDay(), bar.getTime());
                grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(Bar.copyOf(bar));
            });
        return grouped.values().stream().map(List::copyOf).toList();
    }

    private static List<Bar> immutableBarCopies(List<Bar> bars) {
        return Collections.unmodifiableList(bars.stream().map(Bar::copyOf).toList());
    }

    private boolean invokeStrategyBatch(Strategy strategy, List<Bar> batch) {
        for (Bar bar : batch) {
            try {
                strategy.onBar(Bar.copyOf(bar));
            } catch (Throwable throwable) {
                strategyErrorCount.incrementAndGet();
                failStrategyCallback("strategy onBar callback failed");
                log.error("event={} callback=onBar strategy={} symbol={} time={}",
                    LogEvents.STRATEGY_CALLBACK_FAILED, strategy.getClass().getName(), bar.getSymbol(),
                    bar.getTime(), throwable);
                return false;
            }
        }
        try {
            strategy.onBatch(immutableBarCopies(batch));
        } catch (Throwable throwable) {
            strategyErrorCount.incrementAndGet();
            failStrategyCallback("strategy onBatch callback failed");
            log.error("strategy onBatch failed, strategy={}, barType={}", strategy.getClass().getName(),
                batch.getFirst().getType(), throwable);
            return false;
        }
        return true;
    }

    private boolean saveDeliveryCheckpoint(List<Bar> batch) {
        if (deliveryCheckpointBlocked.get()) {
            return false;
        }
        boolean successful = true;
        Map<DeliveryStreamKey, LocalDateTime> checkpoints = new HashMap<>();
        for (Bar bar : batch) {
            checkpoints.merge(deliveryStreamKey(bar), bar.getTime(), Dispatcher::max);
        }
        for (Map.Entry<DeliveryStreamKey, LocalDateTime> entry : checkpoints.entrySet()) {
            DeliveryStreamKey stream = entry.getKey();
            try {
                minuteBarStore.saveCheckpoint(checkpointKey(stream.type(), stream.tradingDay(), stream.symbol()),
                    entry.getValue());
            } catch (RuntimeException e) {
                successful = false;
                updateStorageHealth(false, "bar delivery checkpoint failed: " + e.getMessage());
                log.error("failed to save delivery checkpoint for {} at {}", stream, entry.getValue(), e);
            }
        }
        return successful;
    }

    private static DeliveryStreamKey deliveryStreamKey(Bar bar) {
        String symbol = isPerSymbolCheckpoint(bar.getType()) ? bar.getSymbol() : null;
        return new DeliveryStreamKey(bar.getType(), bar.getTradingDay(), symbol);
    }

    private static boolean isPerSymbolCheckpoint(BarType type) {
        return type == BarType.TAIL || type == BarType.DAY;
    }

    private void failStrategyCallback(String reason) {
        deliveryCheckpointBlocked.set(true);
        markPipelineUnhealthy(reason);
    }

    private static void releaseReservations(List<SerialExecutor> mailboxes) {
        mailboxes.forEach(SerialExecutor::releaseReservedCapacity);
    }

    private static void releaseReservations(List<SerialExecutor> mailboxes, int eventCount) {
        mailboxes.forEach(mailbox -> mailbox.releaseReservedCapacity(eventCount));
    }

    /**
     * 返回只读健康快照。
     *
     * @return 当前行情与 Bar 管线健康状态
     */
    public HealthSnapshot healthSnapshot() {
        Map<String, LocalDateTime> tickTimes;
        int maximumMailboxDepth;
        long maximumMailboxAgeMillis;
        int pendingWindowCount;
        synchronized (publicationLock) {
            tickTimes = Map.copyOf(lastTickTimes);
            pendingWindowCount = tickWindows.values().stream().mapToInt(Map::size).sum();
            maximumMailboxDepth = strategyMailboxes.values().stream().mapToInt(SerialExecutor::pendingCount).max()
                .orElse(0);
            maximumMailboxAgeMillis = strategyMailboxes.values().stream()
                .mapToLong(SerialExecutor::oldestEventAgeMillis).max().orElse(0L);
        }
        boolean callbackHealthy = maximumMailboxDepth <= MAX_PENDING_EVENTS_BEFORE_DEGRADED
            && maximumMailboxAgeMillis <= MAX_STRATEGY_CALLBACK_LAG_MILLIS;
        boolean healthy = init && pipelineHealthy && minuteBarStorageHealthy && callbackHealthy
            && !deliveryRecoveryInProgress;
        String reason = deliveryRecoveryInProgress ? "persisted bar recovery is still running"
            : callbackHealthy ? healthReason : "strategy callback backlog exceeded live threshold";
        return new HealthSnapshot(healthy, pipelineHealthy, minuteBarStorageHealthy, reason,
            rejectedTickCount.get(), duplicateTickCount.get(), lateTickCount.get(), strategyErrorCount.get(),
            persistedMinuteBarCount.get(), pendingTickCount.get(), maximumMailboxDepth, maximumMailboxAgeMillis,
            pendingWindowCount, lastPersistenceDurationMillis.get(), lastSchedulerDelayMillis.get(), tickTimes);
    }

    /**
     * 判断 Bar 管线是否可用于开仓。
     *
     * @return true 表示管线健康
     */
    public boolean isHealthy() {
        return healthSnapshot().healthy();
    }

    /**
     * 判断指定合约是否已具备当前交易日完整分钟 Bar 基线。
     *
     * @param symbol 合约
     * @return true 表示已恢复或生成至少一个完整分钟 Bar
     */
    public boolean isSymbolBarReady(String symbol) {
        synchronized (aggregationLock) {
            Bar bar = lastMBarMap.get(symbol);
            String tradingDay = currentTradingDay();
            return bar != null && tradingDay != null && tradingDay.equals(bar.getTradingDay());
        }
    }

    /**
     * 在线性化健康边界内执行开仓提交，避免存储或回调管线在最终检查与原生报单之间降级。
     *
     * @param submitter 原生报单调用
     * @return 原生调用结果
     */
    public int executeIfHealthy(IntSupplier submitter) {
        synchronized (publicationLock) {
            synchronized (healthCommitLock) {
                HealthSnapshot snapshot = healthSnapshot();
                if (!snapshot.healthy()) {
                    throw new IllegalStateException("opening position is blocked because dispatcher is unhealthy: "
                        + snapshot.reason());
                }
                return submitter.getAsInt();
            }
        }
    }

    private boolean canBuildAggregatedBar() {
        return init && pipelineHealthy && minuteBarStorageHealthy;
    }

    private void markPipelineUnhealthy(String reason) {
        synchronized (healthCommitLock) {
            pipelineHealthy = false;
            healthReason = reason;
        }
        log.error("market data pipeline degraded: {}", reason);
    }

    private void updateStorageHealth(boolean healthy, String reason) {
        synchronized (healthCommitLock) {
            minuteBarStorageHealthy = healthy;
            healthReason = healthy && pipelineHealthy ? "healthy" : reason;
        }
    }

    @Override
    public synchronized void init() {
        if (init) {
            return;
        }
        if (terminationFuture.isDone()) {
            throw new IllegalStateException("destroyed dispatcher cannot be initialized again");
        }

        dispatchExecutor = initDispatchExecutor();
        barScheduler = initBarScheduler();
        pipelineHealthy = true;
        minuteBarStorageHealthy = true;
        healthReason = "healthy";
        deliveryRecoveryInProgress = true;
        init = true;
        recoverPersistedTradingDays();
        startedAt = LocalDateTime.now(clock);
        deliveryRecoveryInProgress = false;
        runFixedAggregateCycles(BarType.MINUTE_5, 5);
        runFixedAggregateCycles(BarType.HOUR, 60);
        scheduleBarTasks();
        log.info("Dispatcher init success");
    }

    private void recoverPersistedTradingDays() {
        Set<String> tradingDays = new java.util.TreeSet<>(minuteBarStore.listTradingDays());
        String current = currentTradingDay();
        if (current != null) {
            tradingDays.add(current);
        }
        for (String tradingDay : tradingDays) {
            ensureTradingDayRestored(tradingDay);
            recoverTradingDayDelivery(tradingDay);
            if (!tradingDay.equals(current)) {
                evictTradingDay(tradingDay);
            }
        }
    }

    private void initializeAggregateCursors(String tradingDay) {
        LocalDateTime now = LocalDateTime.now(clock);
        java.util.Optional<LocalDateTime> fiveMinuteCheckpoint = minuteBarStore.loadCheckpoint(
            checkpointKey(BarType.MINUTE_5, tradingDay));
        java.util.Optional<LocalDateTime> hourCheckpoint = minuteBarStore.loadCheckpoint(
            checkpointKey(BarType.HOUR, tradingDay));
        LocalDateTime fiveMinuteCursor = fiveMinuteCheckpoint
            .map(checkpoint -> checkpoint.plusMinutes(5)).orElseGet(() -> {
                LocalDateTime earliest = earliestMinuteStart(5, tradingDay);
                return earliest == null ? floorToPeriod(now, 5) : earliest;
            });
        LocalDateTime hourCursor = hourCheckpoint
            .map(checkpoint -> checkpoint.plusHours(1)).orElseGet(() -> {
                LocalDateTime earliest = earliestMinuteStart(60, tradingDay);
                return earliest == null ? floorToPeriod(now, 60) : earliest;
            });
        aggregateCursors.put(BarType.MINUTE_5, fiveMinuteCursor);
        aggregateCursors.put(BarType.HOUR, hourCursor);
    }

    private void replayUnacknowledgedMinuteBars(String tradingDay) {
        LocalDateTime checkpoint = minuteBarStore.loadCheckpoint(checkpointKey(BarType.MINUTE, tradingDay))
            .orElse(null);
        List<Bar> replay = minuteBarsBySymbol.values().stream().filter(Objects::nonNull).flatMap(List::stream)
            .filter(Objects::nonNull)
            .filter(bar -> tradingDay.equals(bar.getTradingDay()))
            .filter(bar -> checkpoint == null || bar.getTime().isAfter(checkpoint))
            .sorted(Comparator.comparing(Bar::getTime).thenComparing(Bar::getSymbol)).toList();
        int start = 0;
        while (start < replay.size()) {
            LocalDateTime minute = replay.get(start).getTime();
            int end = start + 1;
            while (end < replay.size() && minute.equals(replay.get(end).getTime())) {
                end++;
            }
            dispatchBatchTracked(replay.subList(start, end)).join();
            start = end;
        }
    }

    private void ensureTradingDayRestored(String tradingDay) {
        synchronized (aggregationLock) {
            if (restoredTradingDays.contains(tradingDay)) {
                return;
            }
            restoreTradingDay(tradingDay);
            restoredTradingDays.add(tradingDay);
        }
    }

    /**
     * 在行情连接锁之外完成交易日 WAL 恢复，避免 Strategy 重放回调反向调用交易 API 时死锁。
     *
     * @param tradingDay 待接收 Tick 的交易日
     */
    public void prepareTradingDay(String tradingDay) {
        ensureTradingDayRestored(tradingDay);
        synchronized (publicationLock) {
            if (!Objects.equals(activeTradingDay, tradingDay)) {
                activeTradingDay = tradingDay;
                evictInactiveSeriesStateLocked();
            }
        }
        if (recoverTradingDayDelivery(tradingDay)) {
            startedAt = LocalDateTime.now(clock);
        }
    }

    private boolean recoverTradingDayDelivery(String tradingDay) {
        if (!init || tradingDay == null) {
            return false;
        }
        synchronized (aggregationLock) {
            if (recoveredDeliveryTradingDays.contains(tradingDay)) {
                return false;
            }
            boolean ownsRecoveryState = !deliveryRecoveryInProgress;
            if (ownsRecoveryState) {
                deliveryRecoveryInProgress = true;
            }
            try {
                initializeAggregateCursors(tradingDay);
                replayUnacknowledgedMinuteBars(tradingDay);
                LocalDateTime latestMinute = latestMinuteTime(tradingDay);
                if (latestMinute != null) {
                    runFixedAggregateCyclesLocked(BarType.MINUTE_5, 5, floorToPeriod(latestMinute.plusMinutes(1), 5));
                    runFixedAggregateCyclesLocked(BarType.HOUR, 60, floorToPeriod(latestMinute.plusMinutes(1), 60));
                    replayClosedTradingDayAggregates(tradingDay);
                    minuteBarStore.saveCheckpoint(recoveryCheckpointKey(tradingDay), latestMinute);
                }
                recoveredDeliveryTradingDays.add(tradingDay);
            } catch (RuntimeException e) {
                markPipelineUnhealthy("persisted bar recovery failed for " + tradingDay + ": " + e.getMessage());
                throw e;
            } finally {
                if (ownsRecoveryState) {
                    deliveryRecoveryInProgress = false;
                }
            }
            return true;
        }
    }

    private LocalDateTime latestMinuteTime(String tradingDay) {
        return minuteBarsBySymbol.values().stream().filter(Objects::nonNull).flatMap(List::stream)
            .filter(Objects::nonNull)
            .filter(bar -> tradingDay.equals(bar.getTradingDay())).map(Bar::getTime)
            .max(LocalDateTime::compareTo).orElse(null);
    }

    private void replayClosedTradingDayAggregates(String tradingDay) {
        LocalDateTime now = LocalDateTime.now(clock);
        emitDueTradingDayAggregates(BarType.TAIL, now, tradingDay);
        emitDueTradingDayAggregates(BarType.DAY, now, tradingDay);
    }

    private void evictTradingDay(String tradingDay) {
        minuteBarsBySymbol.values().forEach(bars -> bars.removeIf(bar -> bar == null || tradingDay.equals(bar.getTradingDay())));
        minuteBarsBySymbol.entrySet().removeIf(entry -> entry.getValue().isEmpty());
        lastMBarMap.entrySet().removeIf(entry -> entry.getValue() == null || tradingDay.equals(entry.getValue().getTradingDay()));
    }

    private void restoreTradingDay(String tradingDay) {
        Map<String, List<Bar>> restored = minuteBarStore.loadTradingDay(tradingDay);
        for (Map.Entry<String, List<Bar>> entry : restored.entrySet()) {
            List<Bar> bars = entry.getValue().stream().filter(Objects::nonNull).map(Bar::copyOf).toList();
            List<Bar> existing = minuteBarsBySymbol.computeIfAbsent(entry.getKey(), ignored -> new ArrayList<>());
            for (Bar bar : bars) {
                if (existing.stream().filter(Objects::nonNull).noneMatch(item -> item.getTime().equals(bar.getTime())
                    && item.getTradingDay().equals(bar.getTradingDay()))) {
                    existing.add(Bar.copyOf(bar));
                }
            }
            existing.sort(Comparator.comparing(Bar::getTime));
            if (!bars.isEmpty()) {
                Bar last = bars.getLast();
                Bar current = lastMBarMap.get(entry.getKey());
                if (current == null || current.getTime().isBefore(last.getTime())) {
                    lastMBarMap.put(entry.getKey(), Bar.copyOf(last));
                }
                LocalDateTime boundary = last.getTime().plusMinutes(1);
                closedBeforeByTradingDay.merge(tradingDay, boundary, Dispatcher::max);
                closingBeforeByTradingDay.merge(tradingDay, boundary, Dispatcher::max);
            }
        }
    }

    private void scheduleBarTasks() {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDateTime nextMinute = now.plusMinutes(1).truncatedTo(ChronoUnit.MINUTES).plusSeconds(1);
        scheduleAtFixedRate(mBarTask(), nextMinute, MINUTE_MILLIS);
        scheduleAtFixedRate(m_5BarTask(), nextPeriod(now, 5).plusSeconds(2), FIVE_MINUTE_MILLIS);
        scheduleAtFixedRate(hBarTask(), nextPeriod(now, 60).plusSeconds(3), HOUR_MILLIS);
    }

    private void scheduleAtFixedRate(Runnable task, LocalDateTime firstRun, long periodMillis) {
        long initialDelayMillis = Math.max(0L, Duration.between(LocalDateTime.now(clock), firstRun).toMillis());
        barScheduler.scheduleAtFixedRate(task, initialDelayMillis, periodMillis, TimeUnit.MILLISECONDS);
    }

    private TimerTask timerTask(String name, Runnable action) {
        return new TimerTask() {
            @Override
            public void run() {
                if (!init) {
                    return;
                }
                try {
                    action.run();
                } catch (Throwable throwable) {
                    markPipelineUnhealthy(name + " task failed: " + throwable.getMessage());
                    log.error("{} task failed", name, throwable);
                }
            }
        };
    }

    private ExecutorService initDispatchExecutor() {
        int workers = Math.max(2, Runtime.getRuntime().availableProcessors());
        int queueCapacity = Math.max(1, strategyList.size());
        ThreadFactory factory = threadFactory("strategy-dispatch-%d", "strategy dispatch");
        return new ThreadPoolExecutor(workers, workers, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(queueCapacity), factory, new ThreadPoolExecutor.AbortPolicy());
    }

    private ScheduledExecutorService initBarScheduler() {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1,
            threadFactory("bar-scheduler-%d", "bar scheduler"));
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }

    private static ThreadFactory threadFactory(String nameFormat, String component) {
        ThreadFactory delegate = new ThreadFactoryBuilder().setNameFormat(nameFormat).setDaemon(true)
            .setUncaughtExceptionHandler((thread, throwable) ->
                log.error("{} uncaught exception", component, throwable))
            .build();
        return runnable -> delegate.newThread(LoggingContext.wrap(runnable));
    }

    @Override
    public synchronized void destroy() {
        if (terminationFuture.isDone()) {
            return;
        }
        if (terminationWatcherStarted) {
            throw new IllegalStateException("dispatcher termination is still pending");
        }
        synchronized (aggregationLock) {
            destroyOwnedResources();
        }
    }

    private void destroyOwnedResources() {
        init = false;
        pipelineHealthy = false;
        healthReason = "dispatcher stopped";

        List<ExecutorService> ownedExecutors = new ArrayList<>();
        List<SerialExecutor> mailboxes;
        synchronized (publicationLock) {
            mailboxes = new ArrayList<>(strategyMailboxes.values());
            mailboxes.forEach(SerialExecutor::close);
            strategyMailboxes.clear();
        }
        boolean schedulerTerminated = shutdownOwned(barScheduler, "bar scheduler", ownedExecutors);
        barScheduler = null;
        CompletableFuture<Void> callbacksDrained = CompletableFuture.allOf(mailboxes.stream()
            .map(SerialExecutor::drainFuture).toArray(CompletableFuture[]::new));
        if (!awaitCallbackDrain(callbacksDrained)) {
            ExecutorService pendingDispatchExecutor = dispatchExecutor;
            dispatchExecutor = null;
            startDrainTerminationWatcher(callbacksDrained, pendingDispatchExecutor, ownedExecutors);
            throw new IllegalStateException("strategy callbacks did not drain within timeout");
        }
        boolean dispatchTerminated = shutdownOwned(dispatchExecutor, "dispatch executor", ownedExecutors);
        dispatchExecutor = null;

        if (!schedulerTerminated || !dispatchTerminated) {
            startTerminationWatcher(ownedExecutors);
            throw new IllegalStateException("dispatcher executors did not stop within timeout");
        }
        terminationFuture.complete(null);
        log.info("Dispatcher destroy success");
    }

    private static boolean awaitCallbackDrain(CompletableFuture<Void> callbacksDrained) {
        try {
            callbacksDrained.get(EXECUTOR_SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException e) {
            throw new IllegalStateException("strategy callback drain failed", e.getCause());
        } catch (TimeoutException e) {
            return false;
        }
    }

    private void startDrainTerminationWatcher(CompletableFuture<Void> callbacksDrained,
        ExecutorService pendingDispatchExecutor, List<ExecutorService> alreadyShuttingDown) {
        terminationWatcherStarted = true;
        Thread watcher = new Thread(LoggingContext.wrap(() -> {
            try {
                callbacksDrained.join();
                if (pendingDispatchExecutor != null) {
                    pendingDispatchExecutor.shutdown();
                    while (!pendingDispatchExecutor.awaitTermination(1, TimeUnit.DAYS)) {
                        // 持续等待 Strategy 回调线程退出，App 在此期间保留 Strategy 依赖。
                    }
                }
                for (ExecutorService executor : alreadyShuttingDown) {
                    while (!executor.awaitTermination(1, TimeUnit.DAYS)) {
                        // 持续等待已发起关闭的资源退出。
                    }
                }
                terminationFuture.complete(null);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                terminationFuture.completeExceptionally(e);
            } catch (RuntimeException e) {
                terminationFuture.completeExceptionally(e);
            }
        }), "dispatcher-drain-watcher");
        watcher.setDaemon(true);
        watcher.setUncaughtExceptionHandler((thread, throwable) -> terminationFuture.completeExceptionally(throwable));
        watcher.start();
    }

    /**
     * 返回所有 Dispatcher executor 完全停止的 Future。
     *
     * @return 终止 Future
     */
    public CompletableFuture<Void> terminationFuture() {
        return terminationFuture;
    }

    private static boolean shutdownOwned(ExecutorService executor, String name, List<ExecutorService> owned) {
        if (executor == null) {
            return true;
        }
        owned.add(executor);
        executor.shutdownNow();
        try {
            boolean terminated = executor.awaitTermination(EXECUTOR_SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!terminated) {
                log.warn("{} did not terminate within {} seconds", name, EXECUTOR_SHUTDOWN_TIMEOUT_SECONDS);
            }
            return terminated;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("interrupted while shutting down {}", name, e);
            return false;
        }
    }

    private synchronized void startTerminationWatcher(List<ExecutorService> executors) {
        if (terminationWatcherStarted) {
            return;
        }
        terminationWatcherStarted = true;
        Thread watcher = new Thread(LoggingContext.wrap(() -> {
            try {
                for (ExecutorService executor : executors) {
                    while (!executor.awaitTermination(1, TimeUnit.DAYS)) {
                        log.warn("still waiting for dispatcher executor termination");
                    }
                }
                terminationFuture.complete(null);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                terminationFuture.completeExceptionally(e);
            }
        }), "dispatcher-termination-watcher");
        watcher.setDaemon(true);
        watcher.setUncaughtExceptionHandler((thread, throwable) -> terminationFuture.completeExceptionally(throwable));
        watcher.start();
    }

    private Object symbolLock(MinuteSeriesKey seriesKey) {
        synchronized (publicationLock) {
            return symbolLocks.computeIfAbsent(seriesKey, ignored -> new Object());
        }
    }

    private void evictInactiveSeriesStateLocked() {
        String current = activeTradingDay;
        if (current == null) {
            return;
        }
        Set<String> pendingTradingDays = tickWindows.keySet().stream().map(MinuteSeriesKey::tradingDay)
            .collect(java.util.stream.Collectors.toSet());
        lastAcceptedTicks.keySet().removeIf(key -> !current.equals(key.tradingDay())
            && !pendingTradingDays.contains(key.tradingDay()));
        symbolLocks.keySet().removeIf(key -> !current.equals(key.tradingDay())
            && !pendingTradingDays.contains(key.tradingDay()));
    }

    private String currentTradingDay() {
        String latestTickTradingDay = activeTradingDay;
        if (latestTickTradingDay != null) {
            return latestTickTradingDay;
        }
        try {
            App app = App.instance();
            LocalDateTime tradingDay = app == null ? null : app.tradingDay();
            return tradingDay == null ? null : TimeUtils.formatDate(tradingDay);
        } catch (RuntimeException e) {
            log.warn("trading day is not available yet", e);
            return null;
        }
    }

    private static java.nio.file.Path defaultStoreRoot() {
        App app = App.instance();
        if (app == null) {
            throw new IllegalStateException("App must be configured before Dispatcher construction");
        }
        return java.nio.file.Path.of(System.getProperty("user.home"), ".valiant", app.name(), "data", "mBar");
    }

    private static long configuredMaxTickAgeSeconds() {
        App app = App.instance();
        if (app == null || app.config() == null) {
            return DEFAULT_MAX_TICK_AGE_SECONDS;
        }
        Long configured = app.config().getLong("marketDataMaxTickAgeSeconds");
        return configured == null || configured <= 0 ? DEFAULT_MAX_TICK_AGE_SECONDS : configured;
    }

    private static LocalDateTime minuteOf(LocalDateTime time) {
        return time.truncatedTo(ChronoUnit.MINUTES);
    }

    private static LocalDateTime floorToPeriod(LocalDateTime time, int periodMinutes) {
        LocalDateTime hour = time.truncatedTo(ChronoUnit.HOURS);
        int minute = (time.getMinute() / periodMinutes) * periodMinutes;
        return hour.plusMinutes(minute);
    }

    private static LocalDateTime nextPeriod(LocalDateTime now, int periodMinutes) {
        return floorToPeriod(now, periodMinutes).plusMinutes(periodMinutes);
    }

    private static LocalDateTime max(LocalDateTime left, LocalDateTime right) {
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        return left.isAfter(right) ? left : right;
    }

    private static String aggregateKey(BarType type, String symbol, LocalDateTime start) {
        return type + "|" + symbol + "|" + start;
    }

    private static String checkpointKey(BarType type, String tradingDay) {
        return "delivery-" + type + "-" + tradingDay;
    }

    private static String checkpointKey(BarType type, String tradingDay, String symbol) {
        return symbol == null ? checkpointKey(type, tradingDay)
            : checkpointKey(type, tradingDay) + "-" + symbol;
    }

    private static String readinessCheckpointKey(BarType type, String tradingDay) {
        return "ready-" + type + "-" + tradingDay;
    }

    private static String readinessCheckpointKey(BarType type, String tradingDay, String symbol) {
        return readinessCheckpointKey(type, tradingDay) + "-" + symbol;
    }

    private static String recoveryCheckpointKey(String tradingDay) {
        return "recovered-" + tradingDay;
    }

    private final class BatchAcknowledgement {

        private final List<Bar> batch;

        private final AtomicInteger remaining;

        private final AtomicBoolean successful = new AtomicBoolean(true);

        private final AtomicBoolean finalized = new AtomicBoolean();

        private final CompletableFuture<Void> completion = new CompletableFuture<>();

        private BatchAcknowledgement(List<Bar> batch, int consumerCount) {
            this.batch = batch.stream().map(Bar::copyOf).toList();
            this.remaining = new AtomicInteger(consumerCount);
        }

        private void complete(boolean success) {
            if (!success) {
                successful.set(false);
                deliveryCheckpointBlocked.set(true);
            }
            boolean allCompleted = remaining.get() == 0 || remaining.decrementAndGet() == 0;
            if (!allCompleted || !finalized.compareAndSet(false, true)) {
                return;
            }
            if (successful.get()) {
                if (saveDeliveryCheckpoint(batch)) {
                    completion.complete(null);
                } else {
                    completion.completeExceptionally(new IllegalStateException("bar delivery checkpoint failed"));
                }
            } else {
                markPipelineUnhealthy("strategy callback failed before delivery checkpoint");
                completion.completeExceptionally(new IllegalStateException("strategy callback failed"));
            }
        }

        private CompletableFuture<Void> completion() {
            return completion;
        }
    }

    private record MinuteSeriesKey(String tradingDay, String symbol) {
    }

    private record MinuteCandidate(MinuteSeriesKey seriesKey, LocalDateTime minute, List<Tick> ticks,
        TickBaseline baseline) {
    }

    private record MinuteWindowKey(MinuteSeriesKey seriesKey, LocalDateTime minute) {
    }

    private record TickBaseline(int volume, double turnover, int openInterest) {
    }

    private record MinuteBatchKey(String tradingDay, LocalDateTime minute) implements Comparable<MinuteBatchKey> {

        @Override
        public int compareTo(MinuteBatchKey other) {
            int tradingDayOrder = tradingDay.compareTo(other.tradingDay);
            return tradingDayOrder != 0 ? tradingDayOrder : minute.compareTo(other.minute);
        }
    }

    private record DeliveryStreamKey(BarType type, String tradingDay, String symbol) {
    }

    private record TradingDayAggregateWindow(BarType type, String tradingDay, LocalDateTime cutoff)
        implements Comparable<TradingDayAggregateWindow> {

        @Override
        public int compareTo(TradingDayAggregateWindow other) {
            int typeOrder = type.compareTo(other.type);
            if (typeOrder != 0) {
                return typeOrder;
            }
            int tradingDayOrder = tradingDay.compareTo(other.tradingDay);
            return tradingDayOrder != 0 ? tradingDayOrder : cutoff.compareTo(other.cutoff);
        }
    }

    /**
     * Dispatcher 健康状态快照。
     *
     * @param healthy 是否可用于开仓
     * @param pipelineHealthy Tick 与回调管线是否健康
     * @param storageHealthy 分钟 Bar 权威日志是否健康
     * @param reason 最近健康状态原因
     * @param rejectedTicks 非法或陈旧 Tick 数
     * @param duplicateTicks 重复 Tick 数
     * @param lateTicks 迟到 Tick 数
     * @param strategyErrors Strategy 回调异常数
     * @param persistedMinuteBars 已确认分钟 Bar 数
     * @param pendingTicks 内存中待关闭 Tick 数
     * @param maximumMailboxDepth 最大 Strategy mailbox 深度
     * @param maximumMailboxAgeMillis 最老 Strategy 事件等待时间
     * @param pendingWindowCount 待关闭事件时间窗口数
     * @param lastPersistenceDurationMillis 最近一分钟批次持久化耗时
     * @param lastSchedulerDelayMillis 最近分钟调度跨窗延迟
     * @param lastTickTimes 每合约最后有效事件时间
     */
    public record HealthSnapshot(boolean healthy, boolean pipelineHealthy, boolean storageHealthy, String reason,
        long rejectedTicks, long duplicateTicks, long lateTicks, long strategyErrors, long persistedMinuteBars,
        long pendingTicks, int maximumMailboxDepth, long maximumMailboxAgeMillis,
        int pendingWindowCount, long lastPersistenceDurationMillis, long lastSchedulerDelayMillis,
        Map<String, LocalDateTime> lastTickTimes) {
    }

    static final class SerialExecutor implements Executor {

        private final Queue<QueuedTask> tasks = new ArrayDeque<>();

        private final Executor executor;

        private final Semaphore capacity;

        private final CompletableFuture<Void> drainFuture = new CompletableFuture<>();

        private QueuedTask active;

        private boolean closed;

        SerialExecutor(Executor executor) {
            this(executor, MAX_PENDING_EVENTS_PER_STRATEGY);
        }

        SerialExecutor(Executor executor, int maximumPendingEvents) {
            this.executor = executor;
            this.capacity = new Semaphore(maximumPendingEvents);
        }

        @Override
        public void execute(Runnable command) {
            reserveCapacity();
            executeReserved(command);
        }

        private void reserveCapacity() {
            reserveCapacity(1);
        }

        private void reserveCapacity(int eventCount) {
            if (eventCount <= 0) {
                throw new IllegalArgumentException("eventCount must be positive");
            }
            synchronized (this) {
                if (closed) {
                    throw new RejectedExecutionException("serial executor is closed");
                }
            }
            if (!capacity.tryAcquire(eventCount)) {
                throw new RejectedExecutionException("serial executor queue is full");
            }
        }

        private synchronized void executeReserved(Runnable command) {
            executeReserved(command, 1);
        }

        private synchronized void executeReserved(Runnable command, int eventCount) {
            if (closed) {
                capacity.release(eventCount);
                throw new RejectedExecutionException("serial executor is closed");
            }
            Runnable guardedCommand = () -> {
                try {
                    command.run();
                } finally {
                    capacity.release(eventCount);
                    scheduleNext();
                }
            };
            tasks.offer(new QueuedTask(guardedCommand, System.nanoTime(), eventCount));
            if (active == null) {
                scheduleNext();
            }
        }

        private void releaseReservedCapacity() {
            capacity.release();
        }

        private void releaseReservedCapacity(int eventCount) {
            capacity.release(eventCount);
        }

        private synchronized void scheduleNext() {
            active = tasks.poll();
            if (active == null) {
                if (closed) {
                    drainFuture.complete(null);
                }
                return;
            }
            try {
                executor.execute(active.command());
            } catch (RejectedExecutionException e) {
                capacity.release(active.eventCount());
                active = null;
                int queuedEventCount = tasks.stream().mapToInt(QueuedTask::eventCount).sum();
                tasks.clear();
                capacity.release(queuedEventCount);
                closed = true;
                drainFuture.completeExceptionally(e);
                throw e;
            }
        }

        private synchronized void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (active == null && tasks.isEmpty()) {
                drainFuture.complete(null);
            }
        }

        private CompletableFuture<Void> drainFuture() {
            return drainFuture;
        }

        private synchronized int pendingCount() {
            return tasks.stream().mapToInt(QueuedTask::eventCount).sum()
                + (active == null ? 0 : active.eventCount());
        }

        private synchronized long oldestEventAgeMillis() {
            QueuedTask oldest = active == null ? tasks.peek() : active;
            if (oldest == null) {
                return 0L;
            }
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - oldest.enqueuedNanos());
        }

        private record QueuedTask(Runnable command, long enqueuedNanos, int eventCount) {
        }
    }
}
