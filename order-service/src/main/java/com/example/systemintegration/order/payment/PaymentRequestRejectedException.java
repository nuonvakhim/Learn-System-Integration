package com.example.systemintegration.order.payment;

/**
 * The gateway refused our request (4xx other than 402), e.g. a missing field. That is a bug on our side or a contract
 * change on theirs: retrying the same request can't succeed. It needs a human (dead-letter queue).
 */
public class PaymentRequestRejectedException extends RuntimeException {

    public PaymentRequestRejectedException(int status, String body) {
        super("Payment gateway rejected the request with HTTP " + status + ": " + body);
    }
}
