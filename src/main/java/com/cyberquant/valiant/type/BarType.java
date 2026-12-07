package com.cyberquant.valiant.type;

/** Bar 的聚合类型。 */
public enum BarType {

    //基于时间间隔的
    MINUTE,

    MINUTE_5,

    HOUR,

    /** 取该交易日内起点早于尾盘截止点的分钟 Bar。默认截止点为该合约日盘收盘前一分钟。 */
    TAIL,

    /** 取该交易日内起点早于日盘收盘截止点的分钟 Bar，包含属于该交易日的夜盘。 */
    DAY,


    // 基于价格变动
    PRICE_CHANGE_02,

    PRICE_CHANGE_05,

    PRICE_CHANGE_1,

    // 基于成交量
    VOLUME_1,

    // 基于成交额
    DOLLAR_1,

    DOLLAR_2,



}
