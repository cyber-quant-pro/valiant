package com.cyberquant.valiant.utils;

import org.apache.commons.lang3.StringUtils;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Date;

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

    //示例：20250316 12:33:55
    public static LocalDateTime parseDateTime(String dateTimeStr) {
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyyMMdd HH:mm:ss");

        return LocalDateTime.parse(dateTimeStr, formatter);
    }
}
