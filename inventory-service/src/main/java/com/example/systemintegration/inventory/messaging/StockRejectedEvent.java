package com.example.systemintegration.inventory.messaging;

import java.time.Instant;
import java.util.UUID;

/** Published on "inventory.events" / "stock.rejected". reason: OUT_OF_STOCK or UNKNOWN_PRODUCT. */
public record StockRejectedEvent(
        String eventId,
        Long orderId,
        String product,
        int quantity,
        String reason,
        Instant occurredAt
) {
    static StockRejectedEvent of(Long orderId, String product, int quantity, String reason) {
        return new StockRejectedEvent(UUID.randomUUID().toString(), orderId, product, quantity, reason, Instant.now());
    }
}
