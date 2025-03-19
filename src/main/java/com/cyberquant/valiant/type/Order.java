package com.cyberquant.valiant.type;


import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.utils.TimeUtils;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDateTime;

import static com.cyberquant.valiant.Constants.*;

@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
@Slf4j
public class Order {

    private String localOrderId;

    private String symbol;

    private Exchange exchange;

    private String orderId;

    private OrderType orderType;

    private Direction direction;

    private Offset offset;

    private double price;

    //报单数量
    private long volume;

    //成交数量
    private long traded;

    private Status status;

    private String statusMsg;

    //报单时间
    private LocalDateTime time;

    //最后更新时间
    private LocalDateTime updateTime;

    private boolean isLocal;


    public Order(JSONObject data){

        try{
            localOrderId = data.getString("orderLocalID");
            symbol = data.getString("instrumentID");
            exchange = Exchange.valueOf(data.getString("exchangeID"));
            orderId = data.getString("orderSysID");
//        orderType = OrderType.valueOf(data.getString("orderType"));
            direction = DIRECTION_TYPE_MAP.get(data.getString("direction"));
            offset = OFFSET_TYPE_MAP.get(data.getString("combOffsetFlag"));
            price = data.getDouble("limitPrice");
            volume = data.getLong("volumeTotalOriginal");

            status = STATUS_TYPE_MAP.get(data.getString("orderStatus"));
            statusMsg = data.getString("statusMsg");
            traded = data.getLong("volumeTraded");

            String gtdDate = data.getString("GTDDate");
            time = TimeUtils.parseDateTime(gtdDate + " " + data.getString("insertTime"));
            updateTime = TimeUtils.parseDateTime(gtdDate + " " + data.getString("updateTime"));
        }catch (Exception e){
            log.error("order error", e);
            log.error("order parse error,data:{},error:{}",data,e.getMessage());
        }



    }




}
