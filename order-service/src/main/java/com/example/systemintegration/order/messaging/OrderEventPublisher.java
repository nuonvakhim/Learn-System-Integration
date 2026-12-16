package com.example.systemintegration.order.messaging;

import com.example.systemintegration.outbox.Outbox;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Records order events in the outbox, inside the caller's transaction. {@code OutboxRelay} delivers them to
 * RabbitMQ afterwards (Step 3). Before Step 3 this class called {@code rabbitTemplate.convertAndSend(...)},
 * a dual write.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderEventPublisher {

    static final String AGGREGATE_TYPE = "Order";

    private final Outbox outbox;

    public void publish(OrderCreatedEvent event) {
        record(event.eventId(), event.orderId(), RabbitConfig.ORDER_CREATED_KEY, event);
    }

    public void publish(OrderCancelledEvent event) {
        record(event.eventId(), event.orderId(), RabbitConfig.ORDER_CANCELLED_KEY, event);
    }

    public void publish(OrderConfirmedEvent event) {
        record(event.eventId(), event.orderId(), RabbitConfig.ORDER_CONFIRMED_KEY, event);
    }

    public void publish(OrderRejectedEvent event) {
        record(event.eventId(), event.orderId(), RabbitConfig.ORDER_REJECTED_KEY, event);
    }

    private void record(String eventId, Long orderId, String routingKey, Object event) {
        outbox.append(UUID.fromString(eventId), AGGREGATE_TYPE, String.valueOf(orderId),
                RabbitConfig.ORDERS_EXCHANGE, routingKey, event);
        log.info("Recorded {} for order {} in outbox (eventId={})", routingKey, orderId, eventId);
    }
}
