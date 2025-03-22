package com.cyberquant.valiant.type;


import com.alibaba.fastjson2.JSONObject;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import static com.cyberquant.valiant.Constants.DIRECTION_TYPE_MAP;

@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class Position {

    private String symbol;

    private Exchange exchange;

    private Direction direction;

    private int volume;

    /**
     * 持仓价
     */
    private double price;

    private double pnl;

    private double ydVolume;

    /**
     * 开仓价
     */
    private double openPrice;

    private double floatPnl;


    public Position(JSONObject data){
        symbol = data.getString("instrumentID");
        exchange = Exchange.valueOf(data.getString("exchangeID"));
        direction = DIRECTION_TYPE_MAP.get(data.getString("posiDirection"));
        volume = data.getInteger("openVolume");
        price = data.getDouble("price");


    }

}
