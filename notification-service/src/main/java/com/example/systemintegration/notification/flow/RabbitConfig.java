package com.example.systemintegration.notification.flow;

import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Notification-service's RabbitMQ topology. Same conventions as the other services (Step 4): the consumer
 * declares its own queue and binds it to the producer's exchange.
 *
 * <pre>
 *  [orders.events] order.confirmed ─┐
 *                  order.rejected  ─┼─▶ queue notification-service.order-events ─▶ the Spring Integration flow
 *                  order.cancelled ─┘                                                 │ (failed)
 *                                                                                     ▼
 *                                         notification-service.dlx ─▶ notification-service.dlq
 * </pre>
 *
 * One queue for three event types: unlike a {@code @RabbitListener} per type, the flow receives them all and
 * routes inside the application (the routing key travels with the message as a header).
 */
@Configuration(proxyBeanMethods = false)
public class RabbitConfig {

    public static final String ORDERS_EXCHANGE = "orders.events";
    public static final String ORDER_EVENTS_QUEUE = "notification-service.order-events";
    public static final String DEAD_LETTER_EXCHANGE = "notification-service.dlx";
    public static final String DEAD_LETTER_QUEUE = "notification-service.dlq";

    @Bean
    Declarables notificationTopology() {
        TopicExchange orders = new TopicExchange(ORDERS_EXCHANGE);
        TopicExchange dlx = new TopicExchange(DEAD_LETTER_EXCHANGE);
        // The queue's own dead-lettering is only a safety net: normally the flow's error channel publishes failed
        // messages to the DLQ itself, with the reason in headers (DeadLetterPublisher).
        Queue events = QueueBuilder.durable(ORDER_EVENTS_QUEUE)
                .deadLetterExchange(DEAD_LETTER_EXCHANGE)
                .deadLetterRoutingKey(DEAD_LETTER_QUEUE)
                .build();
        Queue dlq = QueueBuilder.durable(DEAD_LETTER_QUEUE).build();
        return new Declarables(orders, dlx, events, dlq,
                BindingBuilder.bind(events).to(orders).with("order.confirmed"),
                BindingBuilder.bind(events).to(orders).with("order.rejected"),
                BindingBuilder.bind(events).to(orders).with("order.cancelled"),
                BindingBuilder.bind(dlq).to(dlx).with(DEAD_LETTER_QUEUE));
    }
}
