package com.cyberquant.valiant.management;

import java.time.Instant;

/**
 * 非阻塞发布的应用运行健康快照。
 *
 * @param applicationId 应用标识
 * @param instanceId 运行实例标识
 * @param applicationVersion 应用版本
 * @param configVersion 当前 JVM 已加载配置版本
 * @param storedConfigVersion 磁盘最新配置版本
 * @param strategyStatus 策略就绪状态
 * @param lifecycleStatus 交易会话生命周期
 * @param marketDataStatus 行情健康状态
 * @param updatedAt 状态更新时间
 * @param reason 状态原因
 */
public record RuntimeHealthSnapshot(String applicationId, String instanceId, String applicationVersion,
                                    String configVersion, String storedConfigVersion,
                                    StrategyStatus strategyStatus, LifecycleStatus lifecycleStatus,
                                    MarketDataStatus marketDataStatus, Instant updatedAt, String reason) {

    public enum StrategyStatus {
        NOT_READY, READY, ERROR, STOPPED
    }

    public enum LifecycleStatus {
        DORMANT, INITIALIZING, ACTIVE, DESTROYING, ERROR, STOPPED
    }

    public enum MarketDataStatus {
        HEALTHY, DEGRADED, DISCONNECTED, UNKNOWN
    }
}
