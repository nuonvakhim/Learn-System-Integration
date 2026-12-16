package com.example.systemintegration.order.api;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Step 5: look inside the circuit breaker while you experiment:
 * {@code curl localhost:8080/api/admin/payment-gateway}.
 * (Exercise: publish the same numbers as Micrometer metrics instead, so a dashboard can alert on them.)
 */
@RestController
@RequiredArgsConstructor
public class PaymentGatewayStatusController {

    private final CircuitBreaker paymentGatewayCircuitBreaker;

    @GetMapping("/api/admin/payment-gateway")
    public CircuitBreakerStatus status() {
        CircuitBreaker.Metrics metrics = paymentGatewayCircuitBreaker.getMetrics();
        return new CircuitBreakerStatus(
                paymentGatewayCircuitBreaker.getState().name(),
                metrics.getFailureRate(),
                metrics.getNumberOfBufferedCalls(),
                metrics.getNumberOfFailedCalls(),
                metrics.getNumberOfNotPermittedCalls());
    }

    /** failureRate is -1 until the minimum number of calls has been recorded. */
    public record CircuitBreakerStatus(String state, float failureRate, int recordedCalls, int failedCalls,
                                       long notPermittedCalls) {
    }
}
