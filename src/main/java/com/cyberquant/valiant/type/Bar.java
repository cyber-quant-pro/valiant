package com.cyberquant.valiant.type;


import lombok.Data;

import java.time.LocalDateTime;

@Data
public class Bar {

    private String symbol;

    private Exchange exchange;

    private LocalDateTime time;

    private double open;

    private double high;

    private double low;

    private double close;

    private long volume;

    private long openInterest;

    private Interval interval;

    private String tradingDay;






}
