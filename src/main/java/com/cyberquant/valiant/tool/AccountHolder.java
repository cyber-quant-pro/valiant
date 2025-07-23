package com.cyberquant.valiant.tool;

import com.cyberquant.valiant.App;
import com.cyberquant.valiant.LifeCycle;
import com.cyberquant.valiant.type.*;
import com.cyberquant.valiant.utils.ContractUtils;
import com.google.common.collect.Lists;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalTime;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Slf4j
public class AccountHolder implements LifeCycle {

    @Setter
    @Getter
    private Account account;

    @Setter
    @Getter
    private List<Position> positions;

    @Setter
    @Getter
    private List<PositionDetail> positionDetails;

    private ScheduledExecutorService scheduler;

    //刷新间隔，单位秒，默认是5分钟
    private int refreshPeriod = 5 * 60;

    public AccountHolder(int refreshPeriod) {
        this.refreshPeriod = refreshPeriod;
    }

    public List<Position> getPositions(String symbol) {
        if (positions == null) {
            return Lists.newArrayList();
        }
        if (symbol == null) {
            return positions;
        }
        return positions.stream()
                .filter(position -> position.getSymbol().equals(symbol))
                .filter(position -> position.getVolume()>0) //恶心的CTP，持仓为0的也会查出来
                .collect(Collectors.toList());
    }

    public List<PositionDetail> getPositionDetails(String symbol) {
        if (positionDetails == null) {
            return Lists.newArrayList();
        }
        if (symbol == null) {
            return positionDetails;
        }
        return positionDetails.stream()
                .filter(positionDetail -> positionDetail.getSymbol().equals(symbol))
                .filter(positionDetail -> positionDetail.getVolume()>0) //恶心的CTP，持仓为0的也会查出来
                .collect(Collectors.toList());
    }

    private Runnable refresh() {
        return () -> {
            try{
                LocalTime now = LocalTime.now();
                if (isInTradingTime(now)) {
                    log.debug("account position refresh start");
                    account = App.instance().action().queryAccount();
                    Thread.sleep(500);
                    positions = App.instance().action().queryPosition(null);
                    Thread.sleep(500);
                    positionDetails = App.instance().action().queryPositionDetail(null);
                    log.info("account position refresh success");
                } else {
                    log.debug("not in trading time,ignore refresh");
                }
            }catch (Throwable e){
                log.error("account position refresh failed", e);
            }

        };
    }


    private static boolean isInTradingTime(LocalTime time) {
        // 日盘时间段
        boolean morning1 = !time.isBefore(LocalTime.of(8, 45)) && time.isBefore(LocalTime.of(10, 15));
        boolean morning2 = !time.isBefore(LocalTime.of(10, 30)) && time.isBefore(LocalTime.of(11, 30));
        boolean afternoon = !time.isBefore(LocalTime.of(13, 30)) && time.isBefore(LocalTime.of(15, 0));

        // 夜盘时间段（示例：21:00–23:00 和 21:00–02:30）
        boolean night1 = !time.isBefore(LocalTime.of(20, 45)) && time.isBefore(LocalTime.of(23, 59,59));
        boolean night2 = time.isBefore(LocalTime.of(2, 30)); // 当天0点–2:30

        return morning1 || morning2 || afternoon || night1 || night2;
    }

    @Override
    public void init() {
        log.debug("scheduleAtFixedRate called", new Exception("Debug"));
        scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.scheduleAtFixedRate(refresh(),0,refreshPeriod, TimeUnit.SECONDS);
        log.info("AccountHolder init success");
    }

    @Override
    public void destroy() {
        if(scheduler != null) {
            scheduler.shutdown();
            scheduler = null;
        }
        positions = null;
        positionDetails = null;
        log.info("AccountHolder destroy success");
    }


    public void watch(String exchangeId, String instrumentID, boolean direction, double price, int volume,boolean open) {

        //目前认为，平仓必成，开仓可能由于滑点可能不成，反正一切以风控为先
        if(!open){

            PositionType wantCloseType = direction ? PositionType.SHORT : PositionType.LONG;

            if(Objects.nonNull(account)){
                //仅释放保证金，不计算盈亏
                Contract contract = ContractUtils.get(instrumentID);
                int size = contract.getSize();

                double marginRatio = direction ? contract.getLongMarginRatio() : contract.getShortMarginRatio();
                double marginRequiredPerLot = price * size * marginRatio;
                double releasedMargin =marginRequiredPerLot * volume;
                account.setAvailable(account.getAvailable() + releasedMargin);
                account.setCurrMargin(account.getCurrMargin() - releasedMargin);
            }

            if (Objects.nonNull(positions)) {
                positions.stream()
                        .filter(position -> position.getSymbol().equals(instrumentID))
                        .filter(position -> position.getPositionType() == wantCloseType)
                        .filter(position -> position.getVolume()>0)
                        .forEach(position -> position.setVolume(position.getVolume() - volume));
            }

            if (Objects.nonNull(positionDetails)) {
                int closedVolume = 0;
                for (PositionDetail positionDetail : positionDetails) {
                    if(closedVolume == volume){
                        break;
                    }
                    if (!positionDetail.getSymbol().equals(instrumentID) || positionDetail.getPositionType() != wantCloseType||positionDetail.getVolume() <= 0) {
                        continue;
                    }

                    int canCloseVolume = Math.min(positionDetail.getVolume(),volume-closedVolume);
                    positionDetail.setVolume(positionDetail.getVolume() - canCloseVolume);
                    closedVolume += canCloseVolume;
                }
            }

        }


    }


}
