package com.cyberquant.valiant.type;


import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.utils.SymbolUtils;
import com.cyberquant.valiant.utils.TimeUtils;
import lombok.*;

import java.time.LocalDate;
import java.time.LocalDateTime;

import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

/**
 * 表示实时市场数据的 Tick 数据类，基于 CTP 接口的深度行情数据。
 */
@AllArgsConstructor
@NoArgsConstructor
@Builder
@Data
@Slf4j
public class Ticket {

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
    private long volume = 0;

    /**
     * 上一个ticket的成交量,默认为0
     */
    private long priVolume = 0;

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


    public Ticket(JSONObject data) {
        try {


            tradingDay = data.getString("tradingDay");

            //郑商所夜盘的tradingDay为当日日期，需要处理成标准的交易日
            if (exchange == Exchange.CZCE) {
                tradingDay = TimeUtils.formatDate(App.instance().tradingDay());
            }

            symbol = data.getString("instrumentID");

            String exchangeId = data.getString("exchangeID");
            if (StringUtils.isNotBlank(exchangeId)) {
                exchange = Exchange.valueOf(exchangeId);
            } else {
                exchange = Exchange.valueOf(SymbolUtils.exchangeOf(symbol));
            }


            LocalDateTime time = null;

            // 针对大商所 (DCE) 进行特殊处理
            if (exchange == Exchange.DCE) {
                String timestamp = LocalDate.now() + " " + data.getString("updateTime") + "." + data.getInteger("updateMillisec") / 100;
                DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.S");
                time = LocalDateTime.parse(timestamp, formatter);
            } else {
                // 正常情况下的 Tick 处理
                String timestamp = data.getString("actionDay") + " " + data.getString("updateTime") + "." + data.getInteger("updateMillisec") / 100;
                DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyyMMdd HH:mm:ss.S");
                try {
                    time = LocalDateTime.parse(timestamp, formatter);
                } catch (DateTimeParseException e) {
                    // 异常处理：使用当天日期拼接时间戳
                    timestamp = LocalDate.now() + " " + timestamp;
                    DateTimeFormatter fallbackFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd yyyyMMdd HH:mm:ss.S");
                    time = LocalDateTime.parse(timestamp, fallbackFormatter);
                }
            }

            this.time = time;

            lastPrice = data.getDouble("lastPrice");
            volume = data.getLong("volume");
            turnover = data.getDouble("turnover");
            openInterest = data.getDouble("openInterest").intValue();
            openPrice = data.getDouble("openPrice");
            highPrice = data.getDouble("highestPrice");
            lowPrice = data.getDouble("lowestPrice");
//            ticket.setClosePrice(field.getClosePrice());
            settlementPrice = data.getDouble("settlementPrice");
//            ticket.setCurrDelta(field.getCurrDelta());
            averagePrice = data.getDouble("averagePrice");
            bidPrice1 = data.getDouble("bidPrice1");
            bidPrice2 = data.getDouble("bidPrice2");
            bidPrice3 = data.getDouble("bidPrice3");
            bidPrice4 = data.getDouble("bidPrice4");
            bidPrice5 = data.getDouble("bidPrice5");
            bidVolume1 = data.getDouble("bidVolume1");
            bidVolume2 = data.getDouble("bidVolume2");
            bidVolume3 = data.getDouble("bidVolume3");
            bidVolume4 = data.getDouble("bidVolume4");
            bidVolume5 = data.getDouble("bidVolume5");
            askPrice1 = data.getDouble("askPrice1");
            askPrice2 = data.getDouble("askPrice2");
            askPrice3 = data.getDouble("askPrice3");
            askPrice4 = data.getDouble("askPrice4");
            askPrice5 = data.getDouble("askPrice5");
            askVolume1 = data.getDouble("askVolume1");
            askVolume2 = data.getDouble("askVolume2");
            askVolume3 = data.getDouble("askVolume3");
            askVolume4 = data.getDouble("askVolume4");
            askVolume5 = data.getDouble("askVolume5");
            preSettlementPrice = data.getDouble("preSettlementPrice");
            preClose = data.getDouble("preClosePrice");
            preOpenInterest = data.getDouble("preOpenInterest").intValue();
            limitUp = data.getDouble("upperLimitPrice");
            limitDown = data.getDouble("lowerLimitPrice");
//            ticket.setPreDelta(field.getPreDelta());
//            ticket.setBandingUpperPrice(field.getBandingUpperPrice());
//            ticket.setBandingLowerPrice(field.getBandingLowerPrice());
//            ticket.setReserve1(field.getReserve1());
//            ticket.setReserve2(field.getReserve2());
        } catch (Exception e) {
            log.error("parse ticket error", e);
            log.error("parse ticket error,data:{},error:{}", data, e.getMessage());
        }
    }


    // 构造函数（仅包含必填字段，其他使用默认值）
    public Ticket(LocalDateTime time, String symbol, Exchange exchange) {
        this.time = time;
        this.symbol = symbol;
        this.exchange = exchange;
    }

    // 全字段构造函数（可选）
    public Ticket(LocalDateTime time, String symbol, Exchange exchange, long volume, double lastPrice, double limitUp, double limitDown, int openInterest, double averagePrice, double settlementPrice, double preSettlementPrice, int preOpenInterest, double openPrice, double highPrice, double lowPrice, double preClose, double turnover, double bidPrice1, double bidPrice2, double bidPrice3, double bidPrice4, double bidPrice5, double askPrice1, double askPrice2, double askPrice3, double askPrice4, double askPrice5, double bidVolume1, double bidVolume2, double bidVolume3, double bidVolume4, double bidVolume5, double askVolume1, double askVolume2, double askVolume3, double askVolume4, double askVolume5) {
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
