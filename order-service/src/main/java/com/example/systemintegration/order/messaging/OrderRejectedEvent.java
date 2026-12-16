package com.example.systemintegration.order.messaging;

import com.example.systemintegration.order.Order;

import java.time.Instant;
import java.util.UUID;

/**
 * Step 6: published when an order can't be completed: no stock (OUT_OF_STOCK) or the payment was declined
 * ("PAYMENT_DECLINED: ..."). It is the business <i>outcome</i>; notification-service tells the customer.
 *
 * <p>Not the same as {@link OrderCancelledEvent}, which asks inventory to release reserved stock. A declined
 * payment publishes both: order.cancelled (undo the reservation) and order.rejected (tell the customer).
 */
public record OrderRejectedEvent(
        String eventId,
        Long orderId,
        String customerName,
        String product,
        int quantity,
        String reason,
        Instant occurredAt
) {
    public static OrderRejectedEvent from(Order order) {
        return new OrderRejectedEvent(UUID.randomUUID().toString(), order.getId(), order.getCustomerName(),
                order.getProduct(), order.getQuantity(), order.getRejectionReason(), Instant.now());
    }
}
