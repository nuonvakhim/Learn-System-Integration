package com.example.systemintegration.order;

/**
 * The order's state in the "place order" saga (Step 4, payment added in Step 5).
 *
 * <pre>
 *   CREATED ──stock.reserved──▶ PAYMENT_PENDING ──charge approved──▶ CONFIRMED ──customer cancels──▶ CANCELLED
 *      │                               │                                         (+ order.cancelled → stock released)
 *      │                               └──charge declined──▶ REJECTED (+ order.cancelled → stock released)
 *      └──stock.rejected──▶ REJECTED
 * </pre>
 *
 * CREATED and PAYMENT_PENDING are <b>pending</b> states: the order is waiting for another system to answer.
 * If the payment gateway is down, the order stays PAYMENT_PENDING (outcome unknown) until a retry succeeds.
 */
public enum OrderStatus {
    CREATED,          // saved, OrderCreated event recorded, waiting for inventory
    PAYMENT_PENDING,  // stock reserved, charging the customer via the payment gateway
    CONFIRMED,        // stock reserved and payment approved
    REJECTED,         // no stock, or payment declined (see rejectionReason)
    CANCELLED;        // cancelled after confirmation; inventory releases the stock (compensating action)

    /**
     * Waiting for another system: the status will change within milliseconds or seconds, from another thread.
     * Step 9: such orders are not cached ({@link OrderQueries}), see the race explained there.
     */
    public boolean isPending() {
        return this == CREATED || this == PAYMENT_PENDING;
    }
}
