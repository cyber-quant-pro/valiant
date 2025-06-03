package com.cyberquant.valiant.type;


import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@AllArgsConstructor
@NoArgsConstructor
@Deprecated
public class PositionDetail_ {

    private String symbol;

    private Exchange exchange;

    private PositionType positionType;

    /**
     * 开仓手数
     */
    private long volume;

    /**
     * 开仓价
     */
    private double price;

    /**
     * 已平掉的手数
     */
    private long closeVolume;

}
