package com.cyberquant.valiant.management;

import com.cyberquant.valiant.management.RuntimeHealthSnapshot.LifecycleStatus;
import com.cyberquant.valiant.management.RuntimeHealthSnapshot.MarketDataStatus;
import com.cyberquant.valiant.management.RuntimeHealthSnapshot.StrategyStatus;

import java.time.Instant;
import java.util.Objects;

/**
 * 通过 volatile 不可变快照发布运行健康，不占用 App 生命周期锁。
 */
public final class RuntimeHealthService {

    private final ApplicationDescriptor descriptor;
    private final String loadedConfigVersion;
    private String baseReason;
    private String runtimeObservationFailure;
    private String configObservationFailure;
    private volatile RuntimeHealthSnapshot snapshot;

    public RuntimeHealthService(ApplicationDescriptor descriptor, String loadedConfigVersion,
                                String storedConfigVersion, StrategyStatus initialStrategyStatus,
                                String initialReason) {
        this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
        this.loadedConfigVersion = defaultVersion(loadedConfigVersion);
        this.baseReason = normalizeReason(initialReason);
        LifecycleStatus initialLifecycle = initialStrategyStatus == StrategyStatus.ERROR
            ? LifecycleStatus.ERROR : LifecycleStatus.DORMANT;
        this.snapshot = create(defaultVersion(storedConfigVersion), initialStrategyStatus,
            initialLifecycle, MarketDataStatus.UNKNOWN, baseReason);
    }

    public RuntimeHealthSnapshot snapshot() {
        return snapshot;
    }

    public synchronized void transition(StrategyStatus strategyStatus, LifecycleStatus lifecycleStatus,
                                        MarketDataStatus marketDataStatus, String reason) {
        RuntimeHealthSnapshot current = snapshot;
        baseReason = normalizeReason(reason);
        publish(current.storedConfigVersion(), Objects.requireNonNull(strategyStatus, "strategyStatus"),
            Objects.requireNonNull(lifecycleStatus, "lifecycleStatus"),
            Objects.requireNonNull(marketDataStatus, "marketDataStatus"));
    }

    public synchronized void updateStoredConfigVersion(String storedConfigVersion) {
        RuntimeHealthSnapshot current = snapshot;
        publish(defaultVersion(storedConfigVersion), current.strategyStatus(), current.lifecycleStatus(),
            current.marketDataStatus());
    }

    public synchronized void reportRuntimeObservationFailure(String reason) {
        runtimeObservationFailure = normalizeReason(reason);
        RuntimeHealthSnapshot current = snapshot;
        publish(current.storedConfigVersion(), current.strategyStatus(), current.lifecycleStatus(),
            current.marketDataStatus());
    }

    public synchronized void clearRuntimeObservationFailure() {
        if (runtimeObservationFailure == null) {
            return;
        }
        runtimeObservationFailure = null;
        RuntimeHealthSnapshot current = snapshot;
        publish(current.storedConfigVersion(), current.strategyStatus(), current.lifecycleStatus(),
            current.marketDataStatus());
    }

    public synchronized void reportConfigObservationFailure(String reason) {
        configObservationFailure = normalizeReason(reason);
        RuntimeHealthSnapshot current = snapshot;
        publish(current.storedConfigVersion(), current.strategyStatus(), current.lifecycleStatus(),
            current.marketDataStatus());
    }

    public synchronized void clearConfigObservationFailure() {
        if (configObservationFailure == null) {
            return;
        }
        configObservationFailure = null;
        RuntimeHealthSnapshot current = snapshot;
        publish(current.storedConfigVersion(), current.strategyStatus(), current.lifecycleStatus(),
            current.marketDataStatus());
    }

    public synchronized void refreshActiveMarketData(MarketDataStatus marketDataStatus, String reason) {
        RuntimeHealthSnapshot current = snapshot;
        if (current.lifecycleStatus() != LifecycleStatus.ACTIVE) {
            return;
        }
        if (current.strategyStatus() != StrategyStatus.ERROR) {
            baseReason = normalizeReason(reason);
        }
        publish(current.storedConfigVersion(), current.strategyStatus(), current.lifecycleStatus(),
            Objects.requireNonNull(marketDataStatus, "marketDataStatus"));
    }

    private void publish(String storedConfigVersion, StrategyStatus strategyStatus,
                         LifecycleStatus lifecycleStatus, MarketDataStatus marketDataStatus) {
        String reason = runtimeObservationFailure != null ? runtimeObservationFailure
            : configObservationFailure != null ? configObservationFailure : baseReason;
        RuntimeHealthSnapshot current = snapshot;
        if (current.storedConfigVersion().equals(storedConfigVersion)
            && current.strategyStatus() == strategyStatus
            && current.lifecycleStatus() == lifecycleStatus
            && current.marketDataStatus() == marketDataStatus
            && current.reason().equals(reason)) {
            return;
        }
        snapshot = create(storedConfigVersion, strategyStatus, lifecycleStatus, marketDataStatus, reason);
    }

    private RuntimeHealthSnapshot create(String storedConfigVersion, StrategyStatus strategyStatus,
                                         LifecycleStatus lifecycleStatus, MarketDataStatus marketDataStatus,
                                         String reason) {
        return new RuntimeHealthSnapshot(descriptor.applicationId(), descriptor.instanceId(),
            descriptor.applicationVersion(), loadedConfigVersion, storedConfigVersion, strategyStatus,
            lifecycleStatus, marketDataStatus, Instant.now(), reason);
    }

    private static String defaultVersion(String version) {
        return version == null || version.isBlank() ? "unknown" : version;
    }

    private static String normalizeReason(String reason) {
        return reason == null || reason.isBlank() ? "healthy" : reason;
    }
}
