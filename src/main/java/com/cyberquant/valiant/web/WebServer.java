package com.cyberquant.valiant.web;

import com.cyberquant.valiant.App;
import com.cyberquant.valiant.LifeCycle;

import java.util.concurrent.CompletableFuture;

/**
 * 兼容旧调用方的交易 Web Server 包装。
 *
 * @deprecated 使用 {@link TradingWebApi} 和 {@link WebApiServer}。
 */
@Deprecated
public final class WebServer implements LifeCycle {

    private final WebApiServer delegate;

    public WebServer(App app) {
        this(app, WebApiServerConfig.trading());
    }

    WebServer(App app, WebApiServerConfig config) {
        TradingWebApi tradingWebApi = new TradingWebApi(app, app.config().getString("webAuthToken"));
        this.delegate = new WebApiServer(tradingWebApi, config);
    }

    @Override
    public void init() {
        delegate.init();
    }

    @Override
    public void destroy() {
        delegate.destroy();
    }

    public CompletableFuture<Void> shutdownCompletion() {
        return delegate.shutdownCompletion();
    }

    public int port() {
        return delegate.port();
    }

    public boolean isRunning() {
        return delegate.isRunning();
    }
}
