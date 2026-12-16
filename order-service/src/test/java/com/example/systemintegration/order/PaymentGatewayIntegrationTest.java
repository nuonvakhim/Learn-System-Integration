package com.example.systemintegration.order;

import com.example.systemintegration.order.payment.ChargeRequest;
import com.example.systemintegration.order.payment.FakePaymentGateway;
import com.example.systemintegration.order.payment.PaymentGateway;
import com.example.systemintegration.order.payment.PaymentGatewayUnavailableException;
import com.example.systemintegration.order.payment.PaymentRequestRejectedException;
import com.example.systemintegration.order.payment.PaymentResult;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import feign.RetryableException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Step 5: the HTTP client to the payment gateway, against a real HTTP server (WireMock) that misbehaves on purpose.
 * Checks the numbers that protect us: timeouts, how many attempts, which errors are retried, and the circuit breaker.
 * (Same annotations as OrderSagaIntegrationTest, so both share one cached Spring context and one set of containers.)
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class PaymentGatewayIntegrationTest {

    @Autowired
    PaymentGateway paymentGateway;

    @Autowired
    FakePaymentGateway fake;

    @Autowired
    CircuitBreaker paymentGatewayCircuitBreaker;

    String reference;

    @BeforeEach
    void setUp() {
        fake.reset();
        paymentGatewayCircuitBreaker.reset();
        reference = "test-" + UUID.randomUUID();
    }

    @Test
    void approvedCharge_sendsTheIdempotencyKeyAndTheAmount() {
        PaymentResult result = charge("Dara");

        assertThat(result).isEqualTo(new PaymentResult.Approved("ch_" + reference));
        LoggedRequest request = fake.chargeAttempts(reference).getFirst();
        assertThat(request.getHeader("Idempotency-Key")).isEqualTo(reference);
        assertThat(request.getBodyAsString()).contains("\"amount\":25.50", "\"currency\":\"USD\"");
    }

    @Test
    void decline_isAnAnswer_notAFailure() {
        PaymentResult result = charge(FakePaymentGateway.DECLINED);

        assertThat(result).isEqualTo(new PaymentResult.Declined("INSUFFICIENT_FUNDS"));
        assertThat(fake.chargeAttempts(reference)).hasSize(1);                          // not retried
        assertThat(paymentGatewayCircuitBreaker.getMetrics().getNumberOfFailedCalls()).isZero(); // gateway is healthy
    }

    @Test
    void transientError_isRetriedWithTheSameIdempotencyKey() {
        PaymentResult result = charge(FakePaymentGateway.FLAKY); // 503, then 201

        assertThat(result).isInstanceOf(PaymentResult.Approved.class);
        List<LoggedRequest> attempts = fake.chargeAttempts(reference);
        assertThat(attempts).hasSize(2);
        assertThat(attempts).extracting(r -> r.getHeader("Idempotency-Key")).containsOnly(reference);
    }

    @Test
    void slowGateway_timesOut_andGivesUpAfterABoundedNumberOfAttempts() {
        long start = System.nanoTime();

        assertThatThrownBy(() -> charge(FakePaymentGateway.SLOW))
                .isInstanceOf(PaymentGatewayUnavailableException.class)
                .hasCauseInstanceOf(RetryableException.class); // Feign's wrapper for the read timeout

        Duration took = Duration.ofNanos(System.nanoTime() - start);
        assertThat(fake.chargeAttempts(reference)).hasSize(3);
        // 3 attempts × 2 s read timeout + backoff. Without a read timeout this call would wait 3 × 3 s for the
        // (eventually successful) slow answers; with Feign's 60 s default and a hung gateway, 3 minutes.
        assertThat(took).isBetween(Duration.ofSeconds(6), Duration.ofSeconds(9));
    }

    @Test
    void ourBadRequest_isNotRetried() {
        assertThatThrownBy(() -> charge(FakePaymentGateway.BAD_REQUEST))
                .isInstanceOf(PaymentRequestRejectedException.class)
                .hasMessageContaining("HTTP 400");

        assertThat(fake.chargeAttempts(reference)).hasSize(1);
    }

    @Test
    void circuitBreaker_opensWhenTheGatewayIsDown_failsFast_andClosesAgainAfterTrialCalls() {
        // Call 1: 3 failed attempts. Call 2: 2 more → 5 recorded, 100 % failures → OPEN; its 3rd attempt is refused.
        assertThatThrownBy(() -> charge(FakePaymentGateway.DOWN)).isInstanceOf(PaymentGatewayUnavailableException.class);
        assertThatThrownBy(() -> charge(FakePaymentGateway.DOWN)).isInstanceOf(PaymentGatewayUnavailableException.class);
        assertThat(paymentGatewayCircuitBreaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(fake.chargeAttempts(reference)).hasSize(5);

        // While OPEN: no HTTP call at all, and no waiting.
        long start = System.nanoTime();
        assertThatThrownBy(() -> charge("Dara"))
                .isInstanceOf(PaymentGatewayUnavailableException.class)
                .hasMessageContaining("circuit breaker is OPEN");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(200));
        assertThat(fake.chargeAttempts(reference)).hasSize(5);

        // In production the breaker moves to HALF_OPEN by itself after circuitOpenFor (10 s); the test skips the wait.
        paymentGatewayCircuitBreaker.transitionToHalfOpenState();
        assertThat(charge("Dara")).isInstanceOf(PaymentResult.Approved.class);
        assertThat(charge("Dara")).isInstanceOf(PaymentResult.Approved.class);
        assertThat(paymentGatewayCircuitBreaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    private PaymentResult charge(String customerName) {
        return paymentGateway.charge(reference, new ChargeRequest(reference, new BigDecimal("25.50"), "USD", customerName));
    }
}
