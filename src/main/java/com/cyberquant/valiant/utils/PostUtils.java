package com.cyberquant.valiant.utils;

import com.cyberquant.valiant.App;
import com.cyberquant.valiant.type.Direction;
import com.cyberquant.valiant.type.Offset;
import com.cyberquant.valiant.type.Trade;

import java.util.function.Consumer;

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
        send(notifier -> notifier.orderRejected(localSymbol, offset, direction, volume, reason));
    }

    public static void orderTimeout(String localSymbol, Offset offset, Direction direction, int volume, String reason) {
        send(notifier -> notifier.orderTimeout(localSymbol, offset, direction, volume, reason));
    }

    public static void trade(Trade trade) {
        send(notifier -> notifier.trade(trade));
    }

    public static void runtimeError(String component, String reason) {
        send(notifier -> notifier.runtimeError(component, reason));
    }

    public static void tradingDisconnected(String reason) {
        send(notifier -> notifier.tradingDisconnected(reason));
    }

    public static void lifecycleReady(String reason) {
        send(notifier -> notifier.lifecycleReady(reason));
    }

    public static void post(String title, String content) {
        send(notifier -> notifier.notify("custom", title, "info", content));
    }

    private static void send(Consumer<WebhookNotifier> notification) {
        App current = App.instance();
        if (current != null) {
            notification.accept(current.webhookNotifier());
        }
    }
}
