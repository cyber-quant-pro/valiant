package com.cyberquant.valiant.type;


import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.Constants;
import com.cyberquant.valiant.logging.LogEvents;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDateTime;
import java.util.Optional;

import static com.cyberquant.valiant.Constants.EXCHANGE_TYPE_MAP;
import static com.cyberquant.valiant.Constants.PRODUCT_CLASS_TYPE_MAP;
import static com.cyberquant.valiant.utils.TimeUtils.parseDateEvenNull;

@AllArgsConstructor
@NoArgsConstructor
@Data
@Builder
@Slf4j
public class Contract {


    private String symbol;

    private Exchange exchange;

    private String name;

    private Product product;

    /**
     * 合约乘数
     */
    private int size;

    /**
     * 最小变动价位
     */
    private double priceTick;

    private int minVolume;
    private boolean stopSupport;
    private boolean netPosition;

    /**
     * 期权执行价
     */
    private double optionStrike;
    private String optionUnderlying;
    private OptionType optionType;
    private LocalDateTime optionExpiry;

    private LocalDateTime createDate;
    private LocalDateTime openDate;
    private LocalDateTime expireDate;
    private LocalDateTime startDeliveryDate;
    private LocalDateTime endDeliveryDate;


    private String instLifePhase;

    private boolean isTrading;

    private String positionType;

    private String positionDateType;

    private double longMarginRatio;

    private double shortMarginRatio;

    private boolean maxMarginSideAlgorithm;


    public Contract(JSONObject data) {
        try{
            Product product = Constants.PRODUCT_CLASS_TYPE_MAP.get(data.getString("productClass"));
            // 日期解析
            LocalDateTime endDeliveryDate = parseDateEvenNull(data.getString("endDelivDate"));
            LocalDateTime startDeliveryDate = parseDateEvenNull(data.getString("startDelivDate"));
            LocalDateTime openDate = parseDateEvenNull(data.getString("openDate"));
            LocalDateTime createDate = parseDateEvenNull(data.getString("createDate"));
            LocalDateTime expireDate = parseDateEvenNull(data.getString("expireDate"));

            boolean isTrading = data.getBoolean("isTrading");

            // 期权相关
            double optionStrike = 0.0;
            String optionUnderlying = "";
            OptionType optionType = null;
            LocalDateTime optionExpiry = null;

            if (product == Product.OPTION) {
                optionUnderlying = data.getString("underlyingInstrID");
                optionType = Constants.OPTION_TYPE_MAP.get(data.getString("optionsType"));
                optionStrike = Optional.ofNullable(data.getDouble("strikePrice")).orElse(0.0);
                optionExpiry = expireDate;
            }

            // 创建合约对象
            this.symbol = data.getString("instrumentID");
            this.exchange = EXCHANGE_TYPE_MAP.get(data.getString("exchangeID"));
            this.name = data.getString("instrumentName");
            this.product = PRODUCT_CLASS_TYPE_MAP.get(data.getString("productClass"));
            this.size = data.getInteger("volumeMultiple");
            this.priceTick = data.getDouble("priceTick");
            this.longMarginRatio = data.getDouble("longMarginRatio");
            this.shortMarginRatio = data.getDouble("shortMarginRatio");
            this.endDeliveryDate = endDeliveryDate;
            this.startDeliveryDate = startDeliveryDate;
            this.openDate = openDate;
            this.isTrading = isTrading;
            this.createDate = createDate;
            this.expireDate = expireDate;
            this.optionStrike = optionStrike;
            this.optionUnderlying = optionUnderlying;
            this.optionType = optionType;
            this.optionExpiry = optionExpiry;
        }catch (Exception e){
            log.error("event={} model=Contract", LogEvents.MODEL_PARSE_FAILED, e);
        }

    }

}
