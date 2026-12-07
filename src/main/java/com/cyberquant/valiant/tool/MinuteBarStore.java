package com.cyberquant.valiant.tool;

import com.cyberquant.valiant.type.Bar;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * @deprecated 实盘 Bar 的持久化和重启补发由 {@link Dispatcher} 管理。此入口仅供已有调用方兼容。
 */
@Deprecated(forRemoval = true)
public final class MinuteBarStore {
    private final BarFiles files;

    public MinuteBarStore(Path root) {
        files = new BarFiles(root);
    }

    public synchronized void persistAll(List<Bar> bars) {
        files.writeMinutes(bars);
    }

    public synchronized Map<String, List<Bar>> loadTradingDay(String tradingDay) {
        return files.readMinutes(tradingDay);
    }

    public synchronized List<String> listTradingDays() {
        return files.listTradingDays();
    }

    public synchronized Optional<LocalDateTime> latestStoredMinute(String tradingDay) {
        return files.latestStoredMinute(tradingDay);
    }

    public synchronized void saveCheckpoint(String key, LocalDateTime time) {
        files.saveCheckpoint(key, time);
    }

    public synchronized Optional<LocalDateTime> loadCheckpoint(String key) {
        return files.loadCheckpoint(key);
    }
}
