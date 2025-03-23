package com.cyberquant.valiant;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.adapter.MdApi;
import com.cyberquant.valiant.adapter.TdApi;
import com.cyberquant.valiant.type.*;
import com.cyberquant.valiant.utils.TestUtils;
import com.cyberquant.valiant.utils.TimeUtils;
import com.google.common.collect.Maps;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

import static com.cyberquant.valiant.utils.SymbolUtils.symbol;

@Slf4j
public class TestAction extends Action {

    private List<Trade> trades = new ArrayList<>();
    private double initialEquity = 1000000.0;
    private long tradeIdCounter = 0;

    TestAction() {
    }

    private String generateTradeId() {
        return "TEST_" + (++tradeIdCounter);
    }

    private void createTrade(String localSymbol, double price, long volume, Direction direction, Offset offset) {
        Trade trade = Trade.builder()
                .tradeId(generateTradeId())
                .symbol(localSymbol)
                .direction(direction)
                .offset(offset)
                .price(price)
                .volume(volume)
                .time(TimeUtils.getTradingDay())
                .isLocal(true)
                .build();
        trades.add(trade);
    }

    @Override
    public void buyOpen(String localSymbol, double price, int volume) {
        createTrade(localSymbol, price, volume, Direction.BUY, Offset.OPEN);
    }

    @Override
    public void buyClose(String localSymbol, double price, int volume) {
        long buyVolume = queryPosition(localSymbol).stream()
                .filter(p -> p.getDirection() == Direction.BUY)
                .mapToLong(Position::getVolume)
                .sum();
        if (buyVolume < volume) {
            throw new IllegalArgumentException("no buy volume to close");
        }
        createTrade(localSymbol, price, volume, Direction.BUY, Offset.CLOSE);
    }

    @Override
    public void sellOpen(String localSymbol, double price, int volume) {
        createTrade(localSymbol, price, volume, Direction.SELL, Offset.OPEN);
    }

    @Override
    public void sellClose(String localSymbol, double price, int volume) {
        long sellVolume = queryPosition(localSymbol).stream()
                .filter(p -> p.getDirection() == Direction.SELL)
                .mapToLong(Position::getVolume)
                .sum();
        if (sellVolume < volume) {
            throw new IllegalArgumentException("no sell volume to close");
        }
        createTrade(localSymbol, price, volume, Direction.SELL, Offset.CLOSE);
    }

    @Override
    public List<Trade> queryTrade(String localSymbol, LocalDateTime from, LocalDateTime to) {
        return trades.stream()
                .filter(t -> t.getSymbol().equals(localSymbol))
                .filter(t -> !t.getTime().isBefore(from) && !t.getTime().isAfter(to))
                .collect(Collectors.toList());
    }

    @Override
    public List<Position> queryPosition(String localSymbol) {
        Map<String,List<Trade>> tradeMap = trades.stream().collect(Collectors.groupingBy(Trade::getSymbol));
        String symbol = symbol(localSymbol);
        return calcPosition(tradeMap.get(symbol));
    }


    private List<Position> calcPosition(List<Trade> trades) {
        if(CollectionUtils.isEmpty(trades)) return new ArrayList<>();

        trades.sort(Comparator.comparing(Trade::getTime));
        long buyVolume = 0;
        long sellVolume = 0;
        for (Trade trade : trades) {
            if (trade.getDirection() == Direction.BUY) {
                if (trade.getOffset() == Offset.OPEN) {
                    buyVolume += trade.getVolume();
                } else {
                    buyVolume -= trade.getVolume();
                }
            } else {
                if (trade.getOffset() == Offset.OPEN) {
                    sellVolume += trade.getVolume();
                } else {
                    sellVolume -= trade.getVolume();
                }
            }
        }
        List<Position> positions = new ArrayList<>();
        if(buyVolume > 0) {
            Position position = new Position();
            position.setSymbol(trades.get(0).getSymbol());
            position.setExchange(trades.get(0).getExchange());
            position.setDirection(Direction.BUY);
            position.setVolume(buyVolume);
            positions.add(position);
        }
        if(sellVolume > 0) {
            Position position = new Position();
            position.setSymbol(trades.get(0).getSymbol());
            position.setExchange(trades.get(0).getExchange());
            position.setDirection(Direction.SELL);
            position.setVolume(sellVolume);
            positions.add(position);
        }
        return positions;
    }

    // 其他方法
    @Override
    public void buySwitch(String localSymbol, double price, int volume) {
        List<Position> positions = queryPosition(localSymbol);
        long sellVolume = positions.stream()
                .filter(p->p.getDirection() == Direction.SELL)
                .mapToLong(Position::getVolume)
                .sum();
        if(sellVolume > 0) {
            createTrade(localSymbol, price, sellVolume, Direction.SELL, Offset.CLOSE);
        }
        createTrade(localSymbol, price, volume, Direction.BUY, Offset.OPEN);
    }

    @Override
    public void sellSwitch(String localSymbol, double price, int volume) {
        List<Position> positions = queryPosition(localSymbol);
        long buyVolume = positions.stream()
                .filter(p->p.getDirection()==Direction.BUY)
                .mapToLong(Position::getVolume)
                .sum();
        if(buyVolume > 0) {
            createTrade(localSymbol, price, buyVolume, Direction.BUY, Offset.CLOSE);
        }
        createTrade(localSymbol, price, volume, Direction.SELL, Offset.OPEN);
    }

    @Override
    public void close(String localSymbol, double price) {
        List<Position> positions = queryPosition(localSymbol);
        long buyVolume = positions.stream()
                .filter(p->p.getDirection()==Direction.BUY)
                .mapToLong(Position::getVolume)
                .sum();
        if(buyVolume > 0) {
            createTrade(localSymbol, price, buyVolume, Direction.BUY, Offset.CLOSE);
        }
        long sellVolume = positions.stream()
                .filter(p->p.getDirection()==Direction.SELL)
                .mapToLong(Position::getVolume)
                .sum();
        if(sellVolume > 0) {
            createTrade(localSymbol, price, sellVolume, Direction.SELL, Offset.CLOSE);
        }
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
    }

    @Override
    public void cancelAll() {
        // 即时成交无需取消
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
        TestUtils.Result result = TestUtils.calculateEquityAndMargin(initialEquity,trades,getContractSpec());
        return new Account("TEST", result.getFinalEquity(), result.getMarginUsed(), result.getFinalEquity() - result.getMarginUsed());
    }

    private Map<String, TestUtils.ContractSpec> getContractSpec() {
        JSONObject productConfig = JSON.parseObject(ClassLoader.getSystemResource("productConfig.json"));
        Map<String, TestUtils.ContractSpec> contractSpecs = Maps.newHashMap();
        productConfig.forEach((exchangeCode,e)->{
            JSONObject eConfig = (JSONObject)e;
            eConfig.forEach((product,p)->{
                JSONObject pConfig = (JSONObject)p;
                contractSpecs.put(product,new TestUtils.ContractSpec(pConfig.getDouble("marginRate"),pConfig.getInteger("tradeUnit")));
            });
        });
        return contractSpecs;
    }

}
