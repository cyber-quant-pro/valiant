package com.cyberquant.valiant;

import com.cyberquant.valiant.adapter.MdApi;
import com.cyberquant.valiant.adapter.TdApi;
import com.cyberquant.valiant.logging.AuditLog;
import com.cyberquant.valiant.logging.LogEvents;
import com.cyberquant.valiant.management.ManagementWebApi;
import com.cyberquant.valiant.management.RuntimeHealthService;
import com.cyberquant.valiant.management.RuntimeHealthSnapshot;
import com.cyberquant.valiant.management.RuntimeHealthSnapshot.LifecycleStatus;
import com.cyberquant.valiant.management.RuntimeHealthSnapshot.MarketDataStatus;
import com.cyberquant.valiant.management.RuntimeHealthSnapshot.StrategyStatus;
import com.cyberquant.valiant.utils.WebhookNotifier;
import com.cyberquant.valiant.web.WebApiServer;
import com.cyberquant.valiant.web.WebApiServerConfig;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.Objects;
import java.util.function.Supplier;

/** 持有本 App 的管理 HTTP、运行健康和通知。通知在休市期间仍可用。 */
@Slf4j
final class AppManagement {
    final WebhookNotifier notifications;
    private final AppConfig config;
    private final RuntimeHealthService health;
    private final Supplier<MdApi> marketData;
    private final Supplier<TdApi> trading;
    private WebApiServer server;
    private WebApiServerConfig serverConfigOverride;
    // 与快照的状态转换一同在 health 锁内更新。
    private String strategyError;

    AppManagement(AppConfig config, Supplier<MdApi> marketData, Supplier<TdApi> trading) {
        this.config = config;
        this.notifications = WebhookNotifier.fromConfig(config.name, config.values);
        this.marketData = marketData;
        this.trading = trading;
        this.health = config.loadError == null
            ? new RuntimeHealthService(config.descriptor, config.storedVersion, config.storedVersion,
                StrategyStatus.READY, "healthy")
            : new RuntimeHealthService(config.descriptor, "unknown", config.storedVersion,
                StrategyStatus.ERROR, config.loadError);
    }

    synchronized void start() {
        if (server != null) {
            return;
        }
        WebApiServerConfig serverConfig = config.managementServerConfig(serverConfigOverride);
        if (serverConfig == null) {
            log.info("ManagementWebApi is disabled because no management port is configured");
            return;
        }
        ManagementWebApi api = new ManagementWebApi(config.descriptor, config.store, config.schema, health,
            config.managementWebToken(), this::refreshTradingHealth);
        WebApiServer managementServer = new WebApiServer(api, serverConfig);
        managementServer.init();
        server = managementServer;
    }

    synchronized void stop(LifecycleStatus tradingResources) {
        try {
            if (server != null) {
                server.destroy();
                server = null;
            }
        } finally {
            if (tradingResources != LifecycleStatus.DESTROYING) {
                finishStop();
            }
        }
    }

    void finishStop() {
        notifications.close();
        AuditLog.info(LogEvents.APP_STOPPED, "appName={}", config.name);
    }

    synchronized int port() {
        return server == null ? -1 : server.port();
    }

    synchronized void useServerConfigForTesting(WebApiServerConfig serverConfig) {
        if (server != null) {
            throw new IllegalStateException("ManagementWebApi has already started");
        }
        serverConfigOverride = Objects.requireNonNull(serverConfig, "serverConfig");
    }

    RuntimeHealthSnapshot snapshot() {
        refreshTradingHealth();
        return health.snapshot();
    }

    void initializing() {
        health.transition(StrategyStatus.NOT_READY, LifecycleStatus.INITIALIZING, MarketDataStatus.UNKNOWN,
            "initializing");
    }

    void markActive() {
        String reason;
        synchronized (health) {
            reason = strategyError == null ? "healthy" : strategyError;
            health.transition(strategyError == null ? StrategyStatus.READY : StrategyStatus.ERROR,
                LifecycleStatus.ACTIVE, health.snapshot().marketDataStatus(), reason);
        }
        log.info("event={} appName={} lifecycle=ACTIVE", LogEvents.APP_READY, config.name);
        AuditLog.info(LogEvents.APP_READY, "appName={}", config.name);
        notifications.lifecycleReady(reason);
    }

    void failed(Throwable failure) {
        String reason = StringUtils.defaultIfBlank(failure.getMessage(), failure.getClass().getSimpleName());
        error(reason);
        notifications.runtimeError("application", reason);
    }

    void error(String reason) {
        synchronized (health) {
            error(reason, health.snapshot().marketDataStatus());
        }
    }

    void error(String reason, MarketDataStatus status) {
        health.transition(StrategyStatus.ERROR, LifecycleStatus.ERROR, status, reason);
    }

    /** 已记录的故障需要在收盘清理后保留，供管理端诊断。 */
    void beginDestroy() {
        synchronized (health) {
            RuntimeHealthSnapshot current = health.snapshot();
            if (current.lifecycleStatus() == LifecycleStatus.ERROR) {
                return;
            }
            if (current.strategyStatus() == StrategyStatus.ERROR) {
                error(strategyError == null ? current.reason() : strategyError, current.marketDataStatus());
                return;
            }
            health.transition(StrategyStatus.NOT_READY, LifecycleStatus.DESTROYING, current.marketDataStatus(),
                "destroying trading session");
        }
    }

    void resourcesReleased(LifecycleStatus nextState) {
        synchronized (health) {
            if (nextState == LifecycleStatus.STOPPED) {
                stopped("stopped");
            } else if (health.snapshot().lifecycleStatus() == LifecycleStatus.DESTROYING) {
                health.transition(StrategyStatus.READY, LifecycleStatus.DORMANT, MarketDataStatus.UNKNOWN,
                    "outside trading session");
            }
        }
    }

    void stopped(String reason) {
        health.transition(StrategyStatus.STOPPED, LifecycleStatus.STOPPED, MarketDataStatus.DISCONNECTED, reason);
    }

    void reportStrategyError(String reason) {
        synchronized (health) {
            strategyError = StringUtils.defaultIfBlank(reason, "strategy entered fail-safe mode");
            RuntimeHealthSnapshot current = health.snapshot();
            switch (current.lifecycleStatus()) {
                case ACTIVE, INITIALIZING, DORMANT -> health.transition(StrategyStatus.ERROR,
                    current.lifecycleStatus(), current.marketDataStatus(), strategyError);
                default -> { /* 清理和停止状态由生命周期线程发布。 */ }
            }
        }
    }

    void clearStrategyError() {
        synchronized (health) {
            if (strategyError == null) {
                return;
            }
            strategyError = null;
            RuntimeHealthSnapshot current = health.snapshot();
            switch (current.lifecycleStatus()) {
                case DORMANT -> health.transition(StrategyStatus.READY, LifecycleStatus.DORMANT,
                    current.marketDataStatus(), "healthy");
                case INITIALIZING -> initializing();
                default -> { /* ACTIVE 在下一次健康查询时重新观测 MD 和 TD。 */ }
            }
        }
    }

    private void refreshTradingHealth() {
        RuntimeHealthSnapshot before = health.snapshot();
        if (before.lifecycleStatus() != LifecycleStatus.ACTIVE) {
            return;
        }
        // MD 快照需要读取 Dispatcher 队列，采样期间允许策略报告故障或会话退出。
        MdApi md = marketData.get();
        MdApi.MarketDataHealth mdHealth = md == null ? null : md.healthSnapshot();
        TdApi td = trading.get();
        TdApi.TradingHealthSnapshot tdHealth = td == null ? null : td.healthSnapshot();
        MarketDataStatus marketStatus = marketStatus(mdHealth);
        synchronized (health) {
            if (health.snapshot() != before) {
                return;
            }
            String failure = strategyError;
            if (failure == null && tdHealth != null && !tdHealth.ready()) {
                failure = "trading API is not ready: " + tdHealth.reason();
            }
            String mdReason = mdHealth == null ? "market data is disabled" : mdHealth.reason();
            health.transition(failure == null ? StrategyStatus.READY : StrategyStatus.ERROR,
                LifecycleStatus.ACTIVE, marketStatus, failure == null ? mdReason : failure);
        }
    }

    private static MarketDataStatus marketStatus(MdApi.MarketDataHealth md) {
        if (md == null) {
            return MarketDataStatus.UNKNOWN;
        }
        return switch (md.state()) {
            case READY -> MarketDataStatus.HEALTHY;
            case DISCONNECTED, STOPPED -> MarketDataStatus.DISCONNECTED;
            case CREATED -> MarketDataStatus.UNKNOWN;
            case CONNECTING, CONNECTED, AUTHENTICATED, AWAITING_TICK, RECOVERING, DEGRADED -> MarketDataStatus.DEGRADED;
        };
    }
}
