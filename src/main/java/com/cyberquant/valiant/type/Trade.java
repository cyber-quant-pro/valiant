package com.cyberquant.valiant.type;


import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.logging.LogEvents;
import com.cyberquant.valiant.utils.TimeUtils;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDateTime;

import static com.cyberquant.valiant.Constants.DIRECTION_TYPE_MAP;
import static com.cyberquant.valiant.Constants.OFFSET_TYPE_MAP;

@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
@Slf4j
public class Trade {

    /** CTP client order reference used to correlate a fill with its submission. */
    private String orderRef;

    private String localOrderId;

    private String orderId;

    private String tradeId;

    private String symbol;

    private Exchange exchange;

    private Direction direction;

    private Offset offset;

    private double price;

    private int volume;

    private LocalDateTime time;

    private boolean isLocal;

    public Trade(JSONObject data){
        try{
            orderRef = data.getString("orderRef");
            localOrderId = data.getString("orderLocalID");
            orderId = data.getString("orderSysID");
            tradeId = data.getString("tradeID");
            symbol = data.getString("instrumentID");
            exchange = Exchange.valueOf(data.getString("exchangeID"));
            direction = DIRECTION_TYPE_MAP.get(data.getString("direction"));
            offset = OFFSET_TYPE_MAP.get(data.getString("offsetFlag"));
            price = data.getDouble("price");
            volume = data.getInteger("volume");
            time = TimeUtils.parseDateTime(data.getString("tradeDate") + " " + data.getString("tradeTime"));
            isLocal = false;
        } catch (Exception e){
            log.error("event={} model=Trade", LogEvents.MODEL_PARSE_FAILED, e);
        }

    }

    public static Trade copyOf(Trade source) {
        if (source == null) {
            return null;
        }
        return Trade.builder()
                .orderRef(source.orderRef)
                .localOrderId(source.localOrderId)
                .orderId(source.orderId)
                .tradeId(source.tradeId)
                .symbol(source.symbol)
                .exchange(source.exchange)
                .direction(source.direction)
                .offset(source.offset)
                .price(source.price)
                .volume(source.volume)
                .time(source.time)
                .isLocal(source.isLocal)
                .build();
    }

}
