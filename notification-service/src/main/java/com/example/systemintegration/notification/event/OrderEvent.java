package com.example.systemintegration.notification.event;

import java.math.BigDecimal;

/**
 * Notification-service's own copy of order-service's events, holding only the fields it needs (tolerant reader:
 * unknown fields are ignored). No code is shared between the services, only the JSON contract.
 *
 * <p>A sealed interface: the compiler knows all event types, so a {@code switch} over them needs no default branch.
 */
public sealed interface OrderEvent {

    String eventId();

    Long orderId();

    String customerName();

    /** Message Filter rule: does the customer need to hear about this event? */
    boolean customerFacing();

    /**
     * Step 10: reads both versions of order.confirmed (contract: order-events.asyncapi.json). v2 sends
     * {@code total} (amount + currency); v1 only sent {@code totalPrice}, always in US dollars. v1 messages can
     * still arrive after order-service moved to v2: from a queue, the dead-letter queue (replay) or the outbox. So
     * this consumer reads {@code total} when it is there and falls back to {@code totalPrice} otherwise. It never
     * looks at {@code eventVersion}: checking the fields it needs is more robust than trusting a number.
     */
    record Confirmed(String eventId, Long orderId, String customerName, String product, int quantity,
                     BigDecimal totalPrice, Money total, String paymentId) implements OrderEvent {

        /** The currency v1 left implicit. */
        static final String V1_CURRENCY = "USD";

        /** What the customer paid: {@code total} (v2), or {@code totalPrice} in US dollars (v1). */
        public Money amountPaid() {
            if (total != null) {
                return total;
            }
            if (totalPrice == null) {
                throw new IllegalArgumentException("order.confirmed " + eventId + " has neither total nor totalPrice");
            }
            return new Money(totalPrice, V1_CURRENCY);
        }

        @Override
        public boolean customerFacing() {
            return true;
        }
    }

    /** An amount with its ISO-4217 currency code (order.confirmed v2). */
    record Money(BigDecimal amount, String currency) {
    }

    record Rejected(String eventId, Long orderId, String customerName, String product, int quantity,
                    String reason) implements OrderEvent {
        @Override
        public boolean customerFacing() {
            return true;
        }
    }

    record Cancelled(String eventId, Long orderId, String customerName, String reason) implements OrderEvent {

        public static final String CUSTOMER_REQUEST = "CUSTOMER_REQUEST";

        /**
         * Only a cancellation the customer asked for. A PAYMENT_DECLINED cancellation is order-service asking
         * inventory to release stock; the customer hears about it through order.rejected instead, and must not
         * get two emails for one problem. {@code customerName} is null in events published before Step 6.
         */
        @Override
        public boolean customerFacing() {
            return CUSTOMER_REQUEST.equals(reason) && customerName != null;
        }
    }
}
