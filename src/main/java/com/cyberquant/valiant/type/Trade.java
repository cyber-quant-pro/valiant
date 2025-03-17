package com.cyberquant.valiant.type;


import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.utils.TimeUtils;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

import static com.cyberquant.valiant.Constants.DIRECTION_TYPE_MAP;
import static com.cyberquant.valiant.Constants.OFFSET_TYPE_MAP;

@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class Trade {

    private String localOrderId;

    private String orderId;

    private String tradeId;

    private String symbol;

    private Exchange exchange;

    private Direction direction;

    private Offset offset;

    private double price;

    private long volume;

    private LocalDateTime time;

    private boolean isLocal;

    public Trade(JSONObject data){
        localOrderId = data.getString("orderLocalID");
        orderId = data.getString("orderSysID");
        tradeId = data.getString("tradeID");
        symbol = data.getString("instrumentID");
        exchange = Exchange.valueOf(data.getString("exchangeID"));
        direction = DIRECTION_TYPE_MAP.get(data.getString("direction"));
        offset = OFFSET_TYPE_MAP.get(data.getString("offsetFlag"));
        price = data.getDouble("price");
        volume = data.getLong("volume");
        time = TimeUtils.parseDateTime(data.getString("tradeDate") + " " + data.getString("tradeTime"));
        isLocal = false;
    }

}
