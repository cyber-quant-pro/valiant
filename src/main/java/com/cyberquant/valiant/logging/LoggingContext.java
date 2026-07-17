package com.cyberquant.valiant.logging;

import org.slf4j.MDC;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 为一次调用建立可自动恢复的结构化日志上下文。
 */
public final class LoggingContext {

    public static final String APP = "app";
    public static final String INSTANCE = "instance";
    public static final String REQUEST_ID = "requestId";
    public static final String TRADING_DAY = "tradingDay";
    public static final String CTP_REQUEST_ID = "ctpRequestId";
    public static final String ORDER_REF = "orderRef";

    private static final int BASE_CONTEXT_CAPACITY = 4;

    private static volatile Map<String, String> baseContext = Collections.emptyMap();

    private LoggingContext() {
    }

    /**
     * 初始化当前 JVM 的应用级日志字段。
     *
     * @param appName 应用名称
     * @param instanceId 实例标识
     */
    public static void initialize(String appName, String instanceId) {
        Map<String, String> context = new HashMap<>(BASE_CONTEXT_CAPACITY);
        context.put(APP, requireValue(APP, appName));
        context.put(INSTANCE, requireValue(INSTANCE, instanceId));
        baseContext = Map.copyOf(context);
        apply(baseContext);
    }

    /**
     * 更新应用级交易日，后续请求作用域会自动携带该字段。
     *
     * @param tradingDay 当前交易日
     */
    public static synchronized void updateTradingDay(String tradingDay) {
        if (tradingDay == null || tradingDay.isBlank()) {
            return;
        }
        Map<String, String> updated = new HashMap<>(baseContext);
        updated.put(TRADING_DAY, tradingDay);
        baseContext = Map.copyOf(updated);
        apply(baseContext);
    }

    /**
     * 将最新应用级字段安装到当前线程，供 JNI 等外部线程回调入口使用。
     */
    public static void activateBase() {
        apply(baseContext);
    }

    /**
     * 包装异步任务，使任务执行时继承提交线程和最新应用级日志字段。
     *
     * @param task 原始任务
     * @return 带 MDC 传播和自动清理的任务
     */
    public static Runnable wrap(Runnable task) {
        Objects.requireNonNull(task, "task");
        Map<String, String> submitted = MDC.getCopyOfContextMap();
        Map<String, String> inherited = submitted == null ? new HashMap<>() : new HashMap<>(submitted);
        inherited.remove(APP);
        inherited.remove(INSTANCE);
        inherited.remove(TRADING_DAY);
        Map<String, String> submittedFields = Map.copyOf(inherited);
        return () -> {
            try (Scope ignored = open(submittedFields)) {
                task.run();
            }
        };
    }

    /**
     * 打开包含一个附加字段的作用域。
     *
     * @param key 字段名
     * @param value 字段值
     * @return 关闭后恢复进入作用域前上下文的句柄
     */
    public static Scope open(String key, Object value) {
        return open(Map.of(key, Objects.toString(value, "-")));
    }

    /**
     * 打开包含多个附加字段的作用域。
     *
     * @param values 附加字段
     * @return 关闭后恢复进入作用域前上下文的句柄
     */
    public static Scope open(Map<String, ?> values) {
        Objects.requireNonNull(values, "values");
        Map<String, String> previous = MDC.getCopyOfContextMap();
        Map<String, String> merged = new HashMap<>(((baseContext.size() + values.size()) * 4 / 3) + 1);
        merged.putAll(baseContext);
        if (previous != null) {
            merged.putAll(previous);
        }
        values.forEach((key, value) -> merged.put(requireValue("key", key), Objects.toString(value, "-")));
        apply(merged);
        return new Scope(previous);
    }

    private static String requireValue(String field, String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value;
    }

    private static void apply(Map<String, String> context) {
        MDC.clear();
        if (!context.isEmpty()) {
            MDC.setContextMap(context);
        }
    }

    /**
     * 自动恢复 MDC 的作用域。
     */
    public static final class Scope implements AutoCloseable {

        private final Map<String, String> previous;
        private boolean closed;

        private Scope(Map<String, String> previous) {
            this.previous = previous == null ? null : Map.copyOf(previous);
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            MDC.clear();
            if (previous != null && !previous.isEmpty()) {
                MDC.setContextMap(previous);
            }
        }
    }
}
