package com.example.systemintegration.inventory.messaging;

import java.time.Instant;
import java.util.UUID;

/** Published on "inventory.events" / "stock.reserved". Public contract: add fields, never rename or remove. */
public record StockReservedEvent(
        String eventId,
        Long orderId,
        String product,
        int quantity,
        Instant occurredAt
) {
    static StockReservedEvent of(Long orderId, String product, int quantity) {
        return new StockReservedEvent(UUID.randomUUID().toString(), orderId, product, quantity, Instant.now());
    }
}
