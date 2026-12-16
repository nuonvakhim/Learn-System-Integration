package com.example.systemintegration.order.messaging;

import com.example.systemintegration.order.Order;

import java.time.Instant;
import java.util.UUID;

/**
 * Published when stock reserved for an order is no longer needed: the customer cancelled (CUSTOMER_REQUEST), or the
 * payment was declined (PAYMENT_DECLINED, Step 5). Inventory reacts by releasing the reserved stock.
 *
 * <p>{@code reason} was added in Step 5. Inventory's copy of this event doesn't have it and ignores it
 * (tolerant reader), so adding it didn't require changing or redeploying inventory.
 * {@code customerName} was added in Step 6 for notification-service, the same way.
 */
public record OrderCancelledEvent(
        String eventId,
        Long orderId,
        String customerName,
        String reason,
        Instant occurredAt
) {
    public static OrderCancelledEvent of(Order order, String reason) {
        return new OrderCancelledEvent(UUID.randomUUID().toString(), order.getId(), order.getCustomerName(), reason,
                Instant.now());
    }
}
