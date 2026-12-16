package com.example.systemintegration.order.payment;

import java.math.BigDecimal;

/** Body of {@code POST /v1/charges}: the gateway's contract, not ours. Keep it as small as the gateway allows. */
public record ChargeRequest(
        String reference,     // our id for the payment, shown in the gateway's reports, e.g. "order-42"
        BigDecimal amount,
        String currency,
        String customerName
) {
}
