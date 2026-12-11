package com.example.systemintegration.order.messaging;

import java.time.Duration;

import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.config.ContainerCustomizer;
import org.springframework.amqp.rabbit.config.RetryInterceptorBuilder;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.amqp.rabbit.retry.RejectAndDontRequeueRecoverer;
import org.springframework.amqp.support.converter.JacksonJsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Integration style #2: asynchronous messaging over AMQP (RabbitMQ).
 *
 * Producer -> [exchange "orders.events"] --routing key "order.created"--> [queue "order.created.confirmation"] -> Consumer
 *                                                                          (on repeated failure) -> [dead-letter queue]
 */
@Configuration(proxyBeanMethods = false)
public class RabbitConfig {

    public static final String EXCHANGE = "orders.events";
    public static final String ORDER_CREATED_KEY = "order.created";
    public static final String CONFIRMATION_QUEUE = "order.created.confirmation";
    public static final String DEAD_LETTER_EXCHANGE = "orders.dlx";
    public static final String CONFIRMATION_DLQ = CONFIRMATION_QUEUE + ".dlq";

    @Bean
    TopicExchange ordersExchange() {
        return new TopicExchange(EXCHANGE);
    }

    @Bean
    Queue confirmationQueue() {
        return QueueBuilder.durable(CONFIRMATION_QUEUE)
                .deadLetterExchange(DEAD_LETTER_EXCHANGE)
                .deadLetterRoutingKey(CONFIRMATION_DLQ)
                .build();
    }

    @Bean
    Binding confirmationBinding(Queue confirmationQueue, TopicExchange ordersExchange) {
        return BindingBuilder.bind(confirmationQueue).to(ordersExchange).with(ORDER_CREATED_KEY);
    }

    // --- Dead letter: where messages go when the consumer keeps failing ---

    @Bean
    TopicExchange deadLetterExchange() {
        return new TopicExchange(DEAD_LETTER_EXCHANGE);
    }

    @Bean
    Queue confirmationDeadLetterQueue() {
        return QueueBuilder.durable(CONFIRMATION_DLQ).build();
    }

    @Bean
    Binding deadLetterBinding(Queue confirmationDeadLetterQueue, TopicExchange deadLetterExchange) {
        return BindingBuilder.bind(confirmationDeadLetterQueue).to(deadLetterExchange).with(CONFIRMATION_DLQ);
    }

    /**
     * By default a failing listener re-queues the message forever (a "poison message" loop).
     * Turn that off so any unhandled failure goes to the dead-letter queue instead.
     */
    @Bean
    ContainerCustomizer<SimpleMessageListenerContainer> noInfiniteRequeue() {
        return container -> container.setDefaultRequeueRejected(false);
    }

    /** Send/receive messages as JSON instead of Java serialization (language-neutral contract). */
    @Bean
    MessageConverter jsonMessageConverter() {
        return new JacksonJsonMessageConverter();
    }

    @Bean
    ContainerCustomizer<SimpleMessageListenerContainer> listenErrorHandler(){
        var retry = RetryInterceptorBuilder.stateless()
                .configureRetryPolicy(p -> p
                .maxRetries(3)
                .delay(Duration.ofSeconds(1))
                .multiplier(2.0)
                .maxDelay(Duration.ofSeconds(10))
                .excludes(AmqpRejectAndDontRequeueException.class))
                .recoverer(new RejectAndDontRequeueRecoverer())
                .build();
        return container -> {
            container.setDefaultRequeueRejected(false);
            container.setAdviceChain(retry);
        };

    }
}
