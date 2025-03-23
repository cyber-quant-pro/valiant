package com.cyberquant.valiant.utils;

import com.cyberquant.valiant.type.*;

import java.util.*;

import static com.cyberquant.valiant.utils.SymbolUtils.product;

public class TestUtils {

    public static class ContractSpec {
        private double marginRate; // 保证金率，例如 0.1 表示 10%
        private int contractSize; // 交易单元，例如每手对应的价值单位

        public ContractSpec(double marginRate, int contractSize) {
            this.marginRate = marginRate;
            this.contractSize = contractSize;
        }

        public double getMarginRate() {
            return marginRate;
        }

        public int getContractSize() {
            return contractSize;
        }
    }

    public static class Result {
        private double finalEquity; // 最终权益
        private double marginUsed;  // 保证金占用

        public Result(double finalEquity, double marginUsed) {
            this.finalEquity = finalEquity;
            this.marginUsed = marginUsed;
        }

        public double getFinalEquity() {
            return finalEquity;
        }

        public double getMarginUsed() {
            return marginUsed;
        }
    }

    public static class PositionInfo {
        long longVolume = 0;    // 多头仓位
        long shortVolume = 0;   // 空头仓位
        double longAvgPrice = 0.0;  // 多头平均价格
        double shortAvgPrice = 0.0; // 空头平均价格
    }

    public static Result calculateEquityAndMargin(double initialEquity,List<Trade> trades, Map<String/*product*/, ContractSpec> contractSpecs) {
        double cash = initialEquity;     // 当前现金
        Map<String, PositionInfo> positions = new HashMap<>(); // 持仓信息

        // 处理每笔交易
        for (Trade trade : trades) {
            String symbol = trade.getSymbol();
            String product = product(symbol);
            double price = trade.getPrice();
            long volume = trade.getVolume();
            Direction direction = trade.getDirection();
            Offset offset = trade.getOffset();
            double contractSize = contractSpecs.get(product).getContractSize();

            PositionInfo pos = positions.getOrDefault(symbol, new PositionInfo());

            if (direction == Direction.BUY) {
                if (offset == Offset.OPEN) {
                    // 买入开仓：增加多头仓位
                    updateAvgPrice(pos, true, pos.longVolume, volume, price);
                    pos.longVolume += volume;
                    cash -= price * volume * contractSize;
                } else if (offset == Offset.CLOSE && pos.longVolume > 0) {
                    // 买入平仓：减少多头仓位，结算盈亏
                    long closeVolume = Math.min(pos.longVolume, volume);
                    double profit = (pos.longAvgPrice - price) * closeVolume * contractSize; // 多头盈亏
                    cash += profit; // 结算盈亏到现金

                    pos.longVolume -= closeVolume;
                    cash -= price * volume * contractSize; // 平仓支付现金
                }
            } else { // SELL
                if (offset == Offset.OPEN) {
                    // 卖出开仓：增加空头仓位
                    updateAvgPrice(pos, false, pos.shortVolume, volume, price);
                    pos.shortVolume += volume;
                    cash += price * volume * contractSize;
                } else if (offset == Offset.CLOSE && pos.shortVolume > 0) {
                    // 卖出平仓：减少空头仓位，结算盈亏
                    long closeVolume = Math.min(pos.shortVolume, volume);
                    double profit = (price - pos.shortAvgPrice) * closeVolume * contractSize; // 空头盈亏
                    cash += profit; // 结算盈亏到现金

                    pos.shortVolume -= closeVolume;
                    cash += price * volume * contractSize; // 平仓收到现金
                }
            }

            if (pos.longVolume > 0 || pos.shortVolume > 0) {
                positions.put(symbol, pos);
            } else {
                positions.remove(symbol);
            }
        }

        // 计算保证金占用
        double marginUsed = 0.0;
        for (Map.Entry<String, PositionInfo> entry : positions.entrySet()) {
            String symbol = entry.getKey();
            String product = product(symbol);
            PositionInfo pos = entry.getValue();
            ContractSpec spec = contractSpecs.get(product);
            double longMargin = pos.longVolume * pos.longAvgPrice * spec.getContractSize() * spec.getMarginRate();
            double shortMargin = pos.shortVolume * pos.shortAvgPrice * spec.getContractSize() * spec.getMarginRate();
            marginUsed += longMargin + shortMargin;
        }

        // 最终权益 = 现金 + 未实现盈亏
        double finalEquity = cash;
        for (Map.Entry<String, PositionInfo> entry : positions.entrySet()) {
            String symbol = entry.getKey();
            String product = product(symbol);
            PositionInfo pos = entry.getValue();
            double contractSize = contractSpecs.get(product).getContractSize();
            // 未实现盈亏暂时用平均价格计算（实际应使用当前市场价格）
            double longValue = pos.longVolume * pos.longAvgPrice * contractSize;
            double shortValue = -pos.shortVolume * pos.shortAvgPrice * contractSize;
            finalEquity += longValue + shortValue;
        }

        return new Result(finalEquity, marginUsed);
    }

    private static void updateAvgPrice(PositionInfo pos, boolean isLong, long currentVolume, long volume, double price) {
        if (isLong) {
            if (currentVolume == 0) {
                pos.longAvgPrice = price;
            } else {
                pos.longAvgPrice = (pos.longAvgPrice * currentVolume + price * volume) / (currentVolume + volume);
            }
        } else {
            if (currentVolume == 0) {
                pos.shortAvgPrice = price;
            } else {
                pos.shortAvgPrice = (pos.shortAvgPrice * currentVolume + price * volume) / (currentVolume + volume);
            }
        }
    }
}