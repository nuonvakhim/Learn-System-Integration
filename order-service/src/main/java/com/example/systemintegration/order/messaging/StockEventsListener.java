package com.example.systemintegration.order.messaging;

import com.example.systemintegration.order.OrderPaymentStep;
import com.example.systemintegration.order.OrderService;
import com.example.systemintegration.order.payment.PaymentRequestRejectedException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/**
 * Step 4: inventory's answers to OrderCreated. One queue per event type keeps each listener simple: the payload
 * type comes from the method parameter, so no type header is needed on the wire.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StockEventsListener {

    private final OrderService orderService;
    private final OrderPaymentStep paymentStep;

    /**
     * Step 5: stock reserved → charge the customer. How failures are handled (Step 2's listener retry):
     * <ul>
     *   <li>gateway unavailable → the exception propagates: redelivered with backoff, then the DLQ;</li>
     *   <li>gateway rejected our request (a bug) → straight to the DLQ, because retrying can't fix it.</li>
     * </ul>
     */
    @RabbitListener(queues = RabbitConfig.STOCK_RESERVED_QUEUE)
    public void onStockReserved(StockReservedEvent event) {
        log.info("Received stock.reserved for order {} (eventId={})", event.orderId(), event.eventId());
        try {
            paymentStep.onStockReserved(event.orderId());
        } catch (PaymentRequestRejectedException e) {
            throw new AmqpRejectAndDontRequeueException(e.getMessage(), e);
        }
    }

    @RabbitListener(queues = RabbitConfig.STOCK_REJECTED_QUEUE)
    public void onStockRejected(StockRejectedEvent event) {
        log.info("Received stock.rejected for order {} (eventId={}, reason={})",
                event.orderId(), event.eventId(), event.reason());
        orderService.onStockRejected(event.orderId(), event.reason());
    }
}
