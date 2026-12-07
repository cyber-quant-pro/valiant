package com.cyberquant.valiant.tool;

import com.cyberquant.valiant.Action;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.LifeCycle;
import com.cyberquant.valiant.type.Account;
import com.cyberquant.valiant.type.Direction;
import com.cyberquant.valiant.type.Offset;
import com.cyberquant.valiant.type.Position;
import com.cyberquant.valiant.type.PositionDetail;
import com.cyberquant.valiant.type.PositionType;
import com.cyberquant.valiant.type.Trade;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/** Small in-memory account cache. Positions move only on broker snapshots or confirmed fills. */
@Slf4j
public class AccountHolder implements LifeCycle {

    @Setter
    @Getter
    private volatile Account account;

    private List<Position> positions;

    private List<PositionDetail> positionDetails;

    private ScheduledExecutorService scheduler;

    private App app;
    private final int refreshIntervalSeconds;

    /** 兼容先创建工具再配置应用的用法，首次初始化时绑定当前 App。 */
    public AccountHolder(int refreshIntervalSeconds) {
        this.refreshIntervalSeconds = refreshIntervalSeconds;
    }

    public AccountHolder(App app, int refreshIntervalSeconds) {
        this(refreshIntervalSeconds);
        this.app = Objects.requireNonNull(app, "app");
    }

    public synchronized List<Position> getPositions(String symbol) {
        if (positions == null) {
            return List.of();
        }
        return positions.stream()
            .filter(position -> symbol == null || symbol.equals(position.getSymbol()))
            .filter(position -> position.getVolume() > 0)
            .map(AccountHolder::copyPosition)
            .toList();
    }

    public List<Position> getPositions() {
        return getPositions(null);
    }

    public synchronized void setPositions(List<Position> positions) {
        this.positions = positions == null ? new ArrayList<>() : positions.stream()
            .map(AccountHolder::copyPosition).collect(Collectors.toCollection(ArrayList::new));
    }

    public synchronized List<PositionDetail> getPositionDetails(String symbol) {
        if (positionDetails == null) {
            return List.of();
        }
        return positionDetails.stream()
            .filter(detail -> symbol == null || symbol.equals(detail.getSymbol()))
            .filter(detail -> detail.getVolume() > 0)
            .map(AccountHolder::copyPositionDetail)
            .toList();
    }

    public List<PositionDetail> getPositionDetails() {
        return getPositionDetails(null);
    }

    public synchronized void setPositionDetails(List<PositionDetail> positionDetails) {
        this.positionDetails = positionDetails == null ? new ArrayList<>() : positionDetails.stream()
            .map(AccountHolder::copyPositionDetail).collect(Collectors.toCollection(ArrayList::new));
    }

    void refreshFromBroker(ScheduledExecutorService worker, LocalTime now) {
        try {
            if (!isAccountRefreshTime(now)) {
                log.debug("not in trading time, ignore account refresh");
                return;
            }
            Action action = app.action();
            if (action == null || worker.isShutdown()) {
                return;
            }
            Account refreshedAccount = action.queryAccount();
            Thread.sleep(500);
            List<Position> refreshedPositions = action.queryPosition(null);
            Thread.sleep(500);
            List<PositionDetail> refreshedDetails = action.queryPositionDetail(null);
            synchronized (this) {
                if (scheduler != worker) {
                    return;
                }
                reconcile(refreshedAccount, refreshedPositions, refreshedDetails);
            }
            log.info("account position refresh success");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable e) {
            log.error("account position refresh failed", e);
        }
    }

    private static boolean isAccountRefreshTime(LocalTime time) {
        boolean morning1 = !time.isBefore(LocalTime.of(8, 45)) && time.isBefore(LocalTime.of(10, 15));
        boolean morning2 = !time.isBefore(LocalTime.of(10, 30)) && time.isBefore(LocalTime.of(11, 30));
        boolean afternoon = !time.isBefore(LocalTime.of(13, 30)) && time.isBefore(LocalTime.of(15, 0));
        boolean night1 = !time.isBefore(LocalTime.of(20, 45)) && time.isBefore(LocalTime.of(23, 59, 59));
        boolean night2 = time.isBefore(LocalTime.of(2, 30));
        return morning1 || morning2 || afternoon || night1 || night2;
    }

    @Override
    public synchronized void init() {
        if (scheduler != null) {
            return;
        }
        if (app == null) {
            app = Objects.requireNonNull(App.instance(), "App must be configured before AccountHolder.init");
        }
        ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "account-holder-refresh");
            thread.setDaemon(true);
            return thread;
        });
        scheduler = worker;
        worker.scheduleAtFixedRate(() -> refreshFromBroker(worker, LocalTime.now()),
            0, refreshIntervalSeconds, TimeUnit.SECONDS);
        log.info("AccountHolder init success");
    }

    @Override
    public synchronized void destroy() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        positions = null;
        positionDetails = null;
        log.info("AccountHolder destroy success");
    }

    /** Replace the cache with an authoritative broker snapshot. */
    public synchronized void reconcile(Account refreshedAccount, List<Position> refreshedPositions,
        List<PositionDetail> refreshedDetails) {
        account = refreshedAccount;
        setPositions(refreshedPositions);
        setPositionDetails(refreshedDetails);
    }

    /** Apply only a confirmed broker fill. Money fields remain broker-snapshot driven. */
    public synchronized void applyTrade(Trade trade) {
        if (trade == null || trade.getVolume() <= 0 || trade.getSymbol() == null || trade.getDirection() == null
            || trade.getOffset() == null) {
            throw new IllegalArgumentException("invalid trade");
        }
        if (positions == null) {
            positions = new ArrayList<>();
        }
        if (positionDetails == null) {
            positionDetails = new ArrayList<>();
        }
        if (trade.getOffset() == Offset.OPEN) {
            applyOpen(trade);
        } else {
            applyClose(trade);
        }
    }

    /**
     * Kept for source compatibility. Submission-time position mutation is intentionally disabled;
     * {@link #applyTrade(Trade)} is the only incremental update path.
     */
    @Deprecated
    public void watch(String exchangeId, String instrumentId, boolean direction, double price, int volume,
        boolean open) {
        log.debug("ignore optimistic position update for submitted order, symbol={}", instrumentId);
    }

    private void applyOpen(Trade trade) {
        PositionType type = trade.getDirection() == Direction.BUY ? PositionType.LONG : PositionType.SHORT;
        Position position = positions.stream()
            .filter(item -> trade.getSymbol().equals(item.getSymbol()) && type == item.getPositionType())
            .findFirst().orElse(null);
        if (position == null) {
            position = Position.builder().symbol(trade.getSymbol()).exchange(trade.getExchange())
                .positionType(type).build();
            positions.add(position);
        }
        position.setVolume(position.getVolume() + trade.getVolume());
        position.setTdVolume(position.getTdVolume() + trade.getVolume());
        positionDetails.add(PositionDetail.builder().symbol(trade.getSymbol()).exchange(trade.getExchange())
            .positionType(type).tradeId(trade.getTradeId()).volume(trade.getVolume())
            .openPrice(trade.getPrice()).build());
    }

    private void applyClose(Trade trade) {
        PositionType type = trade.getDirection() == Direction.BUY ? PositionType.SHORT : PositionType.LONG;
        int remaining = trade.getVolume();
        for (Position position : positions) {
            if (remaining == 0 || !trade.getSymbol().equals(position.getSymbol())
                || type != position.getPositionType() || position.getVolume() <= 0) {
                continue;
            }
            int closed = Math.min(position.getVolume(), remaining);
            position.setVolume(position.getVolume() - closed);
            int todayClosed = Math.min(position.getTdVolume(), closed);
            position.setTdVolume(position.getTdVolume() - todayClosed);
            remaining -= closed;
        }
        int detailRemaining = trade.getVolume();
        for (PositionDetail detail : positionDetails) {
            if (detailRemaining == 0 || !trade.getSymbol().equals(detail.getSymbol())
                || type != detail.getPositionType() || detail.getVolume() <= 0) {
                continue;
            }
            int closed = Math.min(detail.getVolume(), detailRemaining);
            detail.setVolume(detail.getVolume() - closed);
            detailRemaining -= closed;
        }
        if (remaining > 0) {
            log.error("confirmed close exceeds cached position, symbol={}, type={}, fillVolume={}, missing={}",
                trade.getSymbol(), type, trade.getVolume(), remaining);
        }
    }

    private static Position copyPosition(Position source) {
        return Position.builder().symbol(source.getSymbol()).exchange(source.getExchange())
            .positionType(source.getPositionType()).volume(source.getVolume()).tdVolume(source.getTdVolume())
            .ydVolume(source.getYdVolume()).price(source.getPrice()).pnl(source.getPnl()).build();
    }

    @SuppressWarnings("deprecation")
    private static PositionDetail copyPositionDetail(PositionDetail source) {
        return PositionDetail.builder().symbol(source.getSymbol()).exchange(source.getExchange())
            .positionType(source.getPositionType()).openDate(source.getOpenDate()).tradeId(source.getTradeId())
            .volume(source.getVolume()).openPrice(source.getOpenPrice()).tradingDay(source.getTradingDay()).build();
    }
}
