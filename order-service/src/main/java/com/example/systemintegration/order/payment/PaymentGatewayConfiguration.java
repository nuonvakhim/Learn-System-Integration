package com.example.systemintegration.order.payment;

import com.example.systemintegration.order.payment.PaymentExceptions.TransientGatewayException;
import feign.Request;
import feign.RetryableException;
import feign.Retryer;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.SlidingWindowType;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.openfeign.FeignClientBuilder;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/**
 * Step 5: everything that protects order-service from the payment gateway, in code: the Feign client with its
 * timeouts, the retry and the circuit breaker (plain Resilience4j: no annotations, no properties files).
 *
 * <p>Only <b>technical</b> failures (timeouts, refused connections, 408/429/5xx) are retried and counted as failures
 * by the circuit breaker. A decline (402) or a bad request (4xx) is a valid answer from a healthy gateway: retrying it
 * can't change it, and the circuit breaker counts it as a successful call.
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PaymentGatewayProperties.class)
class PaymentGatewayConfiguration {

    static final String NAME = "payment-gateway";

    /**
     * The Feign client for {@link PaymentGatewayClient}.
     *
     * <p>Built in code rather than with the more common {@code @FeignClient(url = "${payment-gateway.url}")} plus
     * {@code @EnableFeignClients}: that variant resolves the URL very early, while bean definitions are still being
     * read, before tools like a WireMock server on a random port have registered their URL. Built here, the URL is
     * read when this bean is created. It also keeps every client setting in this one method.
     */
    @Bean
    PaymentGatewayClient paymentGatewayClient(ApplicationContext context, PaymentGatewayProperties properties,
                                              JsonMapper json) {
        return new FeignClientBuilder(context)
                .forType(PaymentGatewayClient.class, NAME)
                .url(properties.url())
                .customize(feign -> feign
                        // Timeouts. Feign's defaults are 10 s to connect and 60 s to read: one slow gateway could
                        // hold a thread for a minute. Always set your own (KOSIGN CODE-002).
                        .options(new Request.Options(properties.connectTimeout(), properties.readTimeout(), false))
                        // No retries inside Feign. Retrying lives in ONE place (the Retry bean below), so attempts
                        // don't multiply: Feign's Retryer.Default (5 attempts) × Resilience4j 3 would be 15 calls.
                        .retryer(Retryer.NEVER_RETRY)
                        // Non-2xx responses become exceptions that say what to do next.
                        .errorDecoder(new PaymentGatewayErrorDecoder(json)))
                .build();
    }

    /**
     * Bounded retry with exponential backoff and <b>jitter</b>: 200 ms, 400 ms, ... each ±50 % at random.
     * Jitter spreads out the retries of many callers that failed at the same moment; without it they would all come
     * back at the same instant and knock the recovering gateway over again ("thundering herd").
     */
    @Bean
    Retry paymentGatewayRetry(PaymentGatewayProperties properties) {
        RetryConfig config = RetryConfig.custom()
                .maxAttempts(properties.maxAttempts())
                .intervalFunction(IntervalFunction.ofExponentialRandomBackoff(properties.retryBackoff(), 2.0, 0.5))
                .retryExceptions(RetryableException.class, TransientGatewayException.class)
                .build(); // anything else (declined, bad request, circuit open) is NOT retried
        Retry retry = Retry.of(NAME, config);
        retry.getEventPublisher().onRetry(event -> log.warn("Payment gateway call failed (attempt {}), retrying in {} ms: {}",
                event.getNumberOfRetryAttempts(), event.getWaitInterval().toMillis(), event.getLastThrowable().toString()));
        return retry;
    }

    /**
     * Circuit breaker: if at least half of the last 10 calls failed (once 5 calls are recorded), stop calling the
     * gateway for {@code circuitOpenFor}. Calls during that time fail at once with {@code CallNotPermittedException}.
     * Then 2 trial calls are let through (HALF_OPEN): both succeed → CLOSED again, otherwise → OPEN again.
     *
     * <pre>
     *   CLOSED ──failure rate ≥ 50 %──▶ OPEN ──after circuitOpenFor──▶ HALF_OPEN ──trial calls OK──▶ CLOSED
     *                                     ▲                                │
     *                                     └────────trial calls fail────────┘
     * </pre>
     *
     * Why: a gateway that is down should cost us microseconds per call, not 3 × 3 s of waiting threads. And it
     * gets breathing room to recover instead of being hammered with retries.
     */
    @Bean
    CircuitBreaker paymentGatewayCircuitBreaker(PaymentGatewayProperties properties) {
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowType(SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(10)
                .minimumNumberOfCalls(5)
                .failureRateThreshold(50)
                .waitDurationInOpenState(properties.circuitOpenFor())
                .permittedNumberOfCallsInHalfOpenState(2)
                .recordExceptions(RetryableException.class, TransientGatewayException.class)
                .build(); // any other exception (decline, bad request) counts as a SUCCESS: the gateway answered
        CircuitBreaker circuitBreaker = CircuitBreaker.of(NAME, config);
        circuitBreaker.getEventPublisher().onStateTransition(event ->
                log.warn("Payment gateway circuit breaker: {}", event.getStateTransition()));
        return circuitBreaker;
    }
}
