package com.cyberquant.valiant.utils;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.management.ConfigValidationResult.ConfigValidationError;
import com.cyberquant.valiant.type.Direction;
import com.cyberquant.valiant.type.Offset;
import com.cyberquant.valiant.type.Trade;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.apache.commons.lang3.StringUtils;

import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Delivers operational notifications without ever performing HTTP I/O on a CTP, strategy, or scheduler thread.
 */
@Slf4j
public final class WebhookNotifier implements AutoCloseable {

    private static final MediaType JSON_MEDIA_TYPE = MediaType.get("application/json; charset=utf-8");
    private static final int DEFAULT_TIMEOUT_SECONDS = 5;
    private static final int DEFAULT_MAX_ATTEMPTS = 3;
    private static final long DEFAULT_INITIAL_DELAY_MILLIS = 500;
    private static final long DEFAULT_MAX_DELAY_MILLIS = 5_000;
    private static final int DEFAULT_QUEUE_CAPACITY = 500;
    private static final long SHUTDOWN_TIMEOUT_SECONDS = 5;

    private final String applicationName;
    private final Configuration configuration;
    private final OkHttpClient client;
    private final ThreadPoolExecutor executor;
    private final AtomicBoolean closed = new AtomicBoolean();

    public static WebhookNotifier fromConfig(String applicationName, JSONObject appConfig) {
        return new WebhookNotifier(applicationName, parseConfiguration(appConfig), null);
    }

    WebhookNotifier(String applicationName, Configuration configuration, OkHttpClient client) {
        this.applicationName = StringUtils.defaultIfBlank(applicationName, "valiant");
        this.configuration = configuration;
        this.client = client == null ? new OkHttpClient.Builder()
            .callTimeout(configuration.timeoutSeconds(), TimeUnit.SECONDS)
            .build() : client;
        this.executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(configuration.queueCapacity()),
            new ThreadFactoryBuilder().setNameFormat("webhook-notifier-%d").setDaemon(true)
                .setUncaughtExceptionHandler((thread, throwable) ->
                    log.error("webhook notifier worker terminated unexpectedly", throwable)).build(),
            new ThreadPoolExecutor.AbortPolicy());
    }

    public boolean orderRejected(String localSymbol, Offset offset, Direction direction, int volume, String reason) {
        return notify("order_rejected", "报单被拒绝", "warning", "合约：" + localSymbol + "；方向：" + direction
            + "；开平：" + offset + "；数量：" + volume + "；原因：" + reason);
    }

    public boolean orderTimeout(String localSymbol, Offset offset, Direction direction, int volume, String reason) {
        return notify("order_timeout", "订单超时", "warning", "合约：" + localSymbol + "；方向：" + direction
            + "；开平：" + offset + "；数量：" + volume + "；原因：" + reason);
    }

    public boolean trade(Trade trade) {
        String localSymbol = trade.getSymbol() + (trade.getExchange() == null ? "" : "." + trade.getExchange());
        return notify("trade", "成交回报", "info", "合约：" + localSymbol + "；方向：" + trade.getDirection()
            + "；开平：" + trade.getOffset() + "；数量：" + trade.getVolume() + "；价格：" + trade.getPrice());
    }

    public boolean runtimeError(String component, String reason) {
        return notify("runtime_error", "策略运行异常", "warning", "组件：" + component + "；原因：" + reason);
    }

    public boolean tradingDisconnected(String reason) {
        return notify("trading_disconnected", "交易前置断开", "warning", "前置：CTP TD；原因：" + reason + "；将按重连策略恢复");
    }

    public boolean lifecycleReady(String reason) {
        return notify("lifecycle_ready", "应用初始化完成", "info", "生命周期：Active；原因：" + reason);
    }

    /** Enqueues a notification and returns immediately. No caller thread performs network I/O. */
    public boolean notify(String eventType, String title, String severity, String content) {
        if (closed.get() || !configuration.accepts(eventType)) {
            return false;
        }
        WebhookEvent event = new WebhookEvent(eventType, title, severity, content, Instant.now());
        try {
            executor.execute(() -> deliverWithRetry(event));
            return true;
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            log.error("webhook notification rejected, eventType={}, queueDepth={}, closed={}",
                eventType, executor.getQueue().size(), closed.get());
            return false;
        }
    }

    public int queueDepth() {
        return executor.getQueue().size();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                int dropped = executor.shutdownNow().size();
                log.error("webhook notifier stopped with droppedNotifications={}", dropped);
            }
        } catch (InterruptedException interrupted) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private void deliverWithRetry(WebhookEvent event) {
        long delayMillis = configuration.initialDelayMillis();
        for (int attempt = 1; attempt <= configuration.maxAttempts(); attempt++) {
            DeliveryResult result = deliver(event);
            if (result.success()) {
                log.info("webhook notification delivered, eventType={}, attempt={}", event.eventType(), attempt);
                return;
            }
            if (!result.retryable() || attempt == configuration.maxAttempts()) {
                log.error("webhook notification failed, eventType={}, attempt={}, reason={}", event.eventType(),
                    attempt, result.reason());
                return;
            }
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                log.error("webhook notification interrupted, eventType={}", event.eventType());
                return;
            }
            delayMillis = Math.min(configuration.maxDelayMillis(), delayMillis * 2);
        }
    }

    private DeliveryResult deliver(WebhookEvent event) {
        try {
            Request request = new Request.Builder().url(configuration.url())
                .post(RequestBody.create(render(event).toJSONString(), JSON_MEDIA_TYPE)).build();
            try (Response response = client.newCall(request).execute()) {
                String body = response.body() == null ? "" : response.body().string();
                if (!response.isSuccessful()) {
                    return new DeliveryResult(false, response.code() == 429 || response.code() >= 500,
                        "HTTP " + response.code());
                }
                if (configuration.provider() == Provider.WECOM && !wecomAccepted(body)) {
                    return new DeliveryResult(false, false, "enterprise WeChat rejected the message");
                }
                return DeliveryResult.SUCCESS;
            }
        } catch (Exception error) {
            return new DeliveryResult(false, true, error.getClass().getSimpleName());
        }
    }

    private JSONObject render(WebhookEvent event) {
        return configuration.provider() == Provider.WECOM ? renderWecom(event) : renderFeishu(event);
    }

    private JSONObject renderWecom(WebhookEvent event) {
        JSONObject payload = new JSONObject();
        payload.put("msgtype", "markdown");
        JSONObject markdown = new JSONObject();
        markdown.put("content", "<font color=\"" + colorOf(event.severity()) + "\">【VALIANT】"
            + safe(event.title()) + "</font>\n>事件：<font color=\"comment\">" + safe(event.eventType())
            + "</font>\n>策略：" + safe(applicationName) + "\n>时间：" + event.occurredAt()
            + "\n>" + safe(event.content()));
        payload.put("markdown", markdown);
        return payload;
    }

    private JSONObject renderFeishu(WebhookEvent event) {
        JSONObject payload = new JSONObject();
        payload.put("msg_type", "post");
        JSONObject post = new JSONObject();
        JSONObject zhCn = new JSONObject();
        zhCn.put("title", safe(event.title()));
        JSONArray line = new JSONArray();
        JSONObject text = new JSONObject();
        text.put("tag", "text");
        text.put("text", "事件：" + safe(event.eventType()) + "\n" + safe(event.content()));
        line.add(text);
        zhCn.put("content", new JSONArray(List.of(line)));
        post.put("zh_cn", zhCn);
        payload.put("content", new JSONObject().fluentPut("post", post));
        return payload;
    }

    private static boolean wecomAccepted(String body) {
        try {
            return JSON.parseObject(body).getIntValue("errcode") == 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String colorOf(String severity) {
        return "error".equalsIgnoreCase(severity) || "warning".equalsIgnoreCase(severity) ? "warning" : "info";
    }

    private static String safe(String value) {
        return StringUtils.abbreviate(StringUtils.defaultString(value).replace("\r", " ").replace("\n", " "), 1_000);
    }

    public static List<ConfigValidationError> validateConfiguration(JSONObject appConfig) {
        Object raw = appConfig == null ? null : appConfig.get("webhook");
        if (raw == null || (raw instanceof String value && StringUtils.isBlank(value))) {
            return List.of();
        }
        if (raw instanceof String value) {
            return validHttpsUrl(value) ? List.of() : List.of(new ConfigValidationError("$.webhook",
                "WEBHOOK_URL_INVALID", "webhook must be an HTTPS URL"));
        }
        if (!(raw instanceof JSONObject config)) {
            return List.of(new ConfigValidationError("$.webhook", "WEBHOOK_CONFIG_INVALID",
                "webhook must be a URL string or an object"));
        }
        if (!config.getBooleanValue("enabled")) {
            return List.of();
        }
        String url = config.getString("url");
        String provider = config.getString("provider");
        if (!validHttpsUrl(url)) {
            return List.of(new ConfigValidationError("$.webhook.url", "WEBHOOK_URL_INVALID",
                "webhook.url must be an HTTPS URL when webhook is enabled"));
        }
        if (Provider.parse(provider, url) == null) {
            return List.of(new ConfigValidationError("$.webhook.provider", "WEBHOOK_PROVIDER_INVALID",
                "webhook.provider must be wecom or feishu"));
        }
        return List.of();
    }

    private static Configuration parseConfiguration(JSONObject appConfig) {
        Object raw = appConfig == null ? null : appConfig.get("webhook");
        if (raw instanceof String url && StringUtils.isNotBlank(url)) {
            Provider provider = Provider.parse(null, url);
            return provider == null ? Configuration.disabled() : Configuration.defaults(provider, url);
        }
        if (!(raw instanceof JSONObject config) || !config.getBooleanValue("enabled")) {
            return Configuration.disabled();
        }
        String url = config.getString("url");
        Provider provider = Provider.parse(config.getString("provider"), url);
        if (provider == null || !validHttpsUrl(url)) {
            return Configuration.disabled();
        }
        JSONObject retry = config.getJSONObject("retry");
        return new Configuration(true, provider, url, configuredEvents(config.getJSONArray("events")),
            bounded(config.getIntValue("timeoutSeconds"), DEFAULT_TIMEOUT_SECONDS, 1, 30),
            bounded(retry == null ? 0 : retry.getIntValue("maxAttempts"), DEFAULT_MAX_ATTEMPTS, 1, 5),
            boundedLong(retry == null ? 0 : retry.getLongValue("initialDelayMillis"), DEFAULT_INITIAL_DELAY_MILLIS, 1, 10_000),
            boundedLong(retry == null ? 0 : retry.getLongValue("maxDelayMillis"), DEFAULT_MAX_DELAY_MILLIS, 1, 30_000),
            bounded(config.getIntValue("queueCapacity"), DEFAULT_QUEUE_CAPACITY, 1, 10_000));
    }

    private static Set<String> configuredEvents(JSONArray events) {
        if (events == null || events.isEmpty()) {
            return Set.of("all");
        }
        Set<String> result = new LinkedHashSet<>();
        events.forEach(value -> result.add(String.valueOf(value).toLowerCase(Locale.ROOT)));
        return Set.copyOf(result);
    }

    private static boolean validHttpsUrl(String value) {
        try {
            URI uri = URI.create(value);
            return "https".equalsIgnoreCase(uri.getScheme()) && StringUtils.isNotBlank(uri.getHost());
        } catch (Exception invalid) {
            return false;
        }
    }

    private static int bounded(int value, int fallback, int min, int max) {
        return value == 0 ? fallback : Math.max(min, Math.min(max, value));
    }

    private static long boundedLong(long value, long fallback, long min, long max) {
        return value == 0 ? fallback : Math.max(min, Math.min(max, value));
    }

    enum Provider {
        WECOM, FEISHU;

        static Provider parse(String configured, String url) {
            if (StringUtils.isBlank(configured)) {
                return url != null && url.contains("qyapi.weixin.qq.com/cgi-bin/webhook") ? WECOM : FEISHU;
            }
            try {
                return valueOf(configured.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException invalid) {
                return null;
            }
        }
    }

    record Configuration(boolean enabled, Provider provider, String url, Set<String> events, int timeoutSeconds,
                         int maxAttempts, long initialDelayMillis, long maxDelayMillis, int queueCapacity) {
        static Configuration disabled() {
            return new Configuration(false, Provider.WECOM, "https://localhost", Set.of(), DEFAULT_TIMEOUT_SECONDS,
                DEFAULT_MAX_ATTEMPTS, DEFAULT_INITIAL_DELAY_MILLIS, DEFAULT_MAX_DELAY_MILLIS, DEFAULT_QUEUE_CAPACITY);
        }

        static Configuration defaults(Provider provider, String url) {
            return new Configuration(true, provider, url, Set.of("all"), DEFAULT_TIMEOUT_SECONDS,
                DEFAULT_MAX_ATTEMPTS, DEFAULT_INITIAL_DELAY_MILLIS, DEFAULT_MAX_DELAY_MILLIS, DEFAULT_QUEUE_CAPACITY);
        }

        boolean accepts(String eventType) {
            return enabled && (events.contains("all") || events.contains(StringUtils.defaultString(eventType)
                .toLowerCase(Locale.ROOT)));
        }
    }

    private record WebhookEvent(String eventType, String title, String severity, String content, Instant occurredAt) {
    }

    private record DeliveryResult(boolean success, boolean retryable, String reason) {
        private static final DeliveryResult SUCCESS = new DeliveryResult(true, false, "ok");
    }
}
