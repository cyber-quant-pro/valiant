package com.cyberquant.valiant.type;


import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.utils.SymbolUtils;
import com.cyberquant.valiant.utils.TimeUtils;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.function.Supplier;

import org.apache.commons.lang3.StringUtils;

/**
 * 表示实时市场数据的 Tick 数据类，基于 CTP 接口的深度行情数据。
 */
@AllArgsConstructor
@NoArgsConstructor
@Builder
@Data
public class Tick {

    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.BASIC_ISO_DATE;

    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm:ss");

    private static final double CTP_INVALID_NUMBER_THRESHOLD = 1.0E100;

    private String tradingDay;

    /**
     * 数据时间戳
     */
    private LocalDateTime time;

    /**
     * 合约代码（不含交易所后缀，如 "rb2205"）
     */
    private String symbol;

    /**
     * 交易所代码
     */
    private Exchange exchange;

    /**
     * 成交量（当日累计成交量），默认为 0
     */
    private int volume = 0;

    /**
     * 上一个tick的成交量,默认为0
     */
    private int prevVolume = 0;

    /** 上一笔已接受 Tick 的当日累计成交额。 */
    private double prevTurnover = 0;

    /**
     * 上一个tick的持仓量，默认为0
     */
    private int prevOpenInterest = 0;

    /**
     * 最新价（当前成交价），默认为 0
     */
    private double lastPrice = 0;

    /**
     * 涨停价，默认为 0
     */
    private double limitUp = 0;

    /**
     * 跌停价，默认为 0
     */
    private double limitDown = 0;

    /**
     * 持仓量（当前总持仓），默认为 0
     */
    private int openInterest = 0;

    /**
     * 均价（当日成交金额除以成交量），默认为 0
     */
    private double averagePrice = 0;

    /**
     * 当日结算价，默认为 0
     */
    private double settlementPrice = 0;

    /**
     * 昨日结算价，默认为 0
     */
    private double preSettlementPrice = 0;

    /**
     * 昨日持仓量，默认为 0
     */
    private int preOpenInterest = 0;

    /**
     * 开盘价（当日开盘价），默认为 0
     */
    private double openPrice = 0;

    /**
     * 最高价（当日最高成交价），默认为 0
     */
    private double highPrice = 0;

    /**
     * 最低价（当日最低成交价），默认为 0
     */
    private double lowPrice = 0;

    /**
     * 昨日收盘价，默认为 0
     */
    private double preClose = 0;

    /**
     * 成交金额（当日累计成交金额），默认为 0
     */
    private double turnover = 0;

    /**
     * 买一价，默认为 0
     */
    private double bidPrice1 = 0;

    /**
     * 买二价，默认为 0
     */
    private double bidPrice2 = 0;

    /**
     * 买三价，默认为 0
     */
    private double bidPrice3 = 0;

    /**
     * 买四价，默认为 0
     */
    private double bidPrice4 = 0;

    /**
     * 买五价，默认为 0
     */
    private double bidPrice5 = 0;

    /**
     * 卖一价，默认为 0
     */
    private double askPrice1 = 0;

    /**
     * 卖二价，默认为 0
     */
    private double askPrice2 = 0;

    /**
     * 卖三价，默认为 0
     */
    private double askPrice3 = 0;

    /**
     * 卖四价，默认为 0
     */
    private double askPrice4 = 0;

    /**
     * 卖五价，默认为 0
     */
    private double askPrice5 = 0;

    /**
     * 买一量，默认为 0
     */
    private double bidVolume1 = 0;

    /**
     * 买二量，默认为 0
     */
    private double bidVolume2 = 0;

    /**
     * 买三量，默认为 0
     */
    private double bidVolume3 = 0;

    /**
     * 买四量，默认为 0
     */
    private double bidVolume4 = 0;

    /**
     * 买五量，默认为 0
     */
    private double bidVolume5 = 0;

    /**
     * 卖一量，默认为 0
     */
    private double askVolume1 = 0;

    /**
     * 卖二量，默认为 0
     */
    private double askVolume2 = 0;

    /**
     * 卖三量，默认为 0
     */
    private double askVolume3 = 0;

    /**
     * 卖四量，默认为 0
     */
    private double askVolume4 = 0;

    /**
     * 卖五量，默认为 0
     */
    private double askVolume5 = 0;


    public Tick(JSONObject data) {
        copyFrom(from(data));
    }

    /**
     * 严格解析 CTP 行情。任何必填字段或事件时间不合法时直接失败，禁止构造部分 Tick。
     *
     * @param data CTP 深度行情字段
     * @return 完整 Tick
     */
    public static Tick from(JSONObject data) {
        return from(data, Clock.systemDefaultZone());
    }

    static Tick from(JSONObject data, Clock clock) {
        return from(data, clock, () -> {
            App app = App.instance();
            return app == null ? null : app.tradingDay();
        });
    }

    /** 仅在解析郑商所行情时向所属会话读取交易日。 */
    public static Tick from(JSONObject data, Supplier<LocalDateTime> sessionTradingDay) {
        return from(data, Clock.systemDefaultZone(), sessionTradingDay);
    }

    private static Tick from(JSONObject data, Clock clock, Supplier<LocalDateTime> sessionTradingDay) {
        if (data == null) {
            throw new IllegalArgumentException("tick data must not be null");
        }
        try {
            Tick tick = new Tick();
            tick.symbol = requireText(data, "instrumentID");
            tick.exchange = parseExchange(data, tick.symbol);
            tick.tradingDay = parseTradingDay(data, tick.exchange, sessionTradingDay);
            tick.time = parseEventTime(data, tick.exchange, clock);
            tick.lastPrice = requireNumber(data, "lastPrice");
            tick.volume = requireInteger(data, "volume");
            tick.turnover = optionalNumber(data, "turnover");
            tick.openInterest = requireInteger(data, "openInterest");
            tick.openPrice = optionalNumber(data, "openPrice");
            tick.highPrice = optionalNumber(data, "highestPrice");
            tick.lowPrice = optionalNumber(data, "lowestPrice");
            tick.settlementPrice = optionalNumber(data, "settlementPrice");
            tick.averagePrice = optionalNumber(data, "averagePrice");
            tick.bidPrice1 = optionalNumber(data, "bidPrice1");
            tick.bidPrice2 = optionalNumber(data, "bidPrice2");
            tick.bidPrice3 = optionalNumber(data, "bidPrice3");
            tick.bidPrice4 = optionalNumber(data, "bidPrice4");
            tick.bidPrice5 = optionalNumber(data, "bidPrice5");
            tick.bidVolume1 = optionalNumber(data, "bidVolume1");
            tick.bidVolume2 = optionalNumber(data, "bidVolume2");
            tick.bidVolume3 = optionalNumber(data, "bidVolume3");
            tick.bidVolume4 = optionalNumber(data, "bidVolume4");
            tick.bidVolume5 = optionalNumber(data, "bidVolume5");
            tick.askPrice1 = optionalNumber(data, "askPrice1");
            tick.askPrice2 = optionalNumber(data, "askPrice2");
            tick.askPrice3 = optionalNumber(data, "askPrice3");
            tick.askPrice4 = optionalNumber(data, "askPrice4");
            tick.askPrice5 = optionalNumber(data, "askPrice5");
            tick.askVolume1 = optionalNumber(data, "askVolume1");
            tick.askVolume2 = optionalNumber(data, "askVolume2");
            tick.askVolume3 = optionalNumber(data, "askVolume3");
            tick.askVolume4 = optionalNumber(data, "askVolume4");
            tick.askVolume5 = optionalNumber(data, "askVolume5");
            tick.preSettlementPrice = optionalNumber(data, "preSettlementPrice");
            tick.preClose = optionalNumber(data, "preClosePrice");
            tick.preOpenInterest = optionalInteger(data, "preOpenInterest");
            tick.limitUp = optionalNumber(data, "upperLimitPrice");
            tick.limitDown = optionalNumber(data, "lowerLimitPrice");
            return tick;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("invalid CTP tick: " + e.getMessage(), e);
        }
    }

    /**
     * 创建与源 Tick 无共享可变状态的快照。
     *
     * @param source 源 Tick
     * @return Tick 快照
     */
    public static Tick copyOf(Tick source) {
        if (source == null) {
            return null;
        }
        Tick copy = new Tick(source.time, source.symbol, source.exchange, source.volume, source.lastPrice,
            source.limitUp, source.limitDown, source.openInterest, source.averagePrice, source.settlementPrice,
            source.preSettlementPrice, source.preOpenInterest, source.openPrice, source.highPrice, source.lowPrice,
            source.preClose, source.turnover, source.bidPrice1, source.bidPrice2, source.bidPrice3, source.bidPrice4,
            source.bidPrice5, source.askPrice1, source.askPrice2, source.askPrice3, source.askPrice4, source.askPrice5,
            source.bidVolume1, source.bidVolume2, source.bidVolume3, source.bidVolume4, source.bidVolume5,
            source.askVolume1, source.askVolume2, source.askVolume3, source.askVolume4, source.askVolume5);
        copy.tradingDay = source.tradingDay;
        copy.prevVolume = source.prevVolume;
        copy.prevTurnover = source.prevTurnover;
        copy.prevOpenInterest = source.prevOpenInterest;
        return copy;
    }

    private static Exchange parseExchange(JSONObject data, String symbol) {
        String exchangeId = data.getString("exchangeID");
        String resolvedExchange = StringUtils.isNotBlank(exchangeId) ? exchangeId : SymbolUtils.exchangeOf(symbol);
        return Exchange.valueOf(resolvedExchange);
    }

    private static String parseTradingDay(JSONObject data, Exchange exchange, Supplier<LocalDateTime> sessionTradingDay) {
        String parsedTradingDay = requireText(data, "tradingDay");
        LocalDate.parse(parsedTradingDay, DATE_FORMATTER);
        if (exchange == Exchange.CZCE) {
            try {
                LocalDateTime applicationTradingDay = sessionTradingDay.get();
                if (applicationTradingDay != null) {
                    return TimeUtils.formatDate(applicationTradingDay);
                }
            } catch (RuntimeException ignored) {
                // 会话交易日暂不可用时沿用已校验的行情交易日。
            }
        }
        return parsedTradingDay;
    }

    private static LocalDateTime parseEventTime(JSONObject data, Exchange exchange, Clock clock) {
        String updateTime = requireText(data, "updateTime");
        LocalTime localTime = LocalTime.parse(updateTime, TIME_FORMATTER);
        int updateMillisec = requireInteger(data, "updateMillisec");
        if (updateMillisec < 0 || updateMillisec > 999) {
            throw new DateTimeParseException("updateMillisec out of range", Integer.toString(updateMillisec), 0);
        }

        String actionDay = data.getString("actionDay");
        LocalDate actionDate;
        if (StringUtils.isNotBlank(actionDay)) {
            actionDate = LocalDate.parse(actionDay, DATE_FORMATTER);
        } else if (Exchange.DCE.equals(exchange)) {
            actionDate = nearestReceiveDate(localTime, clock);
        } else {
            throw new DateTimeParseException("actionDay is blank", "", 0);
        }
        return LocalDateTime.of(actionDate, localTime).withNano(updateMillisec * 1_000_000);
    }

    private static LocalDate nearestReceiveDate(LocalTime updateTime, Clock clock) {
        LocalDate today = LocalDate.now(clock);
        LocalDateTime receivedAt = LocalDateTime.now(clock);
        List<LocalDate> candidates = List.of(today.minusDays(1), today, today.plusDays(1));
        return candidates.stream().min((left, right) -> {
            Duration leftDistance = Duration.between(LocalDateTime.of(left, updateTime), receivedAt).abs();
            Duration rightDistance = Duration.between(LocalDateTime.of(right, updateTime), receivedAt).abs();
            return leftDistance.compareTo(rightDistance);
        }).orElseThrow();
    }

    private static String requireText(JSONObject data, String field) {
        String value = data.getString(field);
        if (StringUtils.isBlank(value)) {
            throw new IllegalArgumentException(field + " is blank");
        }
        return value;
    }

    private static int requireInteger(JSONObject data, String field) {
        Number value = data.getObject(field, Number.class);
        if (value == null) {
            throw new IllegalArgumentException(field + " is missing");
        }
        return value.intValue();
    }

    private static int optionalInteger(JSONObject data, String field) {
        Number value = data.getObject(field, Number.class);
        return value == null ? 0 : value.intValue();
    }

    private static double requireNumber(JSONObject data, String field) {
        Number value = data.getObject(field, Number.class);
        if (value == null || !Double.isFinite(value.doubleValue())) {
            throw new IllegalArgumentException(field + " is missing or non-finite");
        }
        return value.doubleValue();
    }

    private static double optionalNumber(JSONObject data, String field) {
        Number value = data.getObject(field, Number.class);
        if (value == null || !Double.isFinite(value.doubleValue())
            || Math.abs(value.doubleValue()) >= CTP_INVALID_NUMBER_THRESHOLD) {
            return 0D;
        }
        return value.doubleValue();
    }

    private void copyFrom(Tick source) {
        Tick copy = copyOf(source);
        tradingDay = copy.tradingDay;
        time = copy.time;
        symbol = copy.symbol;
        exchange = copy.exchange;
        volume = copy.volume;
        prevVolume = copy.prevVolume;
        prevTurnover = copy.prevTurnover;
        prevOpenInterest = copy.prevOpenInterest;
        lastPrice = copy.lastPrice;
        limitUp = copy.limitUp;
        limitDown = copy.limitDown;
        openInterest = copy.openInterest;
        averagePrice = copy.averagePrice;
        settlementPrice = copy.settlementPrice;
        preSettlementPrice = copy.preSettlementPrice;
        preOpenInterest = copy.preOpenInterest;
        openPrice = copy.openPrice;
        highPrice = copy.highPrice;
        lowPrice = copy.lowPrice;
        preClose = copy.preClose;
        turnover = copy.turnover;
        bidPrice1 = copy.bidPrice1;
        bidPrice2 = copy.bidPrice2;
        bidPrice3 = copy.bidPrice3;
        bidPrice4 = copy.bidPrice4;
        bidPrice5 = copy.bidPrice5;
        askPrice1 = copy.askPrice1;
        askPrice2 = copy.askPrice2;
        askPrice3 = copy.askPrice3;
        askPrice4 = copy.askPrice4;
        askPrice5 = copy.askPrice5;
        bidVolume1 = copy.bidVolume1;
        bidVolume2 = copy.bidVolume2;
        bidVolume3 = copy.bidVolume3;
        bidVolume4 = copy.bidVolume4;
        bidVolume5 = copy.bidVolume5;
        askVolume1 = copy.askVolume1;
        askVolume2 = copy.askVolume2;
        askVolume3 = copy.askVolume3;
        askVolume4 = copy.askVolume4;
        askVolume5 = copy.askVolume5;
    }


    // 构造函数（仅包含必填字段，其他使用默认值）
    public Tick(LocalDateTime time, String symbol, Exchange exchange) {
        this.time = time;
        this.symbol = symbol;
        this.exchange = exchange;
    }

    // 全字段构造函数（可选）
    public Tick(LocalDateTime time, String symbol, Exchange exchange, int volume, double lastPrice, double limitUp, double limitDown, int openInterest, double averagePrice, double settlementPrice, double preSettlementPrice, int preOpenInterest, double openPrice, double highPrice, double lowPrice, double preClose, double turnover, double bidPrice1, double bidPrice2, double bidPrice3, double bidPrice4, double bidPrice5, double askPrice1, double askPrice2, double askPrice3, double askPrice4, double askPrice5, double bidVolume1, double bidVolume2, double bidVolume3, double bidVolume4, double bidVolume5, double askVolume1, double askVolume2, double askVolume3, double askVolume4, double askVolume5) {
        this.time = time;
        this.symbol = symbol;
        this.exchange = exchange;
        this.volume = volume;
        this.lastPrice = lastPrice;
        this.limitUp = limitUp;
        this.limitDown = limitDown;
        this.openInterest = openInterest;
        this.averagePrice = averagePrice;
        this.settlementPrice = settlementPrice;
        this.preSettlementPrice = preSettlementPrice;
        this.preOpenInterest = preOpenInterest;
        this.openPrice = openPrice;
        this.highPrice = highPrice;
        this.lowPrice = lowPrice;
        this.preClose = preClose;
        this.turnover = turnover;
        this.bidPrice1 = bidPrice1;
        this.bidPrice2 = bidPrice2;
        this.bidPrice3 = bidPrice3;
        this.bidPrice4 = bidPrice4;
        this.bidPrice5 = bidPrice5;
        this.askPrice1 = askPrice1;
        this.askPrice2 = askPrice2;
        this.askPrice3 = askPrice3;
        this.askPrice4 = askPrice4;
        this.askPrice5 = askPrice5;
        this.bidVolume1 = bidVolume1;
        this.bidVolume2 = bidVolume2;
        this.bidVolume3 = bidVolume3;
        this.bidVolume4 = bidVolume4;
        this.bidVolume5 = bidVolume5;
        this.askVolume1 = askVolume1;
        this.askVolume2 = askVolume2;
        this.askVolume3 = askVolume3;
        this.askVolume4 = askVolume4;
        this.askVolume5 = askVolume5;
    }

}
