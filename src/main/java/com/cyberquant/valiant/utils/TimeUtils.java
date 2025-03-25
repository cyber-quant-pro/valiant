package com.cyberquant.valiant.utils;

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.Date;

@Slf4j
public class TimeUtils {


    public static Date of(LocalDateTime time){
        // 指定时区（通常使用系统默认时区）
        ZoneId zoneId = ZoneId.systemDefault();

        // 转换为 ZonedDateTime
        ZonedDateTime zonedDateTime = time.atZone(zoneId);

        // 转换为 Date

        return Date.from(zonedDateTime.toInstant());
    }

    //示例：20250316
    public static LocalDateTime parseDate(String yyyyMMdd) {
        if(StringUtils.isBlank(yyyyMMdd)) {
            return null;
        }
        return LocalDate.parse(yyyyMMdd, DateTimeFormatter.BASIC_ISO_DATE).atStartOfDay();
    }

    public static String formatDate(LocalDateTime date) {
        if(date == null) {
            return null;
        }
        return date.format(DateTimeFormatter.BASIC_ISO_DATE);
    }

    public static String formatDateTime(LocalDateTime dateTime) {
        if(dateTime == null) {
            return null;
        }
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyyMMdd HH:mm:ss");
        return dateTime.format(formatter);
    }

    public static LocalDateTime parseDateEvenNull(String yyyyMMdd) {
        try {
            return parseDate(yyyyMMdd);
        } catch (Exception e) {
            log.error("parseDateEvenNull error,param:{},error:{}", yyyyMMdd, e.getMessage());
            return null;
        }
    }

    //示例：20250316 12:33:55
    public static LocalDateTime parseDateTime(String dateTimeStr) {
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyyMMdd HH:mm:ss");
        return LocalDateTime.parse(dateTimeStr, formatter);
    }


    public static LocalDateTime parseDateTimeEvenNull(String dateTimeStr) {
        try{
            return parseDateTime(dateTimeStr);
        }catch(Exception e){
            log.error("parseDateTimeEvenNull error,param:{},error:{}", dateTimeStr, e.getMessage());
            return null;
        }
    }


    private static LocalDateTime TRADING_DAY = null;
    public static LocalDateTime getTradingDay(){
        return TRADING_DAY;
    }

    public static void setTradingDay(LocalDateTime tradingDay){
        TRADING_DAY = tradingDay;
    }
}
