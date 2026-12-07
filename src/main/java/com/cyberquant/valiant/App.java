package com.cyberquant.valiant;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.adapter.MdApi;
import com.cyberquant.valiant.adapter.TdApi;
import com.cyberquant.valiant.logging.AuditLog;
import com.cyberquant.valiant.logging.LogEvents;
import com.cyberquant.valiant.logging.LoggingContext;
import com.cyberquant.valiant.management.ConfigSchemaProvider;
import com.cyberquant.valiant.management.ConfigStore;
import com.cyberquant.valiant.management.ConfigValidator;
import com.cyberquant.valiant.management.RuntimeHealthSnapshot;
import com.cyberquant.valiant.management.RuntimeHealthSnapshot.LifecycleStatus;
import com.cyberquant.valiant.management.RuntimeHealthSnapshot.MarketDataStatus;
import com.cyberquant.valiant.tool.AccountHolder;
import com.cyberquant.valiant.tool.AutoScheduler;
import com.cyberquant.valiant.tool.TimeoutCanceller;
import com.cyberquant.valiant.utils.TimeUtils;
import com.cyberquant.valiant.utils.WebhookNotifier;
import com.cyberquant.valiant.web.TradingWebApi;
import com.cyberquant.valiant.web.WebApiServer;
import com.cyberquant.valiant.web.WebApiServerConfig;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.net.URL;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntSupplier;

/** 策略应用入口。start/stop 控制进程服务，init/destroy 供调度器按交易时段初始化和释放资源。 */
@Slf4j
public class App implements LifeCycle {
    private static final List<String> MANAGED_WORKER_PREFIXES = List.of(
        "strategy-dispatch-", "dispatch-pool-", "io-pool-", "bar-scheduler-",
        "renko-dispatch-pool-", "renko-io-pool-",
        "web-server-", "trading-web-api-", "management-web-api-");
    private static volatile App app;

    private final AppConfig config;
    private final List<Strategy> strategyList = new ArrayList<>();
    private final List<LifeCycle> toolList = new ArrayList<>();
    private final AutoScheduler scheduler;
    private final BarReplay replay = new BarReplay(strategyList);
    private final AppManagement management;
    private final AtomicBoolean stopRequested = new AtomicBoolean();
    private final AtomicBoolean destroyScheduled = new AtomicBoolean();
    private boolean managementStopRequested;

    // 资源的实际状态由 App 锁保护。管理端另外保留故障原因，供清理后查询。
    private LifecycleStatus resourceState = LifecycleStatus.DORMANT;
    private volatile MdApi mdApi;
    private volatile TdApi tdApi;
    private volatile Action action;
    private WebApiServer tradingServer;

    private App(AppConfig config) {
        this.config = config;
        scheduler = new AutoScheduler(this);
        management = new AppManagement(config, () -> mdApi, () -> tdApi);
        LoggingContext.initialize(config.descriptor.applicationId(), config.descriptor.instanceId());
    }

    /** 使用实例的外置配置，首次启动时从 classpath 的 appConfig.json 初始化。 */
    public static App useConfig(String name) {
        return useConfig(name, AppConfig.defaultTemplate());
    }

    /** 指定首次启动使用的配置模板。 */
    public static App useConfig(String name, URL bundledConfig) {
        return useConfig(name, bundledConfig, null, null);
    }

    /** 为外置配置提供自定义 Schema 和校验规则。 */
    public static App useConfig(String name, URL bundledConfig, ConfigSchemaProvider schemaProvider,
                                ConfigValidator validator) {
        return useConfig(new AppConfig(name, bundledConfig, schemaProvider, validator));
    }

    /** 直接使用调用方提供的内存配置。 */
    public static App useConfig(String name, JSONObject config) {
        return useConfig(new AppConfig(name, config));
    }

    private static App useConfig(AppConfig config) {
        App configured = new App(config);
        app = configured;
        return configured;
    }

    public static App instance() {
        return app;
    }

    public String name() {
        return config.name;
    }

    public void addStrategy(Strategy strategy) {
        strategyList.add(strategy);
    }

    public List<Strategy> strategyList() {
        return strategyList;
    }

    public List<LifeCycle> toolList() {
        return toolList;
    }

    public <T> T tool(Class<T> type) {
        return toolList.stream().filter(type::isInstance).map(type::cast).findFirst().orElse(null);
    }

    public JSONObject config() {
        return config.values;
    }

    /** 使用内存配置时返回 null。 */
    public ConfigStore configStore() {
        return config.store;
    }

    public Action action() {
        return action;
    }

    public LocalDateTime tradingDay() {
        if (AppConfig.REPLAY.equals(config.runMode())) {
            return replay.tradingDay();
        }
        TdApi td = tdApi;
        if (td != null) {
            return TimeUtils.parseDate(td.getTradingDay());
        }
        MdApi md = mdApi;
        String day = md == null ? null : md.getTradingDay();
        return StringUtils.isBlank(day) ? null : TimeUtils.parseDate(day);
    }

    public int executeWithMarketDataGuard(String symbol, IntSupplier submitter) {
        MdApi md = mdApi;
        if (md == null) {
            throw new IllegalStateException("opening position is blocked because market data API is disabled");
        }
        return md.executeWithTradingGuard(symbol, submitter);
    }

    /** 策略自定义通知使用此实例。notify 返回消息是否已入队。 */
    public WebhookNotifier webhookNotifier() {
        return management.notifications;
    }

    public RuntimeHealthSnapshot runtimeHealth() {
        return management.snapshot();
    }

    public void reportStrategyError(String reason) {
        management.reportStrategyError(reason);
    }

    public void clearStrategyError() {
        management.clearStrategyError();
    }

    public int managementPort() {
        return management.port();
    }

    void useManagementServerConfigForTesting(WebApiServerConfig serverConfig) {
        management.useServerConfigForTesting(serverConfig);
    }

    public synchronized void start() {
        if (stopRequested.get() || resourceState == LifecycleStatus.DESTROYING || resourceState == LifecycleStatus.STOPPED) {
            throw new IllegalStateException("app has been stopped");
        }
        log.info("event={} appName={} configPath={}", LogEvents.APP_STARTING, name(), config.location());
        AuditLog.info(LogEvents.APP_STARTING, "appName={}", name());
        management.start();
        if (config.loadError != null) {
            log.error("app {} config bootstrap failed: {}", name(), config.loadError);
            AuditLog.info(LogEvents.APP_FAILED, "appName={} reason=config-bootstrap", name());
            return;
        }
        scheduler.schedule();
    }

    @Override
    public synchronized void init() {
        if (resourceState != LifecycleStatus.DORMANT || shutdownRequested() || config.loadError != null) {
            return;
        }
        resourceState = LifecycleStatus.INITIALIZING;
        management.initializing();
        try {
            Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> {
                log.error("Uncaught exception in thread {}", thread.getName(), failure);
                if (failure instanceof Error error) {
                    throw error;
                }
            });
            String runMode = config.runMode();
            switch (runMode) {
                case AppConfig.LIVE -> initLive();
                case AppConfig.REPLAY -> runBacktest();
                default -> throw new IllegalArgumentException("unsupported app pattern: " + runMode);
            }
        } catch (VirtualMachineError | ThreadDeath fatal) {
            throw fatal;
        } catch (RuntimeException | Error failure) {
            log.error("app {} initialization failed", name(), failure);
            try {
                management.failed(failure.getCause() == null ? failure : failure.getCause());
            } finally {
                destroyResources();
            }
            throw failure;
        }
        if (shutdownRequested()) {
            return;
        }
        resourceState = LifecycleStatus.ACTIVE;
        management.markActive();
    }

    private void initLive() {
        try {
            config.requireConnectionInfo();
            if (config.useMd()) {
                mdApi = new MdApi(this);
                mdApi.init();
            }
            if (config.useTd()) {
                tdApi = new TdApi(this);
                tdApi.init();
            }
            action = new Action(this, mdApi, tdApi);
        } catch (Exception e) {
            throw new IllegalStateException("ctp initialization failed", e);
        }

        if (!initStrategies()) {
            return;
        }
        initTools();
        if (shutdownRequested()) {
            return;
        }
        if (mdApi != null) {
            mdApi.startDispatch();
            if (tdApi != null) {
                tdApi.activateStrategyDispatch();
            }
        }
        if (!shutdownRequested() && config.tradingServerEnabled()) {
            try {
                TradingWebApi api = new TradingWebApi(this, config.tradingWebToken());
                tradingServer = new WebApiServer(api, config.tradingServerConfig());
                tradingServer.init();
            } catch (Exception e) {
                throw new IllegalStateException("trading web API initialization failed", e);
            }
        }
    }

    private void runBacktest() {
        LoggingContext.initialize(config.descriptor.applicationId(), config.descriptor.instanceId());
        action = replay.begin(this);
        var bars = replay.loadBars(config);
        replay.loadContractsAndNotifyStrategies(bars.keySet());
        if (initStrategies()) {
            replay.run(bars, action, this::shutdownRequested);
        }
    }

    private boolean initStrategies() {
        try {
            for (Strategy strategy : strategyList) {
                if (shutdownRequested()) {
                    return false;
                }
                strategy.init();
            }
            return !shutdownRequested();
        } catch (Exception e) {
            throw new IllegalStateException("strategy initialization failed", e);
        }
    }

    private void initTools() {
        if (tool(TimeoutCanceller.class) == null) {
            config.orderCancelTimeoutSeconds().ifPresent(seconds -> toolList.add(new TimeoutCanceller(this, seconds)));
        }
        if (tool(AccountHolder.class) == null) {
            config.accountRefreshIntervalSeconds().ifPresent(seconds -> toolList.add(new AccountHolder(this, seconds)));
        }
        for (LifeCycle tool : toolList) {
            if (shutdownRequested()) {
                return;
            }
            try {
                tool.init();
            } catch (Exception e) {
                log.error("init tool error", e);
                tool.destroy();
            }
        }
    }

    @Override
    public void destroy() {
        if (!mustDeferCleanup()) {
            destroyResources();
            return;
        }
        if (!destroyScheduled.compareAndSet(false, true)) {
            return;
        }
        runCleanupAsync(() -> {
            try {
                destroyResources();
            } finally {
                destroyScheduled.set(false);
            }
        });
    }

    public void stop() {
        if (!mustDeferCleanup()) {
            stopRequested.set(true);
            stopProcess();
            return;
        }
        if (stopRequested.compareAndSet(false, true)) {
            runCleanupAsync(this::stopProcess);
        }
    }

    private synchronized void stopProcess() {
        if (managementStopRequested) {
            return;
        }
        AuditLog.info(LogEvents.APP_STOPPING, "appName={}", name());
        scheduler.shutdown();
        try {
            destroyResources();
        } finally {
            managementStopRequested = true;
            management.stop(resourceState);
        }
    }

    private synchronized void destroyResources() {
        if (resourceState == LifecycleStatus.DORMANT && stopRequested.get()) {
            resourceState = LifecycleStatus.STOPPED;
            management.stopped("stopped");
            return;
        }
        if (resourceState != LifecycleStatus.ACTIVE && resourceState != LifecycleStatus.INITIALIZING) {
            return;
        }
        resourceState = LifecycleStatus.DESTROYING;
        management.beginDestroy();
        WebApiServer server = tradingServer;
        tradingServer = null;
        if (server != null && !destroySafely("trading HTTP", server)) {
            continueAfterTermination("trading HTTP handlers did not stop", server.shutdownCompletion(),
                MarketDataStatus.UNKNOWN, () -> destroyMarketData(LifecycleStatus.STOPPED));
            return;
        }
        destroyMarketData(stopRequested.get() ? LifecycleStatus.STOPPED : LifecycleStatus.DORMANT);
    }

    private void destroyMarketData(LifecycleStatus nextState) {
        MdApi md = mdApi;
        mdApi = null;
        if (md != null && !destroySafely("mdApi", md)) {
            continueAfterTermination("market data callbacks did not stop", md.shutdownCompletion(),
                MarketDataStatus.DISCONNECTED, () -> finishDestroy(LifecycleStatus.STOPPED));
            return;
        }
        finishDestroy(nextState);
    }

    /** 登记终止回调后立即返回。工作线程退出前保留其余交易资源。 */
    private void continueAfterTermination(String reason, CompletableFuture<Void> completion,
                                  MarketDataStatus marketStatus, Runnable resume) {
        management.error(reason, marketStatus);
        scheduler.shutdown();
        completion.whenCompleteAsync((ignored, failure) -> {
            synchronized (App.this) {
                if (failure == null) {
                    resume.run();
                } else {
                    log.error("resource cleanup failed: {}", reason, failure);
                    management.error(reason + ": termination failed", marketStatus);
                }
            }
        });
    }

    private void finishDestroy(LifecycleStatus nextState) {
        for (Strategy strategy : strategyList) {
            destroySafely("strategy " + strategy.getClass().getName(), strategy);
        }
        for (LifeCycle tool : toolList) {
            destroySafely("tool " + tool.getClass().getName(), tool);
        }
        TdApi td = tdApi;
        tdApi = null;
        if (td != null) {
            destroySafely("tdApi", td);
        }
        action = null;
        resourceState = nextState;
        if (managementStopRequested) {
            // 进程已请求停止，先前仍在排空的交易回调现已退出。
            management.finishStop();
        }
        management.resourcesReleased(nextState);
        log.info("app {} trading resources released", name());
    }

    private static boolean destroySafely(String component, LifeCycle resource) {
        try {
            resource.destroy();
            return true;
        } catch (VirtualMachineError | ThreadDeath fatal) {
            throw fatal;
        } catch (Exception | Error failure) {
            log.error("destroy {} failed", component, failure);
            return false;
        }
    }

    private boolean shutdownRequested() {
        return stopRequested.get() || destroyScheduled.get();
    }

    // 回调不能等待自己的执行器退出。初始化或清理期间的重入请求也交给协调线程。
    private boolean mustDeferCleanup() {
        String thread = Thread.currentThread().getName();
        return Thread.holdsLock(this) || MANAGED_WORKER_PREFIXES.stream().anyMatch(thread::startsWith);
    }

    private static void runCleanupAsync(Runnable task) {
        Thread thread = new Thread(LoggingContext.wrap(task), "app-destroy-coordinator");
        thread.setDaemon(false);
        thread.setUncaughtExceptionHandler((worker, failure) -> log.error("app shutdown coordinator failed", failure));
        thread.start();
    }
}
