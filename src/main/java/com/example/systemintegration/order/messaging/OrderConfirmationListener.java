package com.example.systemintegration.order.messaging;

import com.example.systemintegration.order.OrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/**
 * Simulates a downstream system (e.g. warehouse / payment) reacting to OrderCreated.
 * In step 4 of the guide you move this into a separate service.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderConfirmationListener {

    private final OrderService orderService;

    @RabbitListener(queues = RabbitConfig.CONFIRMATION_QUEUE)
    public void onOrderCreated(OrderCreatedEvent event) {
        log.info("Received {} for order {} (eventId={})",
                RabbitConfig.ORDER_CREATED_KEY, event.orderId(), event.eventId());

        // Learning hook: order "poison" products to watch a message land in the dead-letter queue.
        if ("poison".equalsIgnoreCase(event.product())) {
            throw new AmqpRejectAndDontRequeueException("Cannot process product 'poison' -> dead-letter");
        }
        orderService.confirm(event.orderId());
    }
}
