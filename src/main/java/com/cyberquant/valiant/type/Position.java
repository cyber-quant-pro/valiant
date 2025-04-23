package com.cyberquant.valiant.type;


import com.alibaba.fastjson2.JSONObject;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import static com.cyberquant.valiant.Constants.POSITION_TYPE_MAP;

@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class Position {

    private String symbol;

    private Exchange exchange;

    private PositionType positionType;

    /**
     * 当前该合约方向的总持仓，随着客户开仓平仓而变动
     */
    private long volume;

    /**
     * 当前该合约方向的今日持仓，随着客户开仓平今而变动
     * 注意 上期/能源 区分今仓和昨仓记录，昨仓平仓需要单独指定平昨仓。
     */
    private long tdVolume;

    /**
     * 昨日持仓，也即历史持仓，不在随着最新的开仓平今而变动，需要特别注意
     * 注意 上期/能源 区分今仓和昨仓记录，昨仓平仓需要单独指定平昨仓。
     */
    private long ydVolume;

    /**
     * 持仓价，即开仓成本，绝对按照开仓时的价格计算均值的
     */
    private double price;

    /**
     * 持仓盈亏，绝对按照最新价和持仓价计算的盈亏
     */
    private double pnl;


    public Position(JSONObject data){
        symbol = data.getString("instrumentID");
        exchange = Exchange.valueOf(data.getString("exchangeID"));
        positionType = POSITION_TYPE_MAP.get(data.getString("posiDirection"));
        volume = data.getInteger("position");
        tdVolume = data.getInteger("todayPosition");
        ydVolume = data.getLong("ydPosition");
        price = data.getDouble("openCost");
        pnl = data.getDouble("positionProfit");


    }

}
