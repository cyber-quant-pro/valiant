package com.cyberquant.valiant.type;


import com.alibaba.fastjson2.JSONObject;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;

import static com.cyberquant.valiant.Constants.DIRECTION_TYPE_MAP;
import static com.cyberquant.valiant.Constants.POSITION_TYPE_MAP;

@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class PositionDetail {

    private String symbol;

    private Exchange exchange;

    private PositionType positionType;


    //返回的值永远是上一个交易日的值，这个字段实际上就失去了意义
    @Deprecated
    private String openDate;

    private String tradeId;

    /**
     * 当前该合约方向的总持仓，随着客户开仓平仓而变动
     */
    private int volume;

    private double openPrice;

    private String tradingDay;

    public PositionDetail(JSONObject data){
        symbol = data.getString("instrumentID");
        exchange = Exchange.valueOf(data.getString("exchangeID"));
        Direction direction = DIRECTION_TYPE_MAP.get(data.getString("direction"));
        positionType = direction == Direction.BUY ? PositionType.LONG : PositionType.SHORT;
        openDate = data.getString("openDate");
        tradeId = data.getString("tradeID");
        volume = data.getInteger("volume");
        openPrice = data.getDouble("openPrice");
        tradingDay = data.getString("tradingDay");
    }


}
