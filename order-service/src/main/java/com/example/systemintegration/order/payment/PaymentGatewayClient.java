package com.example.systemintegration.order.payment;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;

/**
 * Step 5: the external payment gateway's HTTP API, as an OpenFeign <b>declarative client</b>. You write the
 * interface with Spring MVC annotations; Feign generates the HTTP call (URL, JSON body, headers, response mapping).
 *
 * <p>Do not call this directly. Use {@link PaymentGateway}, which adds the retry and circuit breaker. The client
 * itself (URL, timeouts, error mapping) is built in {@link PaymentGatewayConfiguration#paymentGatewayClient}.
 */
public interface PaymentGatewayClient {

    /**
     * Charges a customer. 201 = approved, 402 = declined (a business answer, not an error).
     *
     * @param idempotencyKey the same key for every attempt to make the same charge. If a response is lost
     *                       (timeout) and we retry, the gateway recognises the key and returns the first charge
     *                       instead of charging twice.
     */
    @PostMapping("/v1/charges")
    ChargeResponse charge(@RequestHeader("Idempotency-Key") String idempotencyKey, @RequestBody ChargeRequest request);
}
