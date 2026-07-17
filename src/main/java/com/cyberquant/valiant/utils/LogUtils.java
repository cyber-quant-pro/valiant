package com.cyberquant.valiant.utils;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.logging.LogEvents;
import com.cyberquant.valiant.type.Bar;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Deprecated(forRemoval = true)
public class LogUtils {

    private static final LogContext logContext = new LogContext();

    public static LogContext context() {
        return logContext;
    }

    public static LogContext start(Bar bar) {
        logContext.with("symbol", bar.getSymbol());
        logContext.with("barType", bar.getType());
        logContext.with("time", bar.getTime());
        return logContext;
    }

    public static void end() {
        JSONObject jsonObject = logContext.get();
        if (jsonObject != null) {
            log.info("event={} completedFields={}", LogEvents.LEGACY_LOG_CONTEXT, jsonObject.keySet());
        }
        logContext.clear();
    }

}
