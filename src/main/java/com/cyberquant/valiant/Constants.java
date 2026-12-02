package com.cyberquant.valiant;

import com.cyberquant.valiant.type.*;
import com.google.common.collect.Lists;


import java.util.HashMap;
import java.util.Map;
import java.util.List;

import static com.cyberquant.valiant.constants.Ctp.*;

public class Constants {


    public static final List<String> NULL_STRINGS = Lists.newArrayList();
    static {
        NULL_STRINGS.add("null");
        NULL_STRINGS.add("NULL");
        NULL_STRINGS.add("Null");
        NULL_STRINGS.add("NA");
    }

    public static boolean nullStr(String str) {
        return NULL_STRINGS.contains(str);
    }

    public static final Map<String,Product> PRODUCT_CLASS_TYPE_MAP = new HashMap<>();
    static {
        PRODUCT_CLASS_TYPE_MAP.put(THOST_FTDC_PC_Futures, Product.FUTURES);
        PRODUCT_CLASS_TYPE_MAP.put(THOST_FTDC_PC_Options, Product.OPTION);
        PRODUCT_CLASS_TYPE_MAP.put(THOST_FTDC_PC_SpotOption, Product.OPTION);
        PRODUCT_CLASS_TYPE_MAP.put(THOST_FTDC_PC_Combination, Product.SPREAD);
    }


    public static final Map<String, Exchange> EXCHANGE_TYPE_MAP = new HashMap<>();
    static {
        EXCHANGE_TYPE_MAP.put("CFFEX", Exchange.CFFEX);
        EXCHANGE_TYPE_MAP.put("SHFE", Exchange.SHFE);
        EXCHANGE_TYPE_MAP.put("CZCE", Exchange.CZCE);
        EXCHANGE_TYPE_MAP.put("DCE", Exchange.DCE);
        EXCHANGE_TYPE_MAP.put("INE", Exchange.INE);
        EXCHANGE_TYPE_MAP.put("GFEX", Exchange.GFEX);
        EXCHANGE_TYPE_MAP.put("TTS", Exchange.TTS);
    }

    public static final Map<String, OptionType> OPTION_TYPE_MAP = new HashMap<>();
    static {
        OPTION_TYPE_MAP.put(THOST_FTDC_CP_CallOptions, OptionType.CALL);
        OPTION_TYPE_MAP.put(THOST_FTDC_CP_PutOptions, OptionType.PUT);
    }

    public static final Map<String, Direction> DIRECTION_TYPE_MAP = new HashMap<>();
    static {
        DIRECTION_TYPE_MAP.put(THOST_FTDC_D_Buy, Direction.BUY);
        DIRECTION_TYPE_MAP.put(THOST_FTDC_D_Sell, Direction.SELL);
    }

    public static final Map<String, PositionType> POSITION_TYPE_MAP = new HashMap<>();
    static {
        POSITION_TYPE_MAP.put(THOST_FTDC_PD_Long, PositionType.LONG);
        POSITION_TYPE_MAP.put(THOST_FTDC_PD_Short, PositionType.SHORT);
    }

    public static final Map<String, Offset> OFFSET_TYPE_MAP = new HashMap<>();
    static {
        OFFSET_TYPE_MAP.put(THOST_FTDC_OF_Open, Offset.OPEN);
        OFFSET_TYPE_MAP.put(THOST_FTDC_OF_Close, Offset.CLOSE);
        OFFSET_TYPE_MAP.put(THOST_FTDC_OF_CloseToday, Offset.CLOSETODAY);
        OFFSET_TYPE_MAP.put(THOST_FTDC_OF_CloseYesterday, Offset.CLOSEYESTERDAY);
        //TODO
    }


    public static final Map<String, Status> STATUS_TYPE_MAP = new HashMap<>();
    static {
        STATUS_TYPE_MAP.put(THOST_FTDC_OST_AllTraded,Status.TRADED);
        STATUS_TYPE_MAP.put(THOST_FTDC_OST_PartTradedQueueing,Status.PART_TRADED);
        STATUS_TYPE_MAP.put(THOST_FTDC_OST_PartTradedNotQueueing,Status.PART_TRADED_NOT_QUEUEING);
        STATUS_TYPE_MAP.put(THOST_FTDC_OST_NoTradeQueueing,Status.NO_TRADE);
        STATUS_TYPE_MAP.put(THOST_FTDC_OST_NoTradeNotQueueing,Status.NO_TRADE_NOT_QUEUEING);
        STATUS_TYPE_MAP.put(THOST_FTDC_OST_Canceled,Status.CANCELED);
        STATUS_TYPE_MAP.put(THOST_FTDC_OST_Unknown,Status.UN_KNOWN);
        STATUS_TYPE_MAP.put(THOST_FTDC_OST_NotTouched,Status.NOT_TOUCHED);
        STATUS_TYPE_MAP.put(THOST_FTDC_OST_Touched,Status.TOUCHED);
    }


}
