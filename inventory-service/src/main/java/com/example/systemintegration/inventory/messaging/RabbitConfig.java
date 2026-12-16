package com.example.systemintegration.inventory.messaging;

import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.Message;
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
import java.util.Map;

/**
 * Inventory-service's RabbitMQ topology.
 *
 * <pre>
 *  consumes:  [orders.events]    order.created   ─▶ queue inventory-service.order-created   ─┐
 *                                order.cancelled ─▶ queue inventory-service.order-cancelled ─┴─(retries exhausted)─▶ inventory-service.dlq
 *  publishes: [inventory.events] stock.reserved, stock.rejected     (consumed by order-service)
 * </pre>
 */
@Configuration(proxyBeanMethods = false)
public class RabbitConfig {

    // --- what we publish ---
    public static final String INVENTORY_EXCHANGE = "inventory.events";
    public static final String STOCK_RESERVED_KEY = "stock.reserved";
    public static final String STOCK_REJECTED_KEY = "stock.rejected";

    // --- what we consume (order-service's contract) ---
    public static final String ORDERS_EXCHANGE = "orders.events";
    public static final String ORDER_CREATED_KEY = "order.created";
    public static final String ORDER_CANCELLED_KEY = "order.cancelled";

    public static final String ORDER_CREATED_QUEUE = "inventory-service.order-created";
    public static final String ORDER_CANCELLED_QUEUE = "inventory-service.order-cancelled";
    public static final String DEAD_LETTER_EXCHANGE = "inventory-service.dlx";
    public static final String DEAD_LETTER_QUEUE = "inventory-service.dlq";

    /** Added to every dead letter so it can be replayed to the queue that failed (see DeadLetterReplayer). */
    public static final String X_ORIGINAL_QUEUE = "x-original-queue";

    @Bean
    Declarables inventoryServiceTopology() {
        TopicExchange orders = new TopicExchange(ORDERS_EXCHANGE);
        TopicExchange inventory = new TopicExchange(INVENTORY_EXCHANGE);
        TopicExchange dlx = new TopicExchange(DEAD_LETTER_EXCHANGE);
        Queue created = consumerQueue(ORDER_CREATED_QUEUE);
        Queue cancelled = consumerQueue(ORDER_CANCELLED_QUEUE);
        Queue dlq = QueueBuilder.durable(DEAD_LETTER_QUEUE).build();
        return new Declarables(orders, inventory, dlx, created, cancelled, dlq,
                BindingBuilder.bind(created).to(orders).with(ORDER_CREATED_KEY),
                BindingBuilder.bind(cancelled).to(orders).with(ORDER_CANCELLED_KEY),
                BindingBuilder.bind(dlq).to(dlx).with(DEAD_LETTER_QUEUE));
    }

    private static Queue consumerQueue(String name) {
        return QueueBuilder.durable(name)
                .deadLetterExchange(DEAD_LETTER_EXCHANGE)
                .deadLetterRoutingKey(DEAD_LETTER_QUEUE)
                .build();
    }

    /**
     * Step 2 error handling: bounded retry with backoff, then the DLQ with the reason in headers.
     * Step 4 addition: the dead letter also records which queue failed ({@value #X_ORIGINAL_QUEUE}). With several
     * consumers of "order.created", replaying to the exchange would re-deliver to ALL of them; replaying to the
     * original queue only re-delivers to the one that failed.
     */
    @Bean
    ContainerCustomizer<SimpleMessageListenerContainer> listenerErrorHandling(RabbitTemplate rabbitTemplate) {
        var recoverer = new RepublishMessageRecoverer(rabbitTemplate, DEAD_LETTER_EXCHANGE, DEAD_LETTER_QUEUE) {
            @Override
            protected Map<? extends String, ?> additionalHeaders(Message message, Throwable cause) {
                return Map.of(X_ORIGINAL_QUEUE, message.getMessageProperties().getConsumerQueue());
            }
        };
        var retry = RetryInterceptorBuilder.stateless()
                .configureRetryPolicy(p -> p
                        .maxRetries(3)                       // 1 try + 3 retries = 4 attempts
                        .delay(Duration.ofSeconds(1))
                        .multiplier(2.0)
                        .maxDelay(Duration.ofSeconds(10))
                        .excludes(AmqpRejectAndDontRequeueException.class))
                .recoverer(recoverer)
                .build();
        return container -> {
            container.setDefaultRequeueRejected(false);
            container.setAdviceChain(retry);
        };
    }

    @Bean
    MessageConverter jsonMessageConverter() {
        return new JacksonJsonMessageConverter();
    }
}
