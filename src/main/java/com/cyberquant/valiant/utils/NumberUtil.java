package com.cyberquant.valiant.utils;

import java.math.BigDecimal;
import java.math.RoundingMode;

public class NumberUtil {


    public static double round(double value) {
        BigDecimal bd = new BigDecimal(value);
        bd = bd.setScale(2, RoundingMode.HALF_UP);
        return bd.doubleValue();
    }
}
