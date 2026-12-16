package com.example.systemintegration.order;

import com.example.systemintegration.order.payment.ChargeRequest;
import com.example.systemintegration.order.payment.PaymentGateway;
import com.example.systemintegration.order.payment.PaymentResult;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Step 5: what happens when inventory has reserved the stock. Three steps, and only the outer two touch the database:
 *
 * <pre>
 *   1. tx:     CREATED → PAYMENT_PENDING                 (milliseconds)
 *   2. no tx:  call the payment gateway                  (up to ~10 s with retries)
 *   3. tx:     PAYMENT_PENDING → CONFIRMED, or REJECTED + OrderCancelled (compensation)
 * </pre>
 *
 * <b>Never call a remote system inside a database transaction.</b> The transaction would keep a pooled connection
 * and row locks for as long as the remote system makes us wait. When it is slow, the connection pool runs dry and
 * the whole service stops, not just payments.
 *
 * <p>If step 2 throws {@code PaymentGatewayUnavailableException}, the order stays PAYMENT_PENDING and the exception
 * reaches the RabbitMQ listener: the Step 2 retry redelivers the message, and after that it goes to the DLQ. Every
 * attempt sends the same idempotency key, so no attempt can charge twice.
 */
@Component
@RequiredArgsConstructor
public class OrderPaymentStep {

    static final String CURRENCY = "USD";

    private final OrderService orderService;
    private final PaymentGateway paymentGateway;

    public void onStockReserved(Long orderId) {
        orderService.beginPayment(orderId).ifPresent(order -> {
            ChargeRequest charge = new ChargeRequest(
                    order.paymentIdempotencyKey(), order.getTotalPrice(), CURRENCY, order.getCustomerName());
            PaymentResult result = paymentGateway.charge(order.paymentIdempotencyKey(), charge);
            orderService.completePayment(orderId, result);
        });
    }
}
