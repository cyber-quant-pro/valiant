package com.cyberquant.valiant.web;

import java.net.InetAddress;

/**
 * 独立 Web API Server 配置。
 *
 * @param bindAddress 监听地址
 * @param firstPort 首个尝试端口，0 表示系统随机端口
 * @param portAttempts 连续端口尝试次数
 * @param workerCount 工作线程数
 * @param queueCapacity 工作队列容量
 * @param threadNamePrefix 线程名前缀
 */
public record WebApiServerConfig(InetAddress bindAddress, int firstPort, int portAttempts, int workerCount,
                                 int queueCapacity, String threadNamePrefix) {

    public WebApiServerConfig {
        if (bindAddress == null) {
            throw new IllegalArgumentException("bindAddress is required");
        }
        if (firstPort < 0 || firstPort > 65_535) {
            throw new IllegalArgumentException("port must be between 0 and 65535");
        }
        if (portAttempts < 1 || firstPort + portAttempts - 1 > 65_535) {
            throw new IllegalArgumentException("invalid port attempt range");
        }
        if (firstPort == 0 && portAttempts != 1) {
            throw new IllegalArgumentException("random port supports exactly one attempt");
        }
        if (workerCount < 1 || queueCapacity < 1) {
            throw new IllegalArgumentException("workerCount and queueCapacity must be positive");
        }
        if (threadNamePrefix == null || threadNamePrefix.isBlank()) {
            throw new IllegalArgumentException("threadNamePrefix is blank");
        }
    }

    /**
     * 当前交易 API 的兼容端口范围。
     *
     * @return 交易 Server 配置
     */
    public static WebApiServerConfig trading() {
        return new WebApiServerConfig(InetAddress.getLoopbackAddress(), 8_889, 10, 3, 100, "trading-web-api");
    }

    /** Creates the trading API on an explicitly configured loopback port. */
    public static WebApiServerConfig trading(int port) {
        return fixed(port, 3, 100, "trading-web-api");
    }

    /** Creates the trading API on an explicitly configured address and port. */
    public static WebApiServerConfig trading(int port, String bindAddress) {
        try {
            return new WebApiServerConfig(InetAddress.getByName(bindAddress), port, 1, 3, 100, "trading-web-api");
        } catch (java.net.UnknownHostException e) {
            throw new IllegalArgumentException("invalid trading Web API bind address: " + bindAddress, e);
        }
    }

    /**
     * 创建固定端口 Server 配置。
     *
     * @param port 端口，测试可传 0
     * @param workerCount 工作线程数
     * @param queueCapacity 队列容量
     * @param threadNamePrefix 线程名前缀
     * @return Server 配置
     */
    public static WebApiServerConfig fixed(int port, int workerCount, int queueCapacity, String threadNamePrefix) {
        return new WebApiServerConfig(InetAddress.getLoopbackAddress(), port, 1, workerCount, queueCapacity,
            threadNamePrefix);
    }
}
