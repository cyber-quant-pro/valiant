package com.cyberquant.valiant.logging;

/**
 * Valiant 稳定日志事件名称。
 */
public final class LogEvents {

    public static final String APP_STARTING = "app.starting";
    public static final String APP_READY = "app.ready";
    public static final String APP_STOPPING = "app.stopping";
    public static final String APP_STOPPED = "app.stopped";
    public static final String APP_FAILED = "app.failed";
    public static final String CONFIG_SAVED = "config.saved";
    public static final String CONFIG_ROLLED_BACK = "config.rolled-back";
    public static final String CTP_AUTH_REQUESTED = "ctp.auth.requested";
    public static final String CTP_LOGIN_REQUESTED = "ctp.login.requested";
    public static final String CTP_LOGIN_SUCCEEDED = "ctp.login.succeeded";
    public static final String CTP_CALLBACK = "ctp.callback";
    public static final String CTP_CALLBACK_ERROR = "ctp.callback.error";
    public static final String CTP_RESPONSE_ERROR = "ctp.response.error";
    public static final String CTP_RESPONSE_ORPHAN = "ctp.response.orphan";
    public static final String ORDER_SUBMIT_ACCEPTED = "order.submit.accepted";
    public static final String ORDER_CANCEL_ACCEPTED = "order.cancel.accepted";
    public static final String HTTP_REQUEST_COMPLETED = "http.request.completed";
    public static final String HTTP_REQUEST_FAILED = "http.request.failed";
    public static final String LOG_STREAM_CLOSED = "log.stream.closed";
    public static final String MODEL_PARSE_FAILED = "model.parse.failed";
    public static final String STRATEGY_CALLBACK_FAILED = "strategy.callback.failed";
    public static final String STRATEGY_ACCOUNT_SNAPSHOT_RECEIVED = "strategy.account.snapshot.received";
    public static final String BACKTEST_POSITION_CLOSE_FAILED = "backtest.position-close.failed";
    public static final String MARKET_DATA_OUTLIER = "market-data.outlier";
    public static final String LEGACY_LOG_CONTEXT = "legacy.log-context";

    private LogEvents() {
    }
}
