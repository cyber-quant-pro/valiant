package com.cyberquant.valiant.adapter;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.gallant.*;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.logging.LoggingContext;
import com.cyberquant.valiant.LifeCycle;
import com.cyberquant.valiant.tool.Dispatcher;
import com.cyberquant.valiant.tool.RenkoDispatcher;
import com.cyberquant.valiant.type.Tick;
import com.cyberquant.valiant.type.Order;
import com.cyberquant.valiant.type.Trade;
import com.cyberquant.valiant.utils.SymbolUtils;
import com.google.common.collect.Lists;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntSupplier;

import static com.cyberquant.valiant.utils.RequestUtils.*;


@Slf4j
public class MdApi implements LifeCycle {

    private static final int REGISTER_FRONT_REQ_ID = -2000;

    private static final int USER_LOGIN_REQ_ID = -2003;

    private static final int USER_LOGOUT_REQ_ID = -2004;

    private static final long DEFAULT_MAX_MARKET_SILENCE_SECONDS = 30;

    private static final int RECOVERY_QUEUE_CAPACITY = 8;

    private static final int MAX_RECOVERY_ATTEMPTS = 3;

    private static final long RECOVERY_BASE_DELAY_MILLIS = 500;

    private static final long RECOVERY_SHUTDOWN_TIMEOUT_SECONDS = 5;

    private static final long UNSUBSCRIBE_TIMEOUT_SECONDS = 5;

    private final Semaphore subscribePermit = new Semaphore(1);

    private final Semaphore unsubscribePermit = new Semaphore(1);

    private App app;

    private CThostFtdcMdApi api;
    private CtpTickCallback spi;

    private JSONObject connectInfo;

    private final Set<String> subscribed = ConcurrentHashMap.newKeySet();

    private final Set<String> readySymbols = ConcurrentHashMap.newKeySet();

    private final Set<String> rejectedSymbols = ConcurrentHashMap.newKeySet();

    private final Set<String> uncertainUnsubscriptionSymbols = ConcurrentHashMap.newKeySet();

    private final ConcurrentHashMap<String, Long> lastTickArrivalMillis = new ConcurrentHashMap<>();

    private final AtomicBoolean initialConnection = new AtomicBoolean(true);

    private final AtomicLong connectionEpoch = new AtomicLong();

    private final AtomicLong recoveryAttemptCount = new AtomicLong();

    private final java.util.concurrent.atomic.AtomicInteger activeLoginRequestId =
        new java.util.concurrent.atomic.AtomicInteger();

    private Dispatcher dispatcher;

    private RenkoDispatcher renkoDispatcher;

    private volatile CompletableFuture<Void> shutdownCompletion = CompletableFuture.completedFuture(null);

    private volatile ConnectionState connectionState = ConnectionState.CREATED;

    private volatile String connectionReason = "not initialized";

    private ExecutorService recoveryExecutor;

    private PendingSubscription activeSubscription;

    private PendingUnsubscription activeUnsubscription;

    private final long maxMarketSilenceSeconds;

    private final boolean requireAllSubscribedFresh;


    public MdApi(App app) {
        this.app = app;
        this.connectInfo = app.config().getJSONObject("connectInfo");
        Long configuredSilence = app.config().getLong("marketDataMaxSilenceSeconds");
        this.maxMarketSilenceSeconds = configuredSilence == null || configuredSilence <= 0
            ? DEFAULT_MAX_MARKET_SILENCE_SECONDS
            : configuredSilence;
        Boolean configuredRequireAll = app.config().getBoolean("marketDataRequireAllSubscribedFresh");
        this.requireAllSubscribedFresh = configuredRequireAll == null || configuredRequireAll;
    }

    @SneakyThrows
    @Override
    public void init() {

        recoveryExecutor = initRecoveryExecutor();
        transition(ConnectionState.CONNECTING, "waiting for market data front");

        //目前使用的ctp4j已经默认加载了动态链接库，但是必须要有种方法，能够强制替换这个库，使用对应的库
        Optional<String> mdLibPath = Optional.ofNullable(app.config().getJSONObject("connectInfo"))
                .map(c->c.getString("mdLibPath"));
        mdLibPath.ifPresent(System::load);

        api = CThostFtdcMdApi.CreateFtdcMdApi();
        spi = new CtpTickCallback(api);
        api.RegisterSpi(spi);

        log.info("md address:{}", connectInfo.getString("mdAddress"));
        log.info("md api version:{}", CThostFtdcMdApi.GetApiVersion());
        log.info("trading day:{}", api.GetTradingDay());

        CompletableFuture<Void> f = registerFront();
        api.Init();

        //等到前置机响应完成，则自动登录
        f.join();
        log.info("md address connect success");

        //素质三连：自动登录
        justDo(userLogin());
        LoggingContext.updateTradingDay(api.GetTradingDay());
        transition(ConnectionState.AUTHENTICATED, "market data login succeeded");
        log.info("user login success");

        log.info("maApi init success");

    }

    /**
     * 开始分发行情
     */
    public void startDispatch(){
        dispatcher = new Dispatcher(app.strategyList());
        try {
            dispatcher.init();
        } catch (RuntimeException e) {
            Dispatcher failedDispatcher = dispatcher;
            dispatcher = null;
            try {
                failedDispatcher.destroy();
            } catch (RuntimeException destroyFailure) {
                e.addSuppressed(destroyFailure);
            }
            throw e;
        }

        renkoDispatcher = new RenkoDispatcher(app.strategyList());
        renkoDispatcher.init();
        transition(subscribed.isEmpty() ? ConnectionState.AUTHENTICATED : ConnectionState.AWAITING_TICK,
            subscribed.isEmpty() ? "no market data subscription" : "waiting for first fresh tick");
    }



    @Override
    public void destroy() {
        CompletableFuture<Void> shutdownSignal = new CompletableFuture<>();
        shutdownCompletion = shutdownSignal;
        RuntimeException destroyFailure = null;
        ExecutorService currentRecoveryExecutor;
        synchronized (this) {
            transition(ConnectionState.STOPPED, "market data API is stopping");
            connectionEpoch.incrementAndGet();
            readySymbols.clear();
            lastTickArrivalMillis.clear();
            failActiveSubscription(new IllegalStateException("market data API is stopping"));
            failActiveUnsubscription(new IllegalStateException("market data API is stopping"));
            currentRecoveryExecutor = recoveryExecutor;
            recoveryExecutor = null;
        }
        boolean recoveryTerminated = true;
        CompletableFuture<Void> recoveryTermination = CompletableFuture.completedFuture(null);
        if (currentRecoveryExecutor != null) {
            currentRecoveryExecutor.shutdownNow();
            recoveryTerminated = awaitRecoveryTermination(currentRecoveryExecutor);
            if (!recoveryTerminated) {
                destroyFailure = new IllegalStateException("market data recovery executor did not terminate");
                recoveryTermination = watchRecoveryTermination(currentRecoveryExecutor);
            }
        }
        CompletableFuture<Void> dispatcherTermination = CompletableFuture.completedFuture(null);
        Dispatcher currentDispatcher = dispatcher;
        dispatcher = null;
        if(currentDispatcher != null) {
            try {
                currentDispatcher.destroy();
            } catch (RuntimeException e) {
                destroyFailure = mergeFailure(destroyFailure, e);
            } finally {
                dispatcherTermination = currentDispatcher.terminationFuture();
            }
        }
        RenkoDispatcher currentRenkoDispatcher = renkoDispatcher;
        renkoDispatcher = null;
        if (currentRenkoDispatcher != null) {
            try {
                currentRenkoDispatcher.destroy();
            } catch (RuntimeException e) {
                destroyFailure = mergeFailure(destroyFailure, e);
            }
        }
        CompletableFuture<Void> nativeRelease = recoveryTermination;
        if (recoveryTerminated) {
            try {
                releaseApi();
                nativeRelease = CompletableFuture.completedFuture(null);
            } catch (RuntimeException e) {
                destroyFailure = mergeFailure(destroyFailure, e);
                nativeRelease = CompletableFuture.failedFuture(e);
            }
        }
        CompletableFuture.allOf(dispatcherTermination, nativeRelease).whenComplete((ignored, throwable) -> {
            if (throwable == null) {
                shutdownSignal.complete(null);
            } else {
                shutdownSignal.completeExceptionally(throwable);
            }
        });
        if (destroyFailure != null) {
            throw destroyFailure;
        }
        log.info("mdApi destroy success");
    }

    public CompletableFuture<Void> shutdownCompletion() {
        return shutdownCompletion;
    }

    public String getTradingDay() {
        CThostFtdcMdApi currentApi = api;
        return currentApi == null ? null : currentApi.GetTradingDay();
    }

    public CompletableFuture<Void> registerFront() {
        CTPRequest req = reqId -> {
            String mdAddress = connectInfo.getString("mdAddress");
            String[] address = mdAddress.split(",");
            for (String addr : address) {
                api.RegisterFront(addr);
            }
            return 0;
        };
        return run(req, REGISTER_FRONT_REQ_ID);
    }

    public CompletableFuture<Void> userLogin() {
        CThostFtdcReqUserLoginField req = new CThostFtdcReqUserLoginField();
        req.setUserID(connectInfo.getString("userId"));
        req.setBrokerID(connectInfo.getString("brokerId"));
        req.setPassword(connectInfo.getString("password"));
        int requestId = USER_LOGIN_REQ_ID;
        activeLoginRequestId.set(requestId);
        CompletableFuture<Void> login = run(id -> api.ReqUserLogin(req, id), requestId);
        login.whenComplete((ignored, throwable) -> activeLoginRequestId.compareAndSet(requestId, 0));
        return login;
    }

    @SneakyThrows
    public CompletableFuture<Void> subscribe(List<String> symbols) {

        if (CollectionUtils.isEmpty(symbols)) {
            return CompletableFuture.completedFuture(null);
        }
        List<String> requestedSymbols = List.copyOf(symbols);
        if (requestedSymbols.stream().anyMatch(uncertainUnsubscriptionSymbols::contains)) {
            throw new IllegalStateException("subscription is blocked until reconnect after uncertain unsubscription");
        }
        CompletableFuture<Void> result = new CompletableFuture<>();
        ExecutorService executor;
        long subscriptionEpoch;
        synchronized (this) {
            executor = recoveryExecutor;
            if (connectionState == ConnectionState.STOPPED || executor == null || executor.isShutdown()) {
                result.completeExceptionally(new IllegalStateException("market data API is not running"));
                return result;
            }
            subscriptionEpoch = connectionEpoch.get();
            subscribed.addAll(requestedSymbols);
            rejectedSymbols.removeAll(requestedSymbols);
            readySymbols.removeAll(requestedSymbols);
        }
        try {
            executor.execute(() -> {
                try {
                    subscribeSynchronously(requestedSymbols, subscriptionEpoch);
                    synchronized (MdApi.this) {
                        boolean sameConnection = connectionEpoch.get() == subscriptionEpoch;
                        // A collector may add thousands of symbols in small batches.  Once a
                        // fresh tick has established READY, later batches must not repeatedly
                        // reset the connection to AWAITING_TICK and make health flap.
                        boolean connectedState = connectionState == ConnectionState.AUTHENTICATED
                            || connectionState == ConnectionState.AWAITING_TICK;
                        if (sameConnection && connectedState) {
                            transition(ConnectionState.AWAITING_TICK, "subscription restored; waiting for fresh tick");
                        }
                    }
                    result.complete(null);
                } catch (Throwable throwable) {
                    result.completeExceptionally(throwable);
                }
            });
        } catch (RejectedExecutionException e) {
            result.completeExceptionally(e);
        }
        return result;
    }

    private void subscribeSynchronously(List<String> symbols, long subscriptionEpoch) {
        boolean acquired = false;
        try {
            subscribePermit.acquire();
            acquired = true;
            List<List<String>> splits = Lists.partition(symbols, 20);
            for (List<String> split : splits) {
                subscribeNow(split, subscriptionEpoch);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("interrupted while subscribing market data", e);
        } finally {
            if (acquired) {
                subscribePermit.release();
            }
        }
    }

    private void subscribeNow(List<String> symbols, long subscriptionEpoch) {
        PendingSubscription pending = new PendingSubscription(subscriptionEpoch, Set.copyOf(symbols));
        synchronized (this) {
            if (connectionState == ConnectionState.STOPPED || connectionEpoch.get() != subscriptionEpoch) {
                throw new IllegalStateException("market data connection changed before subscription submission");
            }
            if (activeSubscription != null) {
                throw new IllegalStateException("another market data subscription batch is active");
            }
            activeSubscription = pending;
        }
        try {
            int result = api.SubscribeMarketData(symbols.toArray(new String[0]), symbols.size());
            if (result != 0) {
                throw new RuntimeException("subscribe failed, result=" + result);
            }
            justDo(pending.completion());
            Thread.sleep(300);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("interrupted while rate-limiting market data subscription", e);
        } finally {
            synchronized (this) {
                if (activeSubscription == pending) {
                    activeSubscription = null;
                }
            }
        }
    }

    public CompletableFuture<Void> subscribe(String symbol) {
        return this.subscribe(Lists.newArrayList(symbol));
    }

    @SneakyThrows
    public CompletableFuture<Void> unsubscribe(List<String> symbols) {
        if (CollectionUtils.isEmpty(symbols)) {
            return CompletableFuture.completedFuture(null);
        }
        List<String> requestedSymbols = symbols.stream().distinct().filter(subscribed::remove).toList();
        if (requestedSymbols.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        rejectedSymbols.removeAll(requestedSymbols);
        readySymbols.removeAll(requestedSymbols);
        requestedSymbols.forEach(lastTickArrivalMillis::remove);
        unsubscribePermit.acquire();
        try {
            PendingUnsubscription pending = beginUnsubscription(requestedSymbols, connectionEpoch.get());
            return pending.completion().orTimeout(UNSUBSCRIBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .whenComplete((ignored, throwable) -> {
                    if (throwable instanceof java.util.concurrent.TimeoutException) {
                        synchronized (MdApi.this) {
                            if (connectionEpoch.get() == pending.epoch()
                                && connectionState != ConnectionState.STOPPED) {
                                uncertainUnsubscriptionSymbols.addAll(pending.symbols());
                                transition(ConnectionState.DEGRADED,
                                    "market data unsubscription timed out; reconnect is required");
                            }
                        }
                    }
                    clearActiveUnsubscription(pending);
                    unsubscribePermit.release();
                });
        } catch (RuntimeException | Error e) {
            unsubscribePermit.release();
            throw e;
        }
    }

    public CompletableFuture<Void> unsubscribe(String symbol) {
        return this.unsubscribe(Lists.newArrayList(symbol));
    }

    /**
     * 判断指定合约行情是否可用于开仓。
     *
     * @param localSymbol 合约或本地合约编码
     * @return true 表示连接、订阅、Tick 新鲜度和 Bar 管线均健康
     */
    public synchronized boolean isTradingReady(String localSymbol) {
        if (connectionState != ConnectionState.READY || dispatcher == null || !dispatcher.isHealthy()) {
            return false;
        }
        String symbol = SymbolUtils.symbol(localSymbol);
        if (!dispatcher.isSymbolBarReady(symbol)) {
            return false;
        }
        if (!subscribed.contains(symbol) || !readySymbols.contains(symbol)) {
            return false;
        }
        Long lastArrival = lastTickArrivalMillis.get(symbol);
        if (lastArrival == null) {
            return false;
        }
        long silenceMillis = System.currentTimeMillis() - lastArrival;
        if (silenceMillis < 0 || silenceMillis > TimeUnit.SECONDS.toMillis(maxMarketSilenceSeconds)) {
            return false;
        }
        LocalDateTime eventTime = dispatcher.healthSnapshot().lastTickTimes().get(symbol);
        if (eventTime == null) {
            return false;
        }
        long eventAgeMillis = Math.abs(java.time.Duration.between(eventTime, LocalDateTime.now()).toMillis());
        return eventAgeMillis <= TimeUnit.SECONDS.toMillis(maxMarketSilenceSeconds);
    }

    /**
     * 在与断线状态迁移互斥的最终提交边界内执行开仓报单。
     *
     * @param symbol 合约
     * @param submitter 原生报单调用
     * @return 原生调用结果
     */
    public synchronized int executeWithTradingGuard(String symbol, IntSupplier submitter) {
        if (!isTradingReady(symbol)) {
            throw new IllegalStateException("opening position is blocked because market data is not ready");
        }
        return dispatcher.executeIfHealthy(submitter);
    }

    public synchronized boolean isStrategyDispatchReady() {
        return dispatcher != null;
    }

    public void dispatch(Order order) {
        Dispatcher currentDispatcher = dispatcher;
        if (currentDispatcher == null) {
            throw new IllegalStateException("strategy dispatcher is not ready");
        }
        currentDispatcher.dispatch(order);
    }

    public void dispatch(Trade trade) {
        Dispatcher currentDispatcher = dispatcher;
        if (currentDispatcher == null) {
            throw new IllegalStateException("strategy dispatcher is not ready");
        }
        currentDispatcher.dispatch(trade);
    }

    /**
     * 返回行情连接与数据健康状态。
     *
     * @return 健康快照
     */
    public MarketDataHealth healthSnapshot() {
        Dispatcher.HealthSnapshot dispatcherHealth = dispatcher == null ? null : dispatcher.healthSnapshot();
        Set<String> subscribedSnapshot = Set.copyOf(subscribed);
        Set<String> readySnapshot = Set.copyOf(readySymbols);
        Map<String, Long> arrivalSnapshot = Map.copyOf(lastTickArrivalMillis);
        ConnectionState stateSnapshot = connectionState;
        String reasonSnapshot = connectionReason;
        boolean marketDataStale = requireAllSubscribedFresh
            ? subscribedSnapshot.stream().anyMatch(symbol -> !isSymbolFresh(symbol, readySnapshot, arrivalSnapshot,
                dispatcherHealth))
            : subscribedSnapshot.stream().noneMatch(symbol -> isSymbolFresh(symbol, readySnapshot, arrivalSnapshot,
                dispatcherHealth));
        if (stateSnapshot == ConnectionState.READY && marketDataStale) {
            stateSnapshot = ConnectionState.DEGRADED;
            reasonSnapshot = requireAllSubscribedFresh
                ? "one or more subscribed symbols have stale market data"
                : "no subscribed symbol has fresh market data";
        }
        return new MarketDataHealth(stateSnapshot, reasonSnapshot, subscribedSnapshot,
            readySnapshot, arrivalSnapshot, connectionEpoch.get(),
            recoveryAttemptCount.get(), dispatcherHealth);
    }

    private boolean isSymbolFresh(String symbol, Set<String> readySnapshot, Map<String, Long> arrivalSnapshot,
        Dispatcher.HealthSnapshot dispatcherHealth) {
        if (!readySnapshot.contains(symbol) || dispatcherHealth == null || !dispatcherHealth.healthy()) {
            return false;
        }
        if (dispatcher == null || !dispatcher.isSymbolBarReady(symbol)) {
            return false;
        }
        Long arrival = arrivalSnapshot.get(symbol);
        LocalDateTime eventTime = dispatcherHealth.lastTickTimes().get(symbol);
        if (arrival == null || eventTime == null) {
            return false;
        }
        long allowedMillis = TimeUnit.SECONDS.toMillis(maxMarketSilenceSeconds);
        long arrivalAge = System.currentTimeMillis() - arrival;
        long eventAge = Math.abs(java.time.Duration.between(eventTime, LocalDateTime.now()).toMillis());
        return arrivalAge >= 0 && arrivalAge <= allowedMillis && eventAge <= allowedMillis;
    }

    private ExecutorService initRecoveryExecutor() {
        ThreadFactory delegate = new ThreadFactoryBuilder().setNameFormat("md-recovery-%d").setDaemon(true)
            .setUncaughtExceptionHandler((thread, throwable) -> log.error("market data recovery failed", throwable))
            .build();
        ThreadFactory threadFactory = runnable -> delegate.newThread(LoggingContext.wrap(runnable));
        return new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(RECOVERY_QUEUE_CAPACITY), threadFactory, new ThreadPoolExecutor.AbortPolicy());
    }

    private void recoverAfterReconnect(long recoveryEpoch) {
        Throwable lastFailure = null;
        for (int attempt = 1; attempt <= MAX_RECOVERY_ATTEMPTS; attempt++) {
            recoveryAttemptCount.incrementAndGet();
            try {
                synchronized (this) {
                    if (connectionState == ConnectionState.STOPPED || connectionEpoch.get() != recoveryEpoch) {
                        return;
                    }
                    transition(ConnectionState.RECOVERING, "market data front reconnected; logging in");
                }
                justDo(userLogin());
                List<String> restoredSymbols = subscribed.stream().filter(symbol -> !rejectedSymbols.contains(symbol))
                    .toList();
                if (!restoredSymbols.isEmpty()) {
                    subscribeSynchronously(restoredSymbols, recoveryEpoch);
                }
                List<String> desiredAfterRestore = subscribed.stream()
                    .filter(symbol -> !rejectedSymbols.contains(symbol)).toList();
                List<String> removedDuringRestore = restoredSymbols.stream()
                    .filter(symbol -> !desiredAfterRestore.contains(symbol)).toList();
                List<String> addedDuringRestore = desiredAfterRestore.stream()
                    .filter(symbol -> !restoredSymbols.contains(symbol)).toList();
                if (!removedDuringRestore.isEmpty()) {
                    unsubscribeSynchronously(removedDuringRestore);
                }
                if (!addedDuringRestore.isEmpty()) {
                    subscribeSynchronously(addedDuringRestore, recoveryEpoch);
                }
                synchronized (this) {
                    if (connectionState == ConnectionState.STOPPED || connectionEpoch.get() != recoveryEpoch) {
                        return;
                    }
                    readySymbols.clear();
                    lastTickArrivalMillis.clear();
                    ConnectionState state = desiredAfterRestore.isEmpty()
                        ? ConnectionState.AUTHENTICATED
                        : ConnectionState.AWAITING_TICK;
                    String reason = desiredAfterRestore.isEmpty()
                        ? "reconnected without subscriptions"
                        : "subscriptions restored; waiting for fresh tick";
                    transition(state, reason);
                }
                return;
            } catch (Throwable throwable) {
                lastFailure = throwable;
                if (!waitBeforeRecoveryRetry(attempt, recoveryEpoch)) {
                    return;
                }
            }
        }
        synchronized (this) {
            if (connectionState != ConnectionState.STOPPED && connectionEpoch.get() == recoveryEpoch) {
                String message = lastFailure == null ? "unknown" : lastFailure.getMessage();
                transition(ConnectionState.DEGRADED, "market data recovery failed: " + message);
            }
        }
        log.error("market data recovery exhausted retries", lastFailure);
    }

    private boolean waitBeforeRecoveryRetry(int attempt, long recoveryEpoch) {
        if (attempt >= MAX_RECOVERY_ATTEMPTS) {
            return true;
        }
        long delayMillis = RECOVERY_BASE_DELAY_MILLIS * (1L << (attempt - 1));
        try {
            Thread.sleep(delayMillis);
            return connectionEpoch.get() == recoveryEpoch && connectionState != ConnectionState.STOPPED;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void unsubscribeSynchronously(List<String> symbols) {
        boolean acquired = false;
        PendingUnsubscription pending = null;
        try {
            unsubscribePermit.acquire();
            acquired = true;
            pending = beginUnsubscription(symbols, connectionEpoch.get());
            justDo(pending.completion());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("interrupted while restoring market data unsubscription", e);
        } finally {
            clearActiveUnsubscription(pending);
            if (acquired) {
                unsubscribePermit.release();
            }
        }
    }

    private static boolean awaitRecoveryTermination(ExecutorService executor) {
        try {
            return executor.awaitTermination(RECOVERY_SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private CompletableFuture<Void> watchRecoveryTermination(ExecutorService executor) {
        ThreadFactory delegate = new ThreadFactoryBuilder().setNameFormat("md-termination-%d").setDaemon(true)
            .setUncaughtExceptionHandler((thread, throwable) -> log.error("md termination watcher failed", throwable))
            .build();
        ThreadFactory threadFactory = runnable -> delegate.newThread(LoggingContext.wrap(runnable));
        ThreadPoolExecutor watcher = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(1), threadFactory, new ThreadPoolExecutor.AbortPolicy());
        CompletableFuture<Void> completion = CompletableFuture.runAsync(() -> {
            try {
                while (!executor.awaitTermination(1, TimeUnit.DAYS)) {
                    log.warn("still waiting for market data recovery executor termination");
                }
                releaseApi();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("market data termination watcher interrupted", e);
            }
        }, watcher);
        completion.whenComplete((ignored, throwable) -> watcher.shutdown());
        return completion;
    }

    private synchronized void releaseApi() {
        if (api == null) {
            return;
        }
        try {
            api.Release();
        } finally {
            api = null;
            spi = null;
        }
    }

    private static RuntimeException mergeFailure(RuntimeException current, RuntimeException next) {
        if (current == null) {
            return next;
        }
        current.addSuppressed(next);
        return current;
    }

    private synchronized void transition(ConnectionState state, String reason) {
        if (connectionState == state && java.util.Objects.equals(connectionReason, reason)) {
            return;
        }
        connectionState = state;
        connectionReason = reason;
        log.info("market data state={}, reason={}", state, reason);
    }

    private synchronized void failActiveSubscription(Throwable throwable) {
        if (activeSubscription != null) {
            activeSubscription.completion().completeExceptionally(throwable);
        }
    }

    private synchronized PendingUnsubscription beginUnsubscription(List<String> symbols, long epoch) {
        if (connectionState == ConnectionState.STOPPED || connectionEpoch.get() != epoch) {
            throw new IllegalStateException("market data connection changed before unsubscription submission");
        }
        if (activeUnsubscription != null) {
            throw new IllegalStateException("another market data unsubscription batch is active");
        }
        PendingUnsubscription pending = new PendingUnsubscription(epoch, Set.copyOf(symbols));
        activeUnsubscription = pending;
        int result = api.UnSubscribeMarketData(symbols.toArray(new String[0]), symbols.size());
        if (result != 0) {
            activeUnsubscription = null;
            throw new RuntimeException("unsubscribe failed, result=" + result);
        }
        return pending;
    }

    private synchronized void clearActiveUnsubscription(PendingUnsubscription pending) {
        if (pending != null && activeUnsubscription == pending) {
            activeUnsubscription = null;
        }
    }

    private synchronized void failActiveUnsubscription(Throwable throwable) {
        if (activeUnsubscription != null) {
            activeUnsubscription.completion().completeExceptionally(throwable);
        }
    }


    private class CtpTickCallback extends CThostFtdcMdSpi {

        private final CThostFtdcMdApi api;

        private volatile long tickGeneration = -1L;

        CtpTickCallback(CThostFtdcMdApi api) {
            this.api = api;
        }

        CtpTickCallback(CThostFtdcMdApi api, long tickGeneration) {
            this.api = api;
            this.tickGeneration = tickGeneration;
        }

        @Override
        public void OnFrontConnected() {
            LoggingContext.activateBase();
            synchronized (MdApi.this) {
                if (connectionState == ConnectionState.STOPPED || recoveryExecutor == null) {
                    return;
                }
                long epoch = connectionEpoch.incrementAndGet();
                uncertainUnsubscriptionSymbols.clear();
                if (initialConnection.compareAndSet(true, false)) {
                    tickGeneration = epoch;
                    transition(ConnectionState.CONNECTED, "market data front connected");
                    handleResponse("", null, REGISTER_FRONT_REQ_ID, true);
                    return;
                }
                tickGeneration = -1L;
                CtpTickCallback replacement = new CtpTickCallback(api, epoch);
                api.RegisterSpi(replacement);
                spi = replacement;
                readySymbols.clear();
                lastTickArrivalMillis.clear();
                try {
                    recoveryExecutor.execute(() -> recoverAfterReconnect(epoch));
                } catch (RejectedExecutionException e) {
                    transition(ConnectionState.DEGRADED, "market data recovery queue rejected reconnect");
                    log.error("market data reconnect recovery rejected", e);
                }
            }
        }

        @Override
        public void OnFrontDisconnected(int reason) {
            LoggingContext.activateBase();
            synchronized (MdApi.this) {
                if (connectionState == ConnectionState.STOPPED) {
                    return;
                }
                tickGeneration = -1L;
                connectionEpoch.incrementAndGet();
                readySymbols.clear();
                lastTickArrivalMillis.clear();
                RuntimeException disconnected = new RuntimeException(
                    "market data front disconnected, reason=" + reason);
                failActiveSubscription(disconnected);
                failActiveUnsubscription(disconnected);
                failIfPending(REGISTER_FRONT_REQ_ID, disconnected);
                int loginRequestId = activeLoginRequestId.getAndSet(0);
                if (loginRequestId != 0) {
                    failIfPending(loginRequestId, disconnected);
                }
                transition(ConnectionState.DISCONNECTED, disconnected.getMessage());
            }
            log.error("market data front disconnected, reason={}", reason);
        }

        @Override
        public void OnRspUserLogin(CThostFtdcRspUserLoginField pRspUserLogin, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            LoggingContext.activateBase();
            int pendingRequestId = nRequestID == 0 ? activeLoginRequestId.get() : nRequestID;
            int errorId = pRspInfo == null ? 0 : pRspInfo.getErrorID();
            if (errorId != 0) {
                log.error("market data login rejected, requestId={}, pendingRequestId={}, errorId={}, errorMsg={}",
                    nRequestID, pendingRequestId, errorId, pRspInfo.getErrorMsg());
            } else {
                log.info("market data login response, requestId={}, pendingRequestId={}, errorId=0, isLast={}",
                    nRequestID, pendingRequestId, bIsLast);
            }
            boolean handled = pendingRequestId != 0
                && handleResponseIfPending(pRspUserLogin, pRspInfo, pendingRequestId, bIsLast);
            synchronized (MdApi.this) {
                boolean loginState = connectionState == ConnectionState.CONNECTED
                    || connectionState == ConnectionState.RECOVERING;
                if (handled && loginState && bIsLast && (pRspInfo == null || pRspInfo.getErrorID() == 0)) {
                    transition(ConnectionState.AUTHENTICATED, "market data login acknowledged");
                }
            }
        }

        @Override
        public void OnRspSubMarketData(CThostFtdcSpecificInstrumentField pSpecificInstrument, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            LoggingContext.activateBase();
            synchronized (MdApi.this) {
                PendingSubscription pending = activeSubscription;
                if (pending == null || pending.epoch() != connectionEpoch.get()) {
                    return;
                }
                String symbol = pSpecificInstrument == null ? null : pSpecificInstrument.getInstrumentID();
                if (symbol != null && !pending.symbols().contains(symbol)) {
                    return;
                }
                if (pRspInfo != null && pRspInfo.getErrorID() != 0) {
                    if (symbol != null) {
                        rejectedSymbols.add(symbol);
                        readySymbols.remove(symbol);
                        lastTickArrivalMillis.remove(symbol);
                    }
                    RuntimeException failure = new RuntimeException("market data subscription rejected, symbol="
                        + symbol + ", errorId=" + pRspInfo.getErrorID() + ", errorMsg=" + pRspInfo.getErrorMsg());
                    pending.completion().completeExceptionally(failure);
                    log.error("market data subscription rejected, symbol={}, errorId={}, errorMsg={}", symbol,
                        pRspInfo.getErrorID(), pRspInfo.getErrorMsg());
                    return;
                }
                if (bIsLast) {
                    if (symbol != null) {
                        rejectedSymbols.remove(symbol);
                    }
                    pending.completion().complete(null);
                }
            }
        }

        @Override
        public void OnRspUserLogout(CThostFtdcUserLogoutField pUserLogout, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            LoggingContext.activateBase();
            handleResponse(pUserLogout, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspUnSubMarketData(CThostFtdcSpecificInstrumentField pSpecificInstrument, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            LoggingContext.activateBase();
            synchronized (MdApi.this) {
                PendingUnsubscription pending = activeUnsubscription;
                if (pending == null || pending.epoch() != connectionEpoch.get()) {
                    return;
                }
                String symbol = pSpecificInstrument == null ? null : pSpecificInstrument.getInstrumentID();
                if (symbol != null && !pending.symbols().contains(symbol)) {
                    return;
                }
                if (pRspInfo != null && pRspInfo.getErrorID() != 0) {
                    RuntimeException failure = new RuntimeException(
                        "market data unsubscription rejected, symbol=" + symbol + ", errorId="
                            + pRspInfo.getErrorID() + ", errorMsg=" + pRspInfo.getErrorMsg());
                    pending.completion().completeExceptionally(failure);
                    log.error("market data unsubscription rejected, symbol={}, errorId={}, errorMsg={}", symbol,
                        pRspInfo.getErrorID(), pRspInfo.getErrorMsg());
                } else if (bIsLast) {
                    pending.completion().complete(null);
                }
            }
        }

        @Override
        public void OnRtnDepthMarketData(CThostFtdcDepthMarketDataField pDepthMarketData) {
            LoggingContext.activateBase();
            try {
                if (pDepthMarketData != null) {
                    Tick tick = Tick.from(JSONObject.from(pDepthMarketData));
                    Dispatcher currentDispatcher;
                    long observedEpoch;
                    synchronized (MdApi.this) {
                        boolean acceptsTick = connectionState == ConnectionState.AWAITING_TICK
                            || connectionState == ConnectionState.READY;
                        if (tickGeneration != connectionEpoch.get() || !acceptsTick
                            || !subscribed.contains(tick.getSymbol())) {
                            return;
                        }
                        currentDispatcher = dispatcher;
                        observedEpoch = connectionEpoch.get();
                    }
                    if (currentDispatcher == null) {
                        return;
                    }
                    currentDispatcher.prepareTradingDay(tick.getTradingDay());
                    synchronized (MdApi.this) {
                        boolean sameConnection = tickGeneration == observedEpoch
                            && connectionEpoch.get() == observedEpoch;
                        boolean acceptsTick = connectionState == ConnectionState.AWAITING_TICK
                            || connectionState == ConnectionState.READY;
                        if (!sameConnection || !acceptsTick || dispatcher != currentDispatcher
                            || !subscribed.contains(tick.getSymbol())) {
                            return;
                        }
                        if (currentDispatcher.dispatchIfAccepted(tick)) {
                            readySymbols.add(tick.getSymbol());
                            lastTickArrivalMillis.put(tick.getSymbol(), System.currentTimeMillis());
                            if (uncertainUnsubscriptionSymbols.isEmpty()) {
                                transition(ConnectionState.READY, "fresh market data is flowing");
                            } else {
                                transition(ConnectionState.DEGRADED,
                                    "market data unsubscription outcome is uncertain; reconnect is required");
                            }
                        } else if (!currentDispatcher.isHealthy()) {
                            transition(ConnectionState.DEGRADED, currentDispatcher.healthSnapshot().reason());
                        }
                    }

                    if(renkoDispatcher != null) {
                        //todo 暂时禁掉renko,等待以后真有需求了再开启吧
//                        renkoDispatcher.dispatch(tick);
                    }
                } else {
                    log.error("market data callback received null payload");
                }
            } catch (Throwable throwable) {
                log.error("invalid market data callback", throwable);
            }
        }

        @Override
        public void OnRspError(CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            LoggingContext.activateBase();
            if (pRspInfo == null) {
                log.error("market data API returned null error response, requestId={}", nRequestID);
                return;
            }
            log.error("user api error, ErrorId {},ErrorMsg {} ", pRspInfo.getErrorID(), pRspInfo.getErrorMsg());
            handleResponseIfPending(null, pRspInfo, nRequestID, bIsLast);
        }
    }

    /**
     * 行情连接状态。
     */
    public enum ConnectionState {
        CREATED, CONNECTING, CONNECTED, AUTHENTICATED, AWAITING_TICK, READY, DISCONNECTED, RECOVERING, DEGRADED, STOPPED
    }

    /**
     * 行情连接、订阅、新鲜度与 Dispatcher 的只读健康快照。
     *
     * @param state 连接状态
     * @param reason 状态原因
     * @param subscribedSymbols 期望订阅
     * @param readySymbols 已收到新鲜 Tick 的合约
     * @param lastTickArrivalMillis 每合约最后接收时间
     * @param connectionEpoch 当前连接代次
     * @param recoveryAttempts 累计恢复尝试次数
     * @param dispatcherHealth Dispatcher 健康状态
     */
    public record MarketDataHealth(ConnectionState state, String reason, Set<String> subscribedSymbols,
        Set<String> readySymbols, Map<String, Long> lastTickArrivalMillis, long connectionEpoch,
        long recoveryAttempts, Dispatcher.HealthSnapshot dispatcherHealth) {
    }

    private record PendingSubscription(long epoch, Set<String> symbols, CompletableFuture<Void> completion) {

        private PendingSubscription(long epoch, Set<String> symbols) {
            this(epoch, symbols, new CompletableFuture<>());
        }
    }

    private record PendingUnsubscription(long epoch, Set<String> symbols, CompletableFuture<Void> completion) {

        private PendingUnsubscription(long epoch, Set<String> symbols) {
            this(epoch, symbols, new CompletableFuture<>());
        }
    }
}
