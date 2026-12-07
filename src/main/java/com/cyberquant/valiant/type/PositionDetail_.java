package com.cyberquant.valiant.type;


import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * @deprecated 使用 {@link PositionDetail}。其 {@code volume} 表示当前剩余手数，
 *             相当于本类型的 {@code volume - closeVolume}，开仓价对应 {@code openPrice}。
 */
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
    private int volume;

    /**
     * 开仓价
     */
    private double price;

    /**
     * 已平掉的手数
     */
    private int closeVolume;

}
