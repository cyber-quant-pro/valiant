package com.cyberquant.valiant;

import com.cyberquant.valiant.adapter.MdApi;
import com.cyberquant.valiant.adapter.TdApi;
import com.cyberquant.valiant.type.*;
import com.cyberquant.valiant.utils.TestUtils;
import com.cyberquant.valiant.utils.TimeUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;
import java.util.concurrent.CompletableFuture;

import static com.cyberquant.valiant.utils.SymbolUtils.*;

@Slf4j
public class TestAction extends Action {

    private List<Trade> trades = new ArrayList<>();
    private long tradeIdCounter = 0;

    private static final TestAction instance = new TestAction();

    private TestAction() {
    }


    public static TestAction instance() {
        return instance;
    }

    private String generateTradeId() {
        return "TEST_" + (++tradeIdCounter);
    }

    private void createTrade(String localSymbol, double price, int volume, Direction direction, Offset offset) {

        String symbol = symbol(localSymbol);
        Exchange exchange = Exchange.valueOf(exchange(localSymbol));
        Trade trade = Trade.builder()
                .tradeId(generateTradeId())
                .symbol(symbol)
                .exchange(exchange)
                .direction(direction)
                .offset(offset)
                .price(price)
                .volume(volume)
                .time(TestUtils.getTime())
                .isLocal(true)
                .build();
        trades.add(trade);
    }

    @Override
    public void buyOpen(String localSymbol, double price, int volume) {
        if (volume <= 0) {
            log.info("buyOpen:tradingDay={},localSymbol={},price={},volume={},volume<=0,ignore this buyOpen", App.instance().tradingDay(), localSymbol, price, volume);
            return;
        }
        createTrade(localSymbol, price, volume, Direction.BUY, Offset.OPEN);
        log.info("buyOpen:tradingDay={},localSymbol={},price={},volume={}", App.instance().tradingDay(), localSymbol, price, volume);
    }

    @Override
    public void buyClose(String localSymbol, double price, int volume) {
        if (volume <= 0) {
            log.info("buyClose:tradingDay={},localSymbol={},price={},volume={},volume<=0,ignore this buyClose", App.instance().tradingDay(), localSymbol, price, volume);
            return;
        }

        int shortVolume = queryPosition(localSymbol).stream()
                .filter(p -> p.getPositionType() == PositionType.SHORT)
                .mapToInt(Position::getVolume)
                .sum();
        if (shortVolume < volume) {
            throw new IllegalArgumentException("no enough short position to close");
        }
        createTrade(localSymbol, price, volume, Direction.BUY, Offset.CLOSE);
        log.info("buyClose:tradingDay={},localSymbol={},price={},volume={}", App.instance().tradingDay(), localSymbol, price, volume);
    }

    @Override
    public void sellOpen(String localSymbol, double price, int volume) {
        if (volume <= 0) {
            log.info("sellOpen:tradingDay={},localSymbol={},price={},volume={},volume<=0,ignore this sellOpen", App.instance().tradingDay(), localSymbol, price, volume);
            return;
        }
        createTrade(localSymbol, price, volume, Direction.SELL, Offset.OPEN);
        log.info("sellOpen:tradingDay={},localSymbol={},price={},volume={}", App.instance().tradingDay(), localSymbol, price, volume);
    }

    @Override
    public void sellClose(String localSymbol, double price, int volume) {
        if (volume <= 0) {
            log.info("sellClose:tradingDay={},localSymbol={},price={},volume={},volume<=0,ignore this sellClose", App.instance().tradingDay(), localSymbol, price, volume);
            return;
        }
        int longVolume = queryPosition(localSymbol).stream()
                .filter(p -> p.getPositionType() == PositionType.LONG)
                .mapToInt(Position::getVolume)
                .sum();
        if (longVolume < volume) {
            throw new IllegalArgumentException("no enough long position to close");
        }
        createTrade(localSymbol, price, volume, Direction.SELL, Offset.CLOSE);
        log.info("sellClose:tradingDay={},localSymbol={},price={},volume={}", App.instance().tradingDay(), localSymbol, price, volume);
    }

    @Override
    public List<Trade> queryTrade(String localSymbol, LocalDateTime from, LocalDateTime to) {
        return trades.stream()
                .filter(t -> localSymbol == null || t.getSymbol().equals(localSymbol))
                .filter(t -> from == null || !t.getTime().isBefore(from))
                .filter(t -> to == null || !t.getTime().isAfter(to))
                .collect(Collectors.toList());
    }

    @Override
    public List<Position> queryPosition(String localSymbol) {
        Map<String, List<Trade>> tradeMap = trades.stream().collect(Collectors.groupingBy(Trade::getSymbol));
        if (StringUtils.isBlank(localSymbol)) {
            //计算所有合约的持仓
            List<Position> positions = new ArrayList<>();
            for (String symbol : tradeMap.keySet()) {
                List<Trade> trades = tradeMap.get(symbol);
                List<Position> symbolPositions = calcPosition(trades);
                positions.addAll(symbolPositions);
            }
            return positions;
        } else {
            String symbol = symbol(localSymbol);
            return calcPosition(tradeMap.get(symbol));
        }
    }


    @Override
    public synchronized List<PositionDetail> queryPositionDetail(String localSymbol) {
        Map<String, List<Trade>> tradeMap = trades.stream().collect(Collectors.groupingBy(Trade::getSymbol));
        if (StringUtils.isBlank(localSymbol)) {
            //计算所有和玉的持仓明细
            List<PositionDetail> positionDetails = new ArrayList<>();
            for (String symbol : tradeMap.keySet()) {
                List<Trade> trades = tradeMap.get(symbol);
                List<PositionDetail> symbolPositionDetails = calcPositionDetail(trades);
                positionDetails.addAll(symbolPositionDetails);
            }
            return positionDetails;
        } else {
            String symbol = symbol(localSymbol);
            return calcPositionDetail(tradeMap.get(symbol));
        }
    }

    //计算单个合约交易记录的持仓
    private List<Position> calcPosition(List<Trade> trades) {
        if(CollectionUtils.isEmpty(trades)) return new ArrayList<>();

        trades.sort(Comparator.comparingInt(t->Integer.parseInt(t.getTradeId().replaceAll("[^0-9]",""))));
        int longVolume = 0;//多头仓位手数
        int shortVolume = 0;//空头仓位手数
        double longMoney = 0;//多头仓位总价，用于计算现有均价
        double shortMoney = 0;//空头仓位总价，用于计算现有均价
        for (Trade trade : trades) {
            if (trade.getDirection() == Direction.BUY) {
                if (trade.getOffset() == Offset.OPEN) {
                    longVolume += trade.getVolume();
                    longMoney += trade.getPrice() * trade.getVolume();
                } else {
                    shortVolume -= trade.getVolume();
                    shortMoney -= trade.getPrice() * trade.getVolume();
                }
            } else {
                if (trade.getOffset() == Offset.OPEN) {
                    shortVolume += trade.getVolume();
                    shortMoney += trade.getPrice() * trade.getVolume();
                } else {
                    longVolume -= trade.getVolume();
                    longMoney -= trade.getPrice() * trade.getVolume();
                }
            }
        }
        List<Position> positions = new ArrayList<>();
        if(longVolume > 0) {
            Position position = new Position();
            position.setSymbol(trades.getFirst().getSymbol());
            position.setExchange(trades.getFirst().getExchange());
            position.setPositionType(PositionType.LONG);
            position.setVolume(longVolume);
            position.setPrice(longMoney / longVolume);
            positions.add(position);
        }
        if(shortVolume > 0) {
            Position position = new Position();
            position.setSymbol(trades.getFirst().getSymbol());
            position.setExchange(trades.getFirst().getExchange());
            position.setPositionType(PositionType.SHORT);
            position.setVolume(shortVolume);
            position.setPrice(shortMoney / shortVolume);
            positions.add(position);
        }
        return positions;
    }

    private List<PositionDetail> calcPositionDetail(List<Trade> trades) {
        if(CollectionUtils.isEmpty(trades)) return new ArrayList<>();
        trades.sort(Comparator.comparingInt(t->Integer.parseInt(t.getTradeId().replaceAll("[^0-9]",""))));

        List<PositionDetail> positionDetails = new ArrayList<>();
        for (Trade trade : trades) {
            if(trade.getOffset() == Offset.OPEN) {
                PositionDetail positionDetail = new PositionDetail();
                positionDetail.setSymbol(trade.getSymbol());
                positionDetail.setExchange(trade.getExchange());
                positionDetail.setPositionType(trade.getDirection() == Direction.BUY ? PositionType.LONG : PositionType.SHORT);
                positionDetail.setOpenDate(TimeUtils.formatDate(trade.getTime()));
                positionDetail.setTradeId(trade.getTradeId());
                positionDetail.setVolume(trade.getVolume());
                positionDetail.setOpenPrice(trade.getPrice());
                positionDetail.setTradingDay(TimeUtils.formatDate(trade.getTime()));
                positionDetails.add(positionDetail);
            } else {
                //先开先平
                PositionType canClosePositionType = trade.getDirection() == Direction.BUY ? PositionType.SHORT : PositionType.LONG;
                List<PositionDetail> canClosePositionDetails = positionDetails.stream()
                        .filter(p->p.getPositionType().equals(canClosePositionType))
                        .filter(p->p.getVolume()>0)
                        .toList();
                int needCloseVolume = trade.getVolume();
                for(PositionDetail positionDetail : canClosePositionDetails) {
                    if(needCloseVolume <=0){
                        break;
                    }
                    int canCloseVolume = Math.min(needCloseVolume, positionDetail.getVolume());
                    positionDetail.setVolume(positionDetail.getVolume() - canCloseVolume);
                    needCloseVolume = needCloseVolume - canCloseVolume;
                }
            }
        }
        return positionDetails.stream()
                .filter(p->p.getVolume()>0)
                .collect(Collectors.toList());
    }


    @Override
    public List<Order> queryOrder(String localSymbol, LocalDateTime from, LocalDateTime to) {
        throw new UnsupportedOperationException("Not supported yet.");
    }

    @Override
    public void userLogin() {
        throw new UnsupportedOperationException("Not supported yet.");
    }

    @Override
    public void userLogout() {
        throw new UnsupportedOperationException("Not supported yet.");
    }

    @Override
    public void cancel(String orderId, String localSymbol) {
        // 即时成交无需取消
        log.info("cancel:tradingDay={},orderId={},localSymbol={}", App.instance().tradingDay(), orderId, localSymbol);
    }

    @Override
    public synchronized OrderHandle submitOpenLong(String localSymbol, double price, int volume, String orderRef) {
        createTrade(localSymbol, price, volume, Direction.BUY, Offset.OPEN);
        return new OrderHandle(orderRef, CompletableFuture.completedFuture(null));
    }

    @Override
    public synchronized OrderHandle submitOpenShort(String localSymbol, double price, int volume, String orderRef) {
        createTrade(localSymbol, price, volume, Direction.SELL, Offset.OPEN);
        return new OrderHandle(orderRef, CompletableFuture.completedFuture(null));
    }

    @Override
    public synchronized OrderHandle submitCloseShort(String localSymbol, double price, int volume, String orderRef) {
        createTrade(localSymbol, price, volume, Direction.BUY, Offset.CLOSE);
        return new OrderHandle(orderRef, CompletableFuture.completedFuture(null));
    }

    @Override
    public synchronized OrderHandle submitCloseLong(String localSymbol, double price, int volume, String orderRef) {
        createTrade(localSymbol, price, volume, Direction.SELL, Offset.CLOSE);
        return new OrderHandle(orderRef, CompletableFuture.completedFuture(null));
    }

    @Override
    public CompletableFuture<Void> submitCancel(String orderId, String localSymbol) {
        cancel(orderId, localSymbol);
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public void cancelAll() {
        // 即时成交无需取消
        log.info("cancelAll:tradingDay={},needCancelOrders={}", App.instance().tradingDay(), "null");
    }

    @Override
    public MdApi mdApi() {
        throw new UnsupportedOperationException("Not supported yet.");
    }

    @Override
    public TdApi tdApi() {
        throw new UnsupportedOperationException("Not supported yet.");
    }

    @Override
    public void subscribe(String symbol) {
    }

    @Override
    public void subscribe(List<String> symbols) {
    }

    @Override
    public void unsubscribe(String symbol) {
    }

    @Override
    public Account queryAccount() {

        double balance = App.instance().config().getDouble("initBalance");

        if (CollectionUtils.isEmpty(trades)) {
            return new Account("TEST", balance, 0, balance);
        } else {
            double marginUsed = 0.0;

            List<PositionDetail_> positionDetails = new ArrayList<>();
//            trades.sort(Comparator.comparing(Trade::getTime));

            for(Trade trade : trades) {
                String symbol = trade.getSymbol();
                Exchange exchange = trade.getExchange();
                double price = trade.getPrice();
                int volume = trade.getVolume();
                Direction direction = trade.getDirection();
                Offset offset = trade.getOffset();
                Contract contract = TestUtils.getContract(symbol);
                double size = contract.getSize();

                double marginRatio = direction == Direction.BUY ? contract.getLongMarginRatio() : contract.getShortMarginRatio();

                if (offset == Offset.OPEN) {
                    //开仓占用保证金
                    marginUsed += price * volume * size * marginRatio;
                    //增加一笔持仓明细
                    PositionType positionType = direction == Direction.BUY ? PositionType.LONG : PositionType.SHORT;
                    positionDetails.add(new PositionDetail_(symbol, exchange, positionType, volume, price, 0));
                } else {
                    // 平仓：释放保证金，更新盈亏
                    int needRelease = volume;
                    PositionType needClosedPositionType = direction == Direction.BUY ? PositionType.SHORT : PositionType.LONG;
                    for (PositionDetail_ detail : positionDetails) {

                        if (needRelease == 0) {
                            break;
                        }

                        if (detail.getSymbol().equals(symbol) && detail.getPositionType().equals(needClosedPositionType)) {
                            int canReleased = detail.getVolume() - detail.getCloseVolume();
                            if (canReleased > 0) {

                                //持仓明细更新
                                int released = Math.min(canReleased, needRelease);
                                detail.setCloseVolume(released + detail.getCloseVolume());
                                needRelease -= released;

                                //释放保证金
                                marginUsed -= detail.getPrice() * released * size * marginRatio;

                                //计算盈亏
                                double priceDiff = detail.getPositionType() == PositionType.LONG ? (price - detail.getPrice()) : (detail.getPrice() - price);
                                double profit = priceDiff * released * size;
                                balance += profit;
                            }
                        }
                    }

                    //如果全部计算完了，发现有平不掉的，则抛出异常
                    if (needRelease > 0) {
                        throw new IllegalArgumentException("close volume greater than open");
                    }
                }

            }
            return new Account("TEST", balance, marginUsed, balance - marginUsed);
        }


    }

}
