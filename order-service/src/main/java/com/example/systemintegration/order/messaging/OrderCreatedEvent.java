package com.example.systemintegration.order.messaging;

import com.example.systemintegration.order.Order;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * The message contract other systems depend on. Treat it like a public API:
 * add fields, don't rename or remove them.
 */
public record OrderCreatedEvent(
        String eventId,      // unique per event — consumers use it for de-duplication
        Long orderId,
        String customerName,
        String product,
        int quantity,
        BigDecimal totalPrice,
        Instant occurredAt
) {
    public static OrderCreatedEvent from(Order order) {
        return new OrderCreatedEvent(
                UUID.randomUUID().toString(),
                order.getId(),
                order.getCustomerName(),
                order.getProduct(),
                order.getQuantity(),
                order.getTotalPrice(),
                Instant.now());
    }
}
