package com.cyberquant.valiant.logging;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 安全关键操作的独立审计日志入口。
 */
public final class AuditLog {

    public static final String LOGGER_NAME = "VALIANT_AUDIT";

    private static final Logger LOGGER = LoggerFactory.getLogger(LOGGER_NAME);

    private AuditLog() {
    }

    /**
     * 记录不含敏感正文的审计事件。
     *
     * @param event 稳定事件名称
     * @param message 参数化消息
     * @param arguments 消息参数
     */
    public static void info(String event, String message, Object... arguments) {
        Object[] eventArguments = new Object[arguments.length + 1];
        eventArguments[0] = event;
        System.arraycopy(arguments, 0, eventArguments, 1, arguments.length);
        LOGGER.info("event={} " + message, eventArguments);
    }
}
