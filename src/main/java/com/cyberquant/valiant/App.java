package com.cyberquant.valiant;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.adapter.MdApi;
import com.cyberquant.valiant.adapter.TdApi;
import com.cyberquant.valiant.logging.AuditLog;
import com.cyberquant.valiant.logging.LogEvents;
import com.cyberquant.valiant.logging.LoggingContext;
import com.cyberquant.valiant.management.ApplicationDescriptor;
import com.cyberquant.valiant.management.ConfigSchemaProvider;
import com.cyberquant.valiant.management.ConfigSnapshot;
import com.cyberquant.valiant.management.ConfigStore;
import com.cyberquant.valiant.management.ConfigStore.ConfigStoreException;
import com.cyberquant.valiant.management.ConfigValidationResult;
import com.cyberquant.valiant.management.ConfigValidationResult.ConfigValidationError;
import com.cyberquant.valiant.management.ConfigValidator;
import com.cyberquant.valiant.management.ManagementWebApi;
import com.cyberquant.valiant.management.RuntimeHealthService;
import com.cyberquant.valiant.management.RuntimeHealthSnapshot;
import com.cyberquant.valiant.management.RuntimeHealthSnapshot.LifecycleStatus;
import com.cyberquant.valiant.management.RuntimeHealthSnapshot.MarketDataStatus;
import com.cyberquant.valiant.management.RuntimeHealthSnapshot.StrategyStatus;
import com.cyberquant.valiant.tool.AccountHolder;
import com.cyberquant.valiant.tool.AutoScheduler;
import com.cyberquant.valiant.tool.TimeoutCanceller;
import com.cyberquant.valiant.type.Bar;
import com.cyberquant.valiant.type.BarType;
import com.cyberquant.valiant.type.Contract;
import com.cyberquant.valiant.type.Position;
import com.cyberquant.valiant.utils.*;
import com.cyberquant.valiant.web.TradingWebApi;
import com.cyberquant.valiant.web.WebApiServer;
import com.cyberquant.valiant.web.WebApiServerConfig;
import com.google.common.collect.Lists;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.StringUtils;

import java.net.URL;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.IntSupplier;

import static com.cyberquant.valiant.utils.SymbolUtils.localSymbol;

/**
 * Hello world!
 */
@Slf4j
public class App implements LifeCycle{

    private static final String DEFAULT_APP_CONFIG_RESOURCE = "appConfig.json";

    private List<Strategy> strategyList = Lists.newArrayList();

    private List<LifeCycle> toolList =  Lists.newArrayList();

    private boolean init = false;

    private boolean lifecycleStarted;

    private boolean destroyCoordinationScheduled;

    private boolean dependenciesRetained;

    private volatile boolean stopped;

    private volatile String strategyReportedError;
    private volatile boolean tradingHealthError;

    private final JSONObject config;

    private final ConfigStore configStore;

    private final ConfigSchemaProvider configSchemaProvider;

    private final String configBootstrapError;

    private final RuntimeHealthService runtimeHealthService;

    private final ApplicationDescriptor applicationDescriptor;

    private MdApi mdApi;

    private TdApi tdApi;

    private Action action;

    private WebApiServer tradingWebApiServer;

    private WebApiServer managementWebApiServer;

    private WebApiServerConfig managementServerConfigOverride;

    private final AutoScheduler autoScheduler;

    private final WebhookNotifier webhookNotifier;

    private String name;

    private LocalDateTime tradingDay;

    private static App app;

    private App(String name, JSONObject config, ConfigStore configStore, ConfigSchemaProvider configSchemaProvider,
                String loadedConfigVersion, String storedConfigVersion, String configBootstrapError) {
        this.name = name;
        this.config = config;
        this.configStore = configStore;
        this.configSchemaProvider = configSchemaProvider == null
            ? ConfigSchemaProvider.objectSchema() : configSchemaProvider;
        this.configBootstrapError = configBootstrapError;
        this.autoScheduler = new AutoScheduler(this);
        this.webhookNotifier = WebhookNotifier.fromConfig(name, config);
        String applicationId = configuredIdentity("valiant.application.id", "VALIANT_APPLICATION_ID", name);
        String instanceId = configuredIdentity("valiant.instance.id", "VALIANT_INSTANCE_ID", name);
        LoggingContext.initialize(applicationId, instanceId);
        String applicationVersion = setting("valiant.application.version", "VALIANT_APPLICATION_VERSION");
        String valiantVersion = Optional.ofNullable(App.class.getPackage().getImplementationVersion())
            .orElse("unknown");
        this.applicationDescriptor = new ApplicationDescriptor(applicationId, instanceId, applicationVersion,
            valiantVersion, 1, "1", List.of("metadata", "health", "config.read", "config.validate",
            "config.write", "config.revisions", "config.rollback", "logs.files", "logs.tail", "logs.download",
            "logs.stream"));
        StrategyStatus initialStatus = configBootstrapError == null ? StrategyStatus.READY : StrategyStatus.ERROR;
        String initialReason = configBootstrapError == null ? "healthy" : configBootstrapError;
        this.runtimeHealthService = new RuntimeHealthService(applicationDescriptor, loadedConfigVersion,
            storedConfigVersion, initialStatus, initialReason);
    }

    public static App useConfig(String name,JSONObject config) {
        if(StringUtils.isBlank(name)){
            throw new IllegalArgumentException("app name is null");
        }
        if(config == null){
            throw new IllegalArgumentException("config is null");
        }
        app = new App(name, config, null, ConfigSchemaProvider.objectSchema(), "in-memory", "in-memory", null);
        return app;
    }

    /**
     * 从系统 classpath 获取默认 appConfig.json，并从对应外置配置事实源加载应用。
     *
     * @param name 应用名称
     * @return 应用实例
     */
    public static App useConfig(String name) {
        URL bundledConfig = ClassLoader.getSystemResource(DEFAULT_APP_CONFIG_RESOURCE);
        return useConfig(name, bundledConfig);
    }

    /**
     * 以 JAR 内配置为首次初始化模板，并从外置事实源加载应用。
     *
     * @param name 应用名称
     * @param bundledConfig JAR 内 appConfig.json
     * @return 应用实例
     */
    public static App useConfig(String name, URL bundledConfig) {
        return useConfig(name, bundledConfig, ConfigSchemaProvider.objectSchema(), ConfigValidator.acceptingAll());
    }

    /**
     * 使用应用自定义 Schema 和校验器创建外置配置应用。
     *
     * @param name 应用名称
     * @param bundledConfig JAR 内 appConfig.json
     * @param schemaProvider 配置 JSON Schema 提供器
     * @param validator 应用配置校验器
     * @return 应用实例
     */
    public static App useConfig(String name, URL bundledConfig, ConfigSchemaProvider schemaProvider,
                                ConfigValidator validator) {
        if (StringUtils.isBlank(name)) {
            throw new IllegalArgumentException("app name is null");
        }
        ConfigStore store = ConfigStore.forApplication(
            configuredIdentity("valiant.instance.id", "VALIANT_INSTANCE_ID", name),
            validatorWithPlatformRules(validator));
        JSONObject loadedConfig = new JSONObject();
        String loadedVersion = "unknown";
        String storedVersion = "unknown";
        String bootstrapError = null;
        try {
            ConfigSnapshot snapshot = store.initializeIfMissing(bundledConfig);
            loadedConfig = snapshot.config();
            loadedVersion = snapshot.version();
            storedVersion = snapshot.version();
        } catch (ConfigStoreException e) {
            bootstrapError = e.getMessage();
            try {
                storedVersion = store.currentVersion();
            } catch (ConfigStoreException currentConfigUnavailable) {
                // Without a current file, Management PUT has no version to repair and startup cannot recover.
                throw e;
            }
        }
        app = new App(name, loadedConfig, store, schemaProvider, loadedVersion, storedVersion, bootstrapError);
        return app;
    }

    private static ConfigValidator validatorWithPlatformRules(ConfigValidator applicationValidator) {
        ConfigValidator delegate = applicationValidator == null ? ConfigValidator.acceptingAll() : applicationValidator;
        return candidate -> {
            List<ConfigValidationError> errors = new ArrayList<>();
            if (Boolean.TRUE.equals(candidate.getBoolean("enableWebServer"))) {
                String token = candidate.getString("webAuthToken");
                if (token == null || token.length() < 32) {
                    errors.add(new ConfigValidationError("$.webAuthToken", "WEB_AUTH_TOKEN_TOO_SHORT",
                        "webAuthToken must contain at least 32 characters when enableWebServer is true"));
                }
            }
            errors.addAll(WebhookNotifier.validateConfiguration(candidate));
            ConfigValidationResult applicationResult = delegate.validate(candidate);
            if (applicationResult == null) {
                throw new IllegalStateException("application config validator returned null");
            }
            errors.addAll(applicationResult.errors());
            return errors.isEmpty() ? ConfigValidationResult.success() : ConfigValidationResult.failure(errors);
        };
    }

    public static App instance(){
        return app;
    }

    public String name(){
        return name;
    }

    public Action action(){
        return action;

    }

    /**
     * 在行情状态互斥边界内提交开仓请求，防止调用方绕过 Action 风控。
     *
     * @param symbol 合约
     * @param submitter 原生报单调用
     * @return 原生调用结果
     */
    public int executeWithMarketDataGuard(String symbol, IntSupplier submitter) {
        MdApi currentMdApi = mdApi;
        if (currentMdApi == null) {
            throw new IllegalStateException("opening position is blocked because market data API is disabled");
        }
        return currentMdApi.executeWithTradingGuard(symbol, submitter);
    }

    public LocalDateTime tradingDay() {
        String pattern = Optional.ofNullable(config.getString("pattern")).orElse("real");
        if (StringUtils.equals(pattern, "test")) {
            return tradingDay;
        }
        TdApi currentTdApi = tdApi;
        if (currentTdApi != null) {
            return TimeUtils.parseDate(currentTdApi.getTradingDay());
        }
        MdApi currentMdApi = mdApi;
        String marketDataTradingDay = currentMdApi == null ? null : currentMdApi.getTradingDay();
        return StringUtils.isBlank(marketDataTradingDay) ? null : TimeUtils.parseDate(marketDataTradingDay);
    }

    public void addStrategy(Strategy strategy) {
        strategyList.add(strategy);
    }

    public List<Strategy> strategyList() {
        return strategyList;
    }

    public List<LifeCycle> toolList(){
        return toolList;
    }

    public JSONObject config() {
        return config;
    }

    /**
     * 返回外置配置存储；旧 JSONObject 入口没有外置存储时返回 null。
     *
     * @return 配置存储
     */
    public ConfigStore configStore() {
        return configStore;
    }

    /**
     * 返回当前非阻塞运行健康快照。
     *
     * @return 健康快照
     */
    public RuntimeHealthSnapshot runtimeHealth() {
        refreshHealthFromMarketData();
        return runtimeHealthService.snapshot();
    }

    public WebhookNotifier webhookNotifier() {
        return webhookNotifier;
    }

    /** Surface a strategy-owned fail-safe halt to the management health endpoint. */
    public void reportStrategyError(String reason) {
        String message = StringUtils.isBlank(reason) ? "strategy entered fail-safe mode" : reason;
        strategyReportedError = message;
        runtimeHealthService.transition(StrategyStatus.ERROR, LifecycleStatus.ACTIVE, marketDataStatus(), message);
    }

    /** Clear a previously reported strategy error after the strategy has explicitly recovered. */
    public void clearStrategyError() {
        strategyReportedError = null;
    }

    /**
     * 返回管理 API 实际监听端口。
     *
     * @return 端口，未启用时为 -1
     */
    public synchronized int managementPort() {
        return managementWebApiServer == null ? -1 : managementWebApiServer.port();
    }

    void useManagementServerConfigForTesting(WebApiServerConfig serverConfig) {
        if (managementWebApiServer != null) {
            throw new IllegalStateException("ManagementWebApi has already started");
        }
        managementServerConfigOverride = Objects.requireNonNull(serverConfig, "serverConfig");
    }

    public synchronized void start() {
        if (stopped) {
            throw new IllegalStateException("app has been stopped");
        }
        String configPath = configStore == null ? "in-memory" : configStore.configPath().toString();
        log.info("event={} appName={} configPath={}", LogEvents.APP_STARTING, name, configPath);
        AuditLog.info(LogEvents.APP_STARTING, "appName={}", name);
        initManagementWebApi();
        if (configBootstrapError != null) {
            log.error("app {} config bootstrap failed; management API remains available: {}", name,
                configBootstrapError);
            AuditLog.info(LogEvents.APP_FAILED, "appName={} reason=config-bootstrap", name);
            return;
        }
        autoScheduler.schedule();
    }

    public synchronized void stop() {
        if (stopped) {
            return;
        }
        stopped = true;
        AuditLog.info(LogEvents.APP_STOPPING, "appName={}", name);
        autoScheduler.shutdown();
        destroy();
        WebApiServer currentManagementServer = managementWebApiServer;
        managementWebApiServer = null;
        if (currentManagementServer != null) {
            currentManagementServer.destroy();
        }
        runtimeHealthService.transition(StrategyStatus.STOPPED, LifecycleStatus.STOPPED,
            MarketDataStatus.DISCONNECTED, "stopped");
        AuditLog.info(LogEvents.APP_STOPPED, "appName={}", name);
    }

    public synchronized void init() {
        if (stopped) {
            log.warn("app {} has been stopped, ignore init", name);
            return;
        }
        if(init) {
            return;
        }
        lifecycleStarted = true;
        runtimeHealthService.transition(StrategyStatus.NOT_READY, LifecycleStatus.INITIALIZING,
            MarketDataStatus.UNKNOWN, "initializing");
        defaultExceptionHandler();

        String pattern = Optional.ofNullable(config.getString("pattern")).orElse("real");
        if (StringUtils.equals(pattern, "real")) {
            initCtp();
            initStrategy();
            initTools();
            if (mdApi != null) {
                try {
                    mdApi.startDispatch();
                    if (tdApi != null) {
                        tdApi.activateStrategyDispatch();
                    }
                } catch (RuntimeException e) {
                    markRuntimeError(e);
                    destroy();
                    throw e;
                }
            }
            if (Boolean.TRUE.equals(config.getBoolean("enableWebServer"))) {
                initTradingWebApi();
            } else {
                log.info("trading HTTP endpoint is disabled");
            }
        } else if (StringUtils.equals(pattern, "test")) {

            //0.初始化action帮助类
            this.action = TestAction.instance();

            //1.数据初始化
            Map<String,List<Bar>> barMap = initTestData();

            //2.策略初始化
            initStrategy();

            //3.开始回放,最终依赖trade.log进行数据分析
            replay(barMap);
        } else {
            IllegalArgumentException error = new IllegalArgumentException("unsupported app pattern: " + pattern);
            markRuntimeError(error);
            destroy();
            throw error;
        }
        this.init = true;
        tradingHealthError = false;
        String reportedError = strategyReportedError;
        if (reportedError == null) {
            runtimeHealthService.transition(StrategyStatus.READY, LifecycleStatus.ACTIVE, marketDataStatus(),
                "healthy");
        } else {
            runtimeHealthService.transition(StrategyStatus.ERROR, LifecycleStatus.ACTIVE, marketDataStatus(),
                reportedError);
        }

        log.info("event={} appName={} lifecycle=ACTIVE", LogEvents.APP_READY, name);
        AuditLog.info(LogEvents.APP_READY, "appName={}", name);
        PostUtils.lifecycleReady(reportedError == null ? "healthy" : reportedError);
    }

    private void defaultExceptionHandler() {
        // 注册全局未捕获异常处理器
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            log.error("Uncaught exception in thread {}", thread.getName(), throwable);

            //如果是error级别的，重新抛出，以能够正常结束进程
            if (throwable instanceof Error) {
                throw (Error) throwable;
            }
        });
    }

    private void initCtp() {
        try {
            JSONObject connectInfo = config.getJSONObject("connectInfo");
            if (connectInfo == null) {
                throw new RuntimeException("connectInfo is null");
            }

            boolean useMd = Optional.ofNullable(config.getBoolean("useMd")).orElse(true);
            if (useMd) {
                MdApi mdApi = new MdApi(this);
                this.mdApi = mdApi;
                mdApi.init();
            }

            boolean useTd = Optional.ofNullable(config.getBoolean("useTd")).orElse(false);
            if (useTd) {
                TdApi tdApi = new TdApi(this);
                this.tdApi = tdApi;
                tdApi.init();
            }

            //初始化action帮助类
            this.action = Action.with(mdApi, tdApi);

            //初始化其他属性,如当前交易日最新的累计成交量

            log.info("ctp init success");
        } catch (Exception e) {
            //组件销毁
            log.error("ctp init error", e);
            markRuntimeError(e);
            destroy();
            throw new IllegalStateException("ctp initialization failed", e);
        }
    }

    private void initStrategy(){
        try {
            if (CollectionUtils.isNotEmpty(strategyList)) {
                this.strategyList.forEach(Strategy::init);
            }
        } catch (Exception e) {
            log.error("strategy init error", e);
            markRuntimeError(e);
            destroy();
            throw new IllegalStateException("strategy initialization failed", e);
        }

    }

    private void initTools() {

        //系统建议的tools
        boolean timeoutCancellerNotExists = toolList.stream().noneMatch(t->t instanceof TimeoutCanceller);
        if (timeoutCancellerNotExists) {

            if (config.containsKey("orderTimeOut")) {
                TimeoutCanceller timeoutCanceller = new TimeoutCanceller(config.getInteger("orderTimeOut"));
                this.toolList.add(timeoutCanceller);
            }
        }
        boolean accountHolderNotExists = toolList.stream().noneMatch(t->t instanceof AccountHolder);
        if (accountHolderNotExists) {
            if(config.containsKey("refreshPeriod")) {
                AccountHolder accountHolder = new AccountHolder(config.getInteger("refreshPeriod"));
                this.toolList.add(accountHolder);
            }
        }

        for (LifeCycle tool : toolList) {
            try {
                tool.init();
            } catch (Exception e) {
                log.error("init tool error", e);
                tool.destroy();
            }
        }

    }

    private void initTradingWebApi() {
        try {
            TradingWebApi api = new TradingWebApi(this, config.getString("webAuthToken"));
            Integer port = config.getInteger("webServerPort");
            String bindAddress = config.getString("webServerBindAddress");
            WebApiServerConfig serverConfig = port == null && (bindAddress == null || bindAddress.isBlank())
                ? WebApiServerConfig.trading()
                : WebApiServerConfig.trading(port == null ? 8_889 : port,
                    bindAddress == null || bindAddress.isBlank() ? "127.0.0.1" : bindAddress);
            this.tradingWebApiServer = new WebApiServer(api, serverConfig);
            tradingWebApiServer.init();
        } catch (Exception e) {
            log.error("TradingWebApi init error", e);
            markRuntimeError(e);
            destroy();
            throw new IllegalStateException("trading web API initialization failed", e);
        }

    }

    private void initManagementWebApi() {
        if (managementWebApiServer != null) {
            return;
        }
        String configuredPort = setting("valiant.management.port", "VALIANT_MANAGEMENT_PORT");
        if (StringUtils.isBlank(configuredPort)) {
            log.info("ManagementWebApi is disabled because no management port is configured");
            return;
        }
        if (configStore == null) {
            throw new IllegalStateException("ManagementWebApi requires an external ConfigStore entry point");
        }
        int port;
        try {
            port = Integer.parseInt(configuredPort);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("valiant.management.port must be an integer", e);
        }
        if ((port < 1 || port > 65_535) && managementServerConfigOverride == null) {
            throw new IllegalStateException("valiant.management.port must be between 1 and 65535");
        }
        String token = setting("valiant.management.token", "VALIANT_MANAGEMENT_TOKEN");
        if (token == null || token.length() < 32) {
            throw new IllegalStateException("valiant.management.token must contain at least 32 characters");
        }
        ManagementWebApi api = new ManagementWebApi(applicationDescriptor, configStore,
            configSchemaProvider, runtimeHealthService, token, this::refreshHealthFromMarketData);
        WebApiServerConfig serverConfig = managementServerConfigOverride == null
            ? WebApiServerConfig.fixed(port, 4, 100, "management-web-api") : managementServerConfigOverride;
        WebApiServer server = new WebApiServer(api, serverConfig);
        server.init();
        managementWebApiServer = server;
    }

    private void markRuntimeError(Throwable throwable) {
        String message = throwable.getMessage();
        String reason = message == null || message.isBlank() ? throwable.getClass().getSimpleName() : message;
        runtimeHealthService.transition(StrategyStatus.ERROR, LifecycleStatus.ERROR, marketDataStatus(), reason);
        PostUtils.runtimeError("application", reason);
    }

    private void refreshHealthFromMarketData() {
        MdApi currentMdApi = mdApi;
        if (currentMdApi == null) {
            runtimeHealthService.refreshActiveMarketData(MarketDataStatus.UNKNOWN, "market data is disabled");
        } else {
            MdApi.MarketDataHealth marketDataHealth = currentMdApi.healthSnapshot();
            runtimeHealthService.refreshActiveMarketData(marketDataStatus(marketDataHealth.state()),
                marketDataHealth.reason());
        }
        refreshHealthFromTradingApi();
    }

    private void refreshHealthFromTradingApi() {
        TdApi currentTdApi = tdApi;
        RuntimeHealthSnapshot current = runtimeHealthService.snapshot();
        if (currentTdApi == null || current.lifecycleStatus() != LifecycleStatus.ACTIVE) {
            return;
        }
        TdApi.TradingHealthSnapshot tradingHealth = currentTdApi.healthSnapshot();
        if (!tradingHealth.ready()) {
            tradingHealthError = true;
            if (strategyReportedError == null) {
                runtimeHealthService.transition(StrategyStatus.ERROR, LifecycleStatus.ACTIVE,
                    current.marketDataStatus(), "trading API is not ready: " + tradingHealth.reason());
            }
            return;
        }
        if (tradingHealthError) {
            tradingHealthError = false;
            if (strategyReportedError == null) {
                runtimeHealthService.transition(StrategyStatus.READY, LifecycleStatus.ACTIVE,
                    current.marketDataStatus(), "healthy");
            }
        }
    }

    private MarketDataStatus marketDataStatus() {
        MdApi currentMdApi = mdApi;
        if (currentMdApi == null) {
            return MarketDataStatus.UNKNOWN;
        }
        return marketDataStatus(currentMdApi.healthSnapshot().state());
    }

    private static MarketDataStatus marketDataStatus(MdApi.ConnectionState state) {
        return switch (state) {
            case READY -> MarketDataStatus.HEALTHY;
            case DISCONNECTED, STOPPED -> MarketDataStatus.DISCONNECTED;
            case CREATED -> MarketDataStatus.UNKNOWN;
            case CONNECTING, CONNECTED, AUTHENTICATED, AWAITING_TICK, RECOVERING, DEGRADED ->
                MarketDataStatus.DEGRADED;
        };
    }

    private static String setting(String propertyName, String environmentName) {
        String property = System.getProperty(propertyName);
        if (!StringUtils.isBlank(property)) {
            return property;
        }
        String environment = System.getenv(environmentName);
        return StringUtils.isBlank(environment) ? null : environment;
    }

    private static String configuredIdentity(String propertyName, String environmentName, String fallback) {
        return Optional.ofNullable(setting(propertyName, environmentName)).orElse(fallback);
    }


    private Map<String/*localSymbol*/,List<Bar>> initTestData(){
        try{
            //1.加载数据
            String dataPath = config.getString("dataPath");
            if(StringUtils.isBlank(dataPath)) {
                throw new RuntimeException("dataPath is empty");
            }
            Map<String/*localSymbol*/,List<Bar>> barMap = FileUtils.loadAll(dataPath, BarType.valueOf(config.getString("barType")));
            if(MapUtils.isEmpty(barMap)) {
                throw new RuntimeException("data is empty");
            }

            //2.加载并分发contracts
            TestUtils.fetchAndCacheContracts();
            List<String> symbols = barMap.keySet().stream().map(SymbolUtils::symbol).toList();
            for (String symbol : symbols) {
                Contract testContract = TestUtils.getContract(symbol);
                ContractUtils.put(testContract);
                for (Strategy strategy : strategyList) {
                    strategy.onContract(testContract);
                }
            }

            return barMap;
        } catch (Exception e) {
            log.error("test data init error", e);
            destroy();
            throw new RuntimeException(e);
        }

    }

    private void replay(Map<String/*localSymbol*/,List<Bar>> barMap) {
        Map<ReplayBatchKey, List<Bar>> replayBatches = new TreeMap<>();
        barMap.values().stream().flatMap(List::stream).forEach(bar -> {
            ReplayBatchKey key = new ReplayBatchKey(bar.getTradingDay(), bar.getTime());
            replayBatches.computeIfAbsent(key, ignored -> new ArrayList<>()).add(Bar.copyOf(bar));
        });

        for (Map.Entry<ReplayBatchKey, List<Bar>> entry : replayBatches.entrySet()) {
            ReplayBatchKey key = entry.getKey();
            this.tradingDay = TimeUtils.parseDate(key.tradingDay());
            LoggingContext.updateTradingDay(key.tradingDay());
            TestUtils.updateTime(key.time());
            List<Bar> bars = entry.getValue().stream().sorted(Comparator.comparing(Bar::getSymbol))
                .map(Bar::copyOf).toList();
            dispatchReplayBatch(bars);
        }

        //最后一天,强制以最后一天的收盘价平仓
        List<Position> positions = App.instance().action().queryPosition(null);
        Map<String, Bar> lastBars = new HashMap<>();
        barMap.values().stream().flatMap(List::stream).forEach(bar -> lastBars.merge(bar.getSymbol(),
            Bar.copyOf(bar), (left, right) -> left.getTime().isAfter(right.getTime()) ? left : right));
        for (Position p : positions) {
            Bar lastBar = lastBars.get(p.getSymbol());

            if(lastBar == null) {
                log.error("event={} symbol={} reason=missing-last-bar", LogEvents.BACKTEST_POSITION_CLOSE_FAILED,
                    p.getSymbol());
                return;
            }

            String localSymbol = localSymbol(p.getSymbol(),p.getExchange().name());
            App.instance().action().close(localSymbol,lastBar.getClose());
        }


    }

    void dispatchReplayBatch(List<Bar> bars) {
        List<Bar> orderedBars = bars.stream().sorted(Comparator.comparing(Bar::getSymbol))
            .map(Bar::copyOf).toList();
        for (Strategy strategy : strategyList) {
            for (Bar bar : orderedBars) {
                try {
                    strategy.onBar(Bar.copyOf(bar));
                } catch (Throwable throwable) {
                    log.error("event={} callback=onBar strategy={} symbol={} time={}",
                        LogEvents.STRATEGY_CALLBACK_FAILED, strategy.getClass().getName(), bar.getSymbol(),
                        bar.getTime(), throwable);
                    throw new IllegalStateException("backtest strategy onBar callback failed", throwable);
                }
            }
            try {
                List<Bar> strategyBatch = Collections.unmodifiableList(
                    orderedBars.stream().map(Bar::copyOf).toList());
                strategy.onBatch(strategyBatch);
            } catch (Throwable throwable) {
                log.error("event={} callback=onBatch strategy={} barCount={}", LogEvents.STRATEGY_CALLBACK_FAILED,
                    strategy.getClass().getName(), orderedBars.size(), throwable);
                throw new IllegalStateException("backtest strategy onBatch callback failed", throwable);
            }
        }
    }

    private record ReplayBatchKey(String tradingDay, LocalDateTime time) implements Comparable<ReplayBatchKey> {

        @Override
        public int compareTo(ReplayBatchKey other) {
            int tradingDayOrder = tradingDay.compareTo(other.tradingDay);
            return tradingDayOrder != 0 ? tradingDayOrder : time.compareTo(other.time);
        }
    }

    @Override
    public synchronized void destroy() {
        if (requiresDestroyCoordinator()) {
            scheduleDestroyCoordinator();
            return;
        }
        if (!lifecycleStarted) {
            return;
        }
        RuntimeHealthSnapshot healthBeforeDestroy = runtimeHealthService.snapshot();
        boolean preserveError = healthBeforeDestroy.lifecycleStatus() == LifecycleStatus.ERROR
            || healthBeforeDestroy.strategyStatus() == StrategyStatus.ERROR;
        if (!preserveError) {
            runtimeHealthService.transition(StrategyStatus.NOT_READY, LifecycleStatus.DESTROYING,
                marketDataStatus(), "destroying trading session");
        }
        this.init = false;

        WebApiServer currentWebServer = tradingWebApiServer;
        tradingWebApiServer = null;
        boolean webServerStopped = destroySafely("webServer", () -> {
            if (currentWebServer != null) {
                currentWebServer.destroy();
            }
        });
        if (!webServerStopped) {
            stopped = true;
            autoScheduler.shutdown();
            runtimeHealthService.transition(StrategyStatus.ERROR, LifecycleStatus.ERROR,
                marketDataStatus(), "trading HTTP handlers did not stop");
            currentWebServer.shutdownCompletion().whenCompleteAsync((ignored, throwable) -> {
                if (throwable != null) {
                    log.error("web server termination watcher failed", throwable);
                    runtimeHealthService.transition(StrategyStatus.ERROR, LifecycleStatus.ERROR,
                        MarketDataStatus.UNKNOWN, "trading HTTP termination watcher failed");
                    return;
                }
                destroyAfterWebServerStops();
            });
            log.error("HTTP handlers are still running; retain trading dependencies until they stop");
            return;
        }

        MdApi currentMdApi = mdApi;
        mdApi = null;
        boolean marketDataStopped = destroySafely("mdApi", () -> {
            if (currentMdApi != null) {
                currentMdApi.destroy();
            }
        });

        if (!marketDataStopped) {
            stopped = true;
            lifecycleStarted = false;
            dependenciesRetained = true;
            autoScheduler.shutdown();
            runtimeHealthService.transition(StrategyStatus.ERROR, LifecycleStatus.ERROR,
                MarketDataStatus.DISCONNECTED, "market data callbacks did not stop");
            currentMdApi.shutdownCompletion().whenCompleteAsync((ignored, throwable) -> {
                if (throwable != null) {
                    log.error("market data termination watcher failed", throwable);
                    runtimeHealthService.transition(StrategyStatus.ERROR, LifecycleStatus.ERROR,
                        MarketDataStatus.DISCONNECTED, "market data termination watcher failed");
                    return;
                }
                destroyRetainedDependencies();
            });
            log.error("market data callbacks are still running; enter terminal state and retain "
                    + "Strategy, Tool, TD API and action dependencies until callbacks stop");
            return;
        }

        destroyDownstreamComponents();
        lifecycleStarted = false;

        if (!preserveError) {
            if (stopped) {
                runtimeHealthService.transition(StrategyStatus.STOPPED, LifecycleStatus.STOPPED,
                    MarketDataStatus.DISCONNECTED, "stopped");
            } else {
                runtimeHealthService.transition(StrategyStatus.READY, LifecycleStatus.DORMANT,
                    MarketDataStatus.UNKNOWN, "outside trading session");
            }
        }

        log.info("app destroy success");
    }

    private synchronized void destroyAfterWebServerStops() {
        if (lifecycleStarted) {
            destroy();
        }
    }

    private void destroyDownstreamComponents() {
        if (CollectionUtils.isNotEmpty(strategyList)) {
            strategyList.forEach(strategy -> destroySafely(
                    "strategy " + strategy.getClass().getName(), strategy::destroy));
        }

        if (CollectionUtils.isNotEmpty(toolList)) {
            toolList.forEach(tool -> destroySafely("tool " + tool.getClass().getName(), tool::destroy));
        }

        TdApi currentTdApi = tdApi;
        tdApi = null;
        destroySafely("tdApi", () -> {
            if (currentTdApi != null) {
                currentTdApi.destroy();
            }
        });

        action = null;
    }

    private synchronized void destroyRetainedDependencies() {
        if (!dependenciesRetained) {
            return;
        }
        destroyDownstreamComponents();
        dependenciesRetained = false;
        runtimeHealthService.transition(StrategyStatus.STOPPED, LifecycleStatus.STOPPED,
            MarketDataStatus.DISCONNECTED, "stopped after delayed market data shutdown");
        log.info("retained dependencies destroyed after market data callbacks stopped");
    }

    private boolean requiresDestroyCoordinator() {
        String threadName = Thread.currentThread().getName();
        return threadName.startsWith("strategy-dispatch-")
                || threadName.startsWith("dispatch-pool-")
                || threadName.startsWith("io-pool-")
                || threadName.startsWith("bar-scheduler-")
                || threadName.startsWith("renko-dispatch-pool-")
                || threadName.startsWith("renko-io-pool-")
                || threadName.startsWith("web-server-")
                || threadName.startsWith("trading-web-api-");
    }

    private void scheduleDestroyCoordinator() {
        if (destroyCoordinationScheduled) {
            return;
        }
        destroyCoordinationScheduled = true;
        Thread coordinator = new Thread(LoggingContext.wrap(() -> {
            try {
                destroy();
            } finally {
                synchronized (App.this) {
                    destroyCoordinationScheduled = false;
                }
            }
        }), "app-destroy-coordinator");
        coordinator.setDaemon(false);
        coordinator.setUncaughtExceptionHandler((thread, throwable) ->
                log.error("app destroy coordinator failed", throwable));
        coordinator.start();
    }

    private boolean destroySafely(String component, Runnable destroyAction) {
        try {
            destroyAction.run();
            return true;
        } catch (Exception e) {
            log.error("destroy {} failed", component, e);
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    public <T> T tool(Class<T> clazz){
        return (T) toolList.stream().filter(t->t.getClass().isAssignableFrom(clazz)).findFirst().orElse(null);
    }


}
