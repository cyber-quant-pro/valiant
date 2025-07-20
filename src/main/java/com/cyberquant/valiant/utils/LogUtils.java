package com.cyberquant.valiant.utils;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.type.Bar;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class LogUtils {

//    public static String DEBUG = "DEBUG";
//    public static String ERROR = "ERROR";
//    public static String INFO = "INFO";
//    public static String WARN = "WARN";

    private static final LogContext logContext = new LogContext();

    public static LogContext context(){
        return logContext;
    }

    public static LogContext start(Bar bar){
        logContext.with("bar", bar);
        return logContext;
    }

//    public static void level(String level){
//        logContext.with("level", level);
//    }

    public static void end() {
//        String level = Optional.ofNullable(logContext.getString("level")).orElse("INFO");
//        if (level.equals("INFO")) {
//            log.info(logContext.get().toString());
//        } else if (level.equals("WARN")) {
//            log.warn(logContext.get().toString());
//        } else if (level.equals("ERROR")) {
//            log.error(logContext.get().toString());
//        } else if (level.equals("DEBUG")) {
//            log.debug(logContext.get().toString());
//        }

        JSONObject jsonObject = logContext.get();
        if (jsonObject != null) {
            log.info(jsonObject.toString());
        }
        logContext.clear();
    }

}
