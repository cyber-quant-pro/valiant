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
        if(StringUtils.isBlank(yyyyMMdd)) {
            return null;
        }
        try {
            return parseDate(yyyyMMdd);
        } catch (Exception e) {
            return null;
        }
    }

    //示例：20250316 12:33:55
    public static LocalDateTime parseDateTime(String dateTimeStr) {
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyyMMdd HH:mm:ss");
        return LocalDateTime.parse(dateTimeStr, formatter);
    }


    public static LocalDateTime parseDateTimeEvenNull(String dateTimeStr) {
        if(StringUtils.isBlank(dateTimeStr)) {
            return null;
        }
        try{
            return parseDateTime(dateTimeStr);
        }catch(Exception e){
            return null;
        }
    }

    private static boolean isInTradingTime(LocalTime time) {
        // 日盘时间段
        boolean morning1 = !time.isBefore(LocalTime.of(9, 0)) && time.isBefore(LocalTime.of(10, 15));
        boolean morning2 = !time.isBefore(LocalTime.of(10, 30)) && time.isBefore(LocalTime.of(11, 30));
        boolean afternoon = !time.isBefore(LocalTime.of(13, 30)) && time.isBefore(LocalTime.of(15, 0));

        // 夜盘时间段（示例：21:00–23:00 和 21:00–02:30）
        boolean night1 = !time.isBefore(LocalTime.of(21, 0)) && time.isBefore(LocalTime.of(23, 0));
        boolean night2 = time.isBefore(LocalTime.of(2, 30)); // 当天0点–2:30

        return morning1 || morning2 || afternoon || night1 || night2;
    }
}
