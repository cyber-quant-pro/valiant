package com.cyberquant.valiant.utils;

import com.alibaba.fastjson2.JSONObject;

/**
 * 旧版临时日志上下文；新代码使用 logging.LoggingContext。
 *
 * @deprecated 使用 {@link com.cyberquant.valiant.logging.LoggingContext}
 */
@Deprecated(forRemoval = true)
public class LogContext {
    private static final ThreadLocal<JSONObject> logContext = new ThreadLocal<>();

    public LogContext with(String key, Object value) {
        JSONObject log = logContext.get();
        if (log == null) {
            log = new JSONObject();
            logContext.set(log);
        }
        log.put(key, value);
        return this;
    }

    public JSONObject get() {
        return logContext.get();
    }

    public String getString(String key) {
        JSONObject log = logContext.get();
        if (log == null) {
            return null;
        }
        return log.getString(key);
    }

    public void clear() {
        logContext.remove();
    }

}
