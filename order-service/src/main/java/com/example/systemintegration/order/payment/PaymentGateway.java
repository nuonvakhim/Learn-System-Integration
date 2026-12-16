package com.example.systemintegration.order.payment;

import com.example.systemintegration.order.payment.PaymentExceptions.PaymentDeclinedException;
import com.example.systemintegration.order.payment.PaymentExceptions.TransientGatewayException;
import feign.RetryableException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.retry.Retry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.function.Supplier;

/**
 * Step 5: the only way the rest of order-service talks to the payment gateway.
 *
 * <pre>
 *   charge() ─▶ Retry ─▶ CircuitBreaker ─▶ Feign client (timeouts) ─HTTP─▶ payment gateway
 *               (outer)   (inner: counts every attempt)
 * </pre>
 *
 * The circuit breaker sits <i>inside</i> the retry, so it sees every attempt, and once it opens the remaining retries
 * fail at once instead of waiting. {@code CallNotPermittedException} is not in the retry list, so an open circuit is
 * not retried.
 *
 * <p>Callers get a business answer ({@link PaymentResult}) or one of two exceptions:
 * {@link PaymentGatewayUnavailableException} (try again later) or {@link PaymentRequestRejectedException} (a bug).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentGateway {

    private final PaymentGatewayClient client;
    private final Retry paymentGatewayRetry;
    private final CircuitBreaker paymentGatewayCircuitBreaker;

    /**
     * Never call this inside a database transaction: the transaction (and its connection and row locks) would be held
     * for as long as the gateway makes us wait, up to the whole retry budget.
     */
    public PaymentResult charge(String idempotencyKey, ChargeRequest request) {
        Supplier<ChargeResponse> call = () -> client.charge(idempotencyKey, request);
        Supplier<ChargeResponse> guarded =
                Retry.decorateSupplier(paymentGatewayRetry,
                        CircuitBreaker.decorateSupplier(paymentGatewayCircuitBreaker, call));
        try {
            ChargeResponse response = guarded.get();
            log.info("Payment {} approved: charge {}", request.reference(), response.chargeId());
            return new PaymentResult.Approved(response.chargeId());
        } catch (PaymentDeclinedException e) {
            log.info("Payment {} declined: {}", request.reference(), e.reason());
            return new PaymentResult.Declined(e.reason());
        } catch (CallNotPermittedException e) {
            throw new PaymentGatewayUnavailableException(
                    "Payment gateway circuit breaker is OPEN, not calling it for " + request.reference(), e);
        } catch (RetryableException | TransientGatewayException e) {
            throw new PaymentGatewayUnavailableException(
                    "Payment gateway unavailable for " + request.reference() + " after "
                            + paymentGatewayRetry.getRetryConfig().getMaxAttempts() + " attempts", e);
        }
    }
}
