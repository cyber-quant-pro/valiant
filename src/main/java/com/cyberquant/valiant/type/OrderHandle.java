package com.cyberquant.valiant.type;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Lightweight handle returned immediately after a local order submission.
 * Further lifecycle changes are delivered through {@code Strategy.onOrder/onTrade}.
 */
public record OrderHandle(String clientOrderId, CompletableFuture<Void> acknowledgement) {

    public OrderHandle {
        Objects.requireNonNull(clientOrderId, "clientOrderId");
        Objects.requireNonNull(acknowledgement, "acknowledgement");
    }
}
