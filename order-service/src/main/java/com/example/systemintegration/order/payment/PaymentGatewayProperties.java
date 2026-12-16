package com.example.systemintegration.order.payment;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Step 5: every number that decides how long we wait for the gateway, in one place. The defaults are in code;
 * any of them can be overridden with a property (e.g. {@code --payment-gateway.read-timeout=5s}).
 *
 * <p><b>Budget:</b> the worst case for one charge is about
 * {@code maxAttempts × (connectTimeout + readTimeout) + backoffs} = 3 × 3 s + ~0.6 s ≈ 10 s.
 * Whoever waits for us (here: a RabbitMQ listener thread) must be able to afford that. An HTTP caller usually can't,
 * which is one reason the charge runs from a message, not inside {@code POST /api/orders}.
 *
 * @param url              where the gateway is. Differs per environment: tests and local runs point it at a fake.
 * @param connectTimeout   how long to wait for the TCP connection. Short: if the host is down, the answer is fast.
 * @param readTimeout      how long to wait for the response once connected. The gateway's normal p99 plus a margin.
 * @param maxAttempts      total attempts per charge, the first one included. Bounded (KOSIGN CODE-002).
 * @param retryBackoff     wait before the 2nd attempt; doubles each time, with random jitter.
 * @param circuitOpenFor   how long the circuit breaker stays open (fails fast) before letting test calls through.
 */
@ConfigurationProperties("payment-gateway")
public record PaymentGatewayProperties(
        @DefaultValue("http://localhost:8089") String url,
        @DefaultValue("1s") Duration connectTimeout,
        @DefaultValue("2s") Duration readTimeout,
        @DefaultValue("3") int maxAttempts,
        @DefaultValue("200ms") Duration retryBackoff,
        @DefaultValue("10s") Duration circuitOpenFor
) {
}
