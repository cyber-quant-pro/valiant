package com.cyberquant.valiant.utils;

import com.cyberquant.valiant.App;
import com.cyberquant.valiant.type.Direction;
import com.cyberquant.valiant.type.Offset;
import com.cyberquant.valiant.type.Trade;

/**
 * Compatibility facade for operational notifications.
 *
 * <p>All methods only enqueue to {@link WebhookNotifier}; they never perform HTTP I/O in the caller's thread.
 */
public final class PostUtils {

    private PostUtils() {
    }

    /** Kept for existing strategies; it maps to the explicit rejected-order event. */
    public static void orderFail(String localSymbol, Offset offset, Direction direction, int volume, String reason) {
        orderRejected(localSymbol, offset, direction, volume, reason);
    }

    public static void orderRejected(String localSymbol, Offset offset, Direction direction, int volume, String reason) {
        notify("order_rejected", "报单被拒绝", "warning", "合约：" + localSymbol + "；方向：" + direction
            + "；开平：" + offset + "；数量：" + volume + "；原因：" + reason);
    }

    public static void orderTimeout(String localSymbol, Offset offset, Direction direction, int volume, String reason) {
        notify("order_timeout", "订单超时", "warning", "合约：" + localSymbol + "；方向：" + direction
            + "；开平：" + offset + "；数量：" + volume + "；原因：" + reason);
    }

    public static void trade(Trade trade) {
        String localSymbol = trade.getSymbol() + (trade.getExchange() == null ? "" : "." + trade.getExchange());
        notify("trade", "成交回报", "info", "合约：" + localSymbol + "；方向：" + trade.getDirection()
            + "；开平：" + trade.getOffset() + "；数量：" + trade.getVolume() + "；价格：" + trade.getPrice());
    }

    public static void runtimeError(String component, String reason) {
        notify("runtime_error", "策略运行异常", "warning", "组件：" + component + "；原因：" + reason);
    }

    public static void tradingDisconnected(String reason) {
        notify("trading_disconnected", "交易前置断开", "warning", "前置：CTP TD；原因：" + reason + "；将按重连策略恢复");
    }

    public static void lifecycleReady(String reason) {
        notify("lifecycle_ready", "策略已就绪", "info", "状态：Ready；原因：" + reason);
    }

    public static void post(String title, String content) {
        notify("custom", title, "info", content);
    }

    private static void notify(String eventType, String title, String severity, String content) {
        App current = App.instance();
        if (current != null) {
            current.webhookNotifier().notify(eventType, title, severity, content);
        }
    }
}
