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
     * Bar 的时间标签。实盘 MINUTE、MINUTE_5、HOUR 使用窗口起点 start。
     * 完整的 {@code [start, end)} Bar 最早在 end 可用。
     * TAIL、DAY 使用所属交易日的 00:00 作为标签，实际完成时间取该合约的聚合截止点。
     * RenkoDispatcher 生成的 PRICE_CHANGE_05 使用构建时的本地时间。
     * 历史 CSV 回放沿用文件的 time 列，调用方需核对源数据的标签口径。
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

    /** bar 区间内成交额。 */
    private double turnover;

    /** 当前交易日累计成交额。 */
    private double cumulativeTurnover;

    /** 成交额字段是否由真实 Tick 或明确的历史数据提供。 */
    private boolean turnoverAvailable;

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

    /**
     * 创建与源 Bar 无共享可变状态的快照。
     *
     * @param source 源 Bar
     * @return Bar 快照
     */
    public static Bar copyOf(Bar source) {
        if (source == null) {
            return null;
        }
        Bar copy = new Bar();
        copy.symbol = source.symbol;
        copy.exchange = source.exchange;
        copy.time = source.time;
        copy.open = source.open;
        copy.high = source.high;
        copy.low = source.low;
        copy.close = source.close;
        copy.volume = source.volume;
        copy.cumulativeVolume = source.cumulativeVolume;
        copy.turnover = source.turnover;
        copy.cumulativeTurnover = source.cumulativeTurnover;
        copy.turnoverAvailable = source.turnoverAvailable;
        copy.openInterest = source.openInterest;
        copy.newOpenInterest = source.newOpenInterest;
        copy.type = source.type;
        copy.tradingDay = source.tradingDay;
        return copy;
    }
}
