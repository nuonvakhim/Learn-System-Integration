package com.example.systemintegration.order.payment;

/**
 * The gateway could not be reached in time, even after retries, or the circuit breaker is open.
 * <b>The outcome is unknown</b>: a charge may or may not have happened. Try again later with the same idempotency
 * key; never treat this as "declined".
 */
public class PaymentGatewayUnavailableException extends RuntimeException {

    public PaymentGatewayUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
