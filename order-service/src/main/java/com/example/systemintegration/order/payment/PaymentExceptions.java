package com.example.systemintegration.order.payment;

/**
 * Step 5: how a call to the gateway can fail, sorted by <b>what the caller should do</b>. That decision, not the HTTP
 * status, is what matters:
 *
 * <pre>
 *   HTTP 201                           → ChargeResponse                       → Approved
 *   HTTP 402                           → PaymentDeclinedException            → Declined (business answer; never retry)
 *   HTTP 408/429/5xx, timeout, refused → TransientGatewayException            → retry (same idempotency key)
 *   other 4xx                          → PaymentRequestRejectedException      → our request is wrong; retrying won't help
 *   retries used up / circuit open     → PaymentGatewayUnavailableException   → try again much later (message redelivery)
 * </pre>
 */
public final class PaymentExceptions {

    private PaymentExceptions() {
    }

    /** 402: the gateway answered "no". Internal: {@link PaymentGateway} turns it into {@link PaymentResult.Declined}. */
    static final class PaymentDeclinedException extends RuntimeException {
        private final String reason;

        PaymentDeclinedException(String reason) {
            super("Payment declined: " + reason);
            this.reason = reason;
        }

        String reason() {
            return reason;
        }
    }

    /** 408, 429 or 5xx: the gateway is overloaded or broken right now. Worth another try. */
    static final class TransientGatewayException extends RuntimeException {
        TransientGatewayException(int status, String body) {
            super("Payment gateway answered HTTP " + status + ": " + body);
        }
    }
}
