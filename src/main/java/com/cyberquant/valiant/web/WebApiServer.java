package com.cyberquant.valiant.web;

import com.cyberquant.valiant.LifeCycle;
import com.cyberquant.valiant.logging.LoggingContext;
import com.sun.net.httpserver.HttpServer;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 拥有独立监听端口和有界线程池的 Web API Server。
 */
@Slf4j
public final class WebApiServer implements LifeCycle {

    private static final int MAX_REQUEST_READ_SECONDS = 5;
    private static final int SHUTDOWN_TIMEOUT_SECONDS = 5;

    private final WebApi api;
    private final WebApiServerConfig config;
    private final AtomicInteger threadCounter = new AtomicInteger();

    private HttpServer server;
    private ExecutorService executor;
    private volatile CompletableFuture<Void> shutdownCompletion = CompletableFuture.completedFuture(null);

    public WebApiServer(WebApi api, WebApiServerConfig config) {
        this.api = Objects.requireNonNull(api, "api");
        this.config = Objects.requireNonNull(config, "config");
    }

    @Override
    public synchronized void init() {
        if (server != null) {
            return;
        }
        System.setProperty("sun.net.httpserver.maxReqTime", Integer.toString(MAX_REQUEST_READ_SECONDS));
        HttpServer created = createServer();
        ExecutorService createdExecutor = createExecutor();
        try {
            api.registerRoutes((path, handler) -> created.createContext(path, handler));
            created.setExecutor(createdExecutor);
            created.start();
            server = created;
            executor = createdExecutor;
            shutdownCompletion = CompletableFuture.completedFuture(null);
            log.info("{} started on {}", config.threadNamePrefix(), created.getAddress());
        } catch (RuntimeException e) {
            created.stop(0);
            createdExecutor.shutdownNow();
            throw e;
        }
    }

    @Override
    public synchronized void destroy() {
        HttpServer currentServer = server;
        server = null;
        if (currentServer != null) {
            try {
                api.onServerStopping();
            } catch (RuntimeException e) {
                log.error("{} API cleanup failed: type={}", config.threadNamePrefix(),
                    e.getClass().getSimpleName(), e);
            }
            currentServer.stop(0);
        }

        ExecutorService currentExecutor = executor;
        executor = null;
        if (currentExecutor == null) {
            return;
        }
        currentExecutor.shutdown();
        try {
            if (!currentExecutor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                currentExecutor.shutdownNow();
                if (!currentExecutor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    shutdownCompletion = watchTermination(currentExecutor);
                    throw new IllegalStateException(config.threadNamePrefix() + " executor did not terminate");
                }
            }
            shutdownCompletion = CompletableFuture.completedFuture(null);
            log.info("{} stopped", config.threadNamePrefix());
        } catch (InterruptedException e) {
            currentExecutor.shutdownNow();
            Thread.currentThread().interrupt();
            shutdownCompletion = watchTermination(currentExecutor);
            throw new IllegalStateException("interrupted while stopping " + config.threadNamePrefix(), e);
        }
    }

    /**
     * 返回实际监听端口。
     *
     * @return 监听端口，未启动时为 -1
     */
    public synchronized int port() {
        return server == null ? -1 : server.getAddress().getPort();
    }

    /**
     * 返回 Server 是否已启动。
     *
     * @return 是否已启动
     */
    public synchronized boolean isRunning() {
        return server != null;
    }

    /**
     * 返回全部 handler 终止完成信号。
     *
     * @return 终止 Future
     */
    public CompletableFuture<Void> shutdownCompletion() {
        return shutdownCompletion;
    }

    private HttpServer createServer() {
        BindException lastBindException = null;
        for (int attempt = 0; attempt < config.portAttempts(); attempt++) {
            int port = config.firstPort() == 0 ? 0 : config.firstPort() + attempt;
            try {
                return HttpServer.create(new InetSocketAddress(config.bindAddress(), port), 0);
            } catch (BindException e) {
                lastBindException = e;
                log.warn("{} cannot bind port {}, trying next port", config.threadNamePrefix(), port);
            } catch (IOException e) {
                throw new IllegalStateException("failed to create " + config.threadNamePrefix(), e);
            }
        }
        throw new IllegalStateException("no available port for " + config.threadNamePrefix(), lastBindException);
    }

    private ExecutorService createExecutor() {
        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(LoggingContext.wrap(runnable),
                config.threadNamePrefix() + "-" + threadCounter.incrementAndGet());
            thread.setUncaughtExceptionHandler((current, throwable) ->
                log.error("Uncaught exception in {}", current.getName(), throwable));
            return thread;
        };
        return new ThreadPoolExecutor(config.workerCount(), config.workerCount(), 0L, TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(config.queueCapacity()), threadFactory, new ThreadPoolExecutor.AbortPolicy());
    }

    private CompletableFuture<Void> watchTermination(ExecutorService currentExecutor) {
        CompletableFuture<Void> completion = new CompletableFuture<>();
        Thread watcher = new Thread(LoggingContext.wrap(() -> {
            try {
                while (!currentExecutor.awaitTermination(1, TimeUnit.DAYS)) {
                    // Continue waiting until all old requests leave the executor.
                }
                completion.complete(null);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                completion.completeExceptionally(e);
            }
        }), config.threadNamePrefix() + "-termination-watcher");
        watcher.setDaemon(true);
        watcher.setUncaughtExceptionHandler((thread, throwable) -> completion.completeExceptionally(throwable));
        watcher.start();
        return completion;
    }
}
