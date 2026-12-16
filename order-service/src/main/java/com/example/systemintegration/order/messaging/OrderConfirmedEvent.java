package com.example.systemintegration.order.messaging;

import com.example.systemintegration.order.Order;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Step 6: published when an order is paid and final. Notification-service tells the customer.
 * Like every event, it carries what consumers need to act without calling us back (customer, product, total).
 *
 * <p><b>Step 10: version 2</b> (contract: {@code contracts/asyncapi/order-events.asyncapi.json}). v1 had only
 * {@code totalPrice}, with the currency implicit. v2 adds {@code total} (amount + currency) and
 * {@code eventVersion}. This is the <b>expand</b> half of expand/contract:
 * <ol>
 *   <li><b>Expand</b> (now): send both {@code totalPrice} and {@code total}. Consumers that only know v1 still find
 *       {@code totalPrice}; they ignore the new fields (tolerant reader).</li>
 *   <li><b>Migrate</b>: each consumer reads {@code total}, falling back to {@code totalPrice} for v1 messages that
 *       are still in a queue, a dead-letter queue or the outbox.</li>
 *   <li><b>Contract</b> (later, only when no consumer reads it): stop sending {@code totalPrice}. That is a breaking
 *       change for v1 readers, so it needs its own version and its own deployment.</li>
 * </ol>
 * No consumer had to deploy at the same time as this change: that is the whole point.
 */
public record OrderConfirmedEvent(
        String eventId,
        int eventVersion,
        Long orderId,
        String customerName,
        String product,
        int quantity,
        // deprecated since v2: read total(). Still sent, for v1 consumers (see the class comment)
        @Deprecated BigDecimal totalPrice,
        Money total,
        String paymentId,
        Instant occurredAt
) {
    public static final int VERSION = 2;

    /** All prices in this system are in US dollars; v1 left that implicit, v2 says it. */
    public static final String CURRENCY = "USD";

    /** An amount with its currency (ISO-4217 code). */
    public record Money(BigDecimal amount, String currency) {
    }

    public static OrderConfirmedEvent from(Order order) {
        return new OrderConfirmedEvent(UUID.randomUUID().toString(), VERSION, order.getId(), order.getCustomerName(),
                order.getProduct(), order.getQuantity(), order.getTotalPrice(),
                new Money(order.getTotalPrice(), CURRENCY), order.getPaymentId(), Instant.now());
    }
}
