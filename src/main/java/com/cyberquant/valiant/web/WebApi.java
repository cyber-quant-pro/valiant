package com.cyberquant.valiant.web;

import com.sun.net.httpserver.HttpHandler;

/**
 * 可部署到独立 HTTP Server 的路由集合。
 */
@FunctionalInterface
public interface WebApi {

    /**
     * 注册当前 API 的全部路由。
     *
     * @param routes 路由注册器
     */
    void registerRoutes(RouteRegistry routes);

    /**
     * Server 停止接收请求前释放长连接等 API 资源。
     */
    default void onServerStopping() {
    }

    /**
     * HTTP 路由注册器。
     */
    @FunctionalInterface
    interface RouteRegistry {

        /**
         * 注册路径及 handler。
         *
         * @param path 绝对路径
         * @param handler HTTP handler
         */
        void add(String path, HttpHandler handler);
    }
}
