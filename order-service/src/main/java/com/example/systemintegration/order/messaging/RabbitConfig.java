package com.example.systemintegration.order.messaging;

import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.config.ContainerCustomizer;
import org.springframework.amqp.rabbit.config.RetryInterceptorBuilder;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.amqp.rabbit.retry.RepublishMessageRecoverer;
import org.springframework.amqp.support.converter.JacksonJsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * Order-service's RabbitMQ topology.
 *
 * <pre>
 *  publishes:  [orders.events]    order.created, order.cancelled      (consumed by inventory-service)
 *                                 order.confirmed, order.rejected     (Step 6: consumed by notification-service;
 *                                                                      it also reads order.cancelled)
 *  consumes:  [inventory.events] stock.reserved ─▶ queue order-service.stock-reserved ─┐
 *                                 stock.rejected ─▶ queue order-service.stock-rejected ─┴─(retries exhausted)─▶ order-service.dlq
 * </pre>
 *
 * Conventions (Step 4):
 * <ul>
 *   <li>Each service publishes to <b>its own exchange</b>; consumers bind their own queues to it.
 *       The producer doesn't know who listens.</li>
 *   <li>Queues are named {@code <consumer>.<event>} and declared by the <b>consumer</b>. The consumer also declares
 *       the producer's exchange (declaring is idempotent), so it can start before the producer does.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class RabbitConfig {

    // --- what we publish ---
    public static final String ORDERS_EXCHANGE = "orders.events";
    public static final String ORDER_CREATED_KEY = "order.created";
    public static final String ORDER_CANCELLED_KEY = "order.cancelled";
    public static final String ORDER_CONFIRMED_KEY = "order.confirmed";   // Step 6
    public static final String ORDER_REJECTED_KEY = "order.rejected";     // Step 6

    // --- what we consume (inventory's contract) ---
    public static final String INVENTORY_EXCHANGE = "inventory.events";
    public static final String STOCK_RESERVED_KEY = "stock.reserved";
    public static final String STOCK_REJECTED_KEY = "stock.rejected";

    public static final String STOCK_RESERVED_QUEUE = "order-service.stock-reserved";
    public static final String STOCK_REJECTED_QUEUE = "order-service.stock-rejected";
    public static final String DEAD_LETTER_EXCHANGE = "order-service.dlx";
    public static final String DEAD_LETTER_QUEUE = "order-service.dlq";

    @Bean
    Declarables orderServiceTopology() {
        TopicExchange orders = new TopicExchange(ORDERS_EXCHANGE);
        TopicExchange inventory = new TopicExchange(INVENTORY_EXCHANGE);
        TopicExchange dlx = new TopicExchange(DEAD_LETTER_EXCHANGE);
        Queue reserved = consumerQueue(STOCK_RESERVED_QUEUE);
        Queue rejected = consumerQueue(STOCK_REJECTED_QUEUE);
        Queue dlq = QueueBuilder.durable(DEAD_LETTER_QUEUE).build();
        return new Declarables(orders, inventory, dlx, reserved, rejected, dlq,
                BindingBuilder.bind(reserved).to(inventory).with(STOCK_RESERVED_KEY),
                BindingBuilder.bind(rejected).to(inventory).with(STOCK_REJECTED_KEY),
                BindingBuilder.bind(dlq).to(dlx).with(DEAD_LETTER_QUEUE));
    }

    private static Queue consumerQueue(String name) {
        return QueueBuilder.durable(name)
                .deadLetterExchange(DEAD_LETTER_EXCHANGE)
                .deadLetterRoutingKey(DEAD_LETTER_QUEUE)
                .build();
    }

    /** Step 2 error handling: bounded retry with backoff, then the DLQ with the reason in headers. */
    @Bean
    ContainerCustomizer<SimpleMessageListenerContainer> listenerErrorHandling(RabbitTemplate rabbitTemplate) {
        var retry = RetryInterceptorBuilder.stateless()
                .configureRetryPolicy(p -> p
                        .maxRetries(3)
                        .delay(Duration.ofSeconds(1))
                        .multiplier(2.0)
                        .maxDelay(Duration.ofSeconds(10))
                        .excludes(AmqpRejectAndDontRequeueException.class))
                .recoverer(new RepublishMessageRecoverer(rabbitTemplate, DEAD_LETTER_EXCHANGE, DEAD_LETTER_QUEUE))
                .build();
        return container -> {
            container.setDefaultRequeueRejected(false);
            container.setAdviceChain(retry);
        };
    }

    /** Send/receive messages as JSON instead of Java serialization (language-neutral contract). */
    @Bean
    MessageConverter jsonMessageConverter() {
        return new JacksonJsonMessageConverter();
    }
}
