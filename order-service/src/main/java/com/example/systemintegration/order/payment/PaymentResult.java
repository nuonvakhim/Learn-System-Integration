package com.example.systemintegration.order.payment;

/**
 * The two <b>business</b> outcomes of a charge. Technical failures (timeouts, 5xx, circuit open) are not results:
 * they are exceptions ({@link PaymentGatewayUnavailableException}), because the outcome is unknown and the caller
 * must try again later.
 */
public sealed interface PaymentResult {

    record Approved(String chargeId) implements PaymentResult {
    }

    record Declined(String reason) implements PaymentResult {
    }
}
