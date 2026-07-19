package com.cyberquant.valiant.type;


import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.logging.LogEvents;
import com.cyberquant.valiant.utils.TimeUtils;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.time.LocalDateTime;

import static com.cyberquant.valiant.Constants.*;

@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
@Slf4j
public class Order {

    /** CTP client order reference, unique within the current trading session. */
    private String orderRef;

    private String localOrderId;

    private String symbol;

    private Exchange exchange;

    private String orderId;

    private OrderType orderType;

    private Direction direction;

    private Offset offset;

    private double price;

    //报单数量
    private int volume;

    //成交数量
    private int traded;

    private Status status;

    private String statusMsg;

    //报单时间
    private LocalDateTime time;

    //最后更新时间
    private LocalDateTime updateTime;

    private boolean isLocal;


    public Order(JSONObject data){

        try{
            orderRef = data.getString("orderRef");
            localOrderId = data.getString("orderLocalID");
            symbol = data.getString("instrumentID");
            exchange = Exchange.valueOf(data.getString("exchangeID"));
            orderId = data.getString("orderSysID");
//        orderType = OrderType.valueOf(data.getString("orderType"));
            direction = DIRECTION_TYPE_MAP.get(data.getString("direction"));
            offset = OFFSET_TYPE_MAP.get(data.getString("combOffsetFlag"));
            price = data.getDouble("limitPrice");
            volume = data.getInteger("volumeTotalOriginal");

            status = STATUS_TYPE_MAP.get(data.getString("orderStatus"));
            statusMsg = data.getString("statusMsg");
            traded = data.getInteger("volumeTraded");

            String insertDate = data.getString("insertDate");
            time = TimeUtils.parseDateTime(insertDate + " " + data.getString("insertTime"));
            //目前返回字段里面，没有updateDate,且因为现在报单最高可挂一个交易日，所以日期上二者必然相同
            if (StringUtils.isNotBlank(data.getString("updateTime"))) {
                updateTime = TimeUtils.parseDateTime(insertDate + " " + data.getString("updateTime"));
            }
        }catch (Exception e){
            log.error("event={} model=Order", LogEvents.MODEL_PARSE_FAILED, e);
        }



    }

    public static Order copyOf(Order source) {
        if (source == null) {
            return null;
        }
        return Order.builder()
                .orderRef(source.orderRef)
                .localOrderId(source.localOrderId)
                .symbol(source.symbol)
                .exchange(source.exchange)
                .orderId(source.orderId)
                .orderType(source.orderType)
                .direction(source.direction)
                .offset(source.offset)
                .price(source.price)
                .volume(source.volume)
                .traded(source.traded)
                .status(source.status)
                .statusMsg(source.statusMsg)
                .time(source.time)
                .updateTime(source.updateTime)
                .isLocal(source.isLocal)
                .build();
    }




}
