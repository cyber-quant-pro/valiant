package com.cyberquant.valiant.type;


import lombok.Data;

import java.time.LocalDateTime;

@Data
public class Bar {

    /**
     * 合约编码，例如:FG509
     */
    private String symbol;

    /**
     * 交易所
     */
    private Exchange exchange;

    /**
     * bar生成时间
     */
    private LocalDateTime time;

    /**
     * 开盘价
     */
    private double open;

    /**
     * 最高价
     */
    private double high;

    /**
     * 最低价
     */
    private double low;

    /**
     * 收盘价
     */
    private double close;

    /**
     * bar区间内成交量
     */
    private int volume;

    /**
     * 当前交易日累计成交量
     */
    private int cumulativeVolume;

    /**
     * 当前持仓量
     */
    private int openInterest;

    /**
     * bar区间内新增持仓量
     */
    private int newOpenInterest;

    /**
     * bar的类型
     */
    private BarType type;


    /**
     * 交易日
     */
    private String tradingDay;






}
