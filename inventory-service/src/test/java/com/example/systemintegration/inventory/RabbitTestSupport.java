package com.example.systemintegration.inventory;

import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Test helpers that play "the other service" on the wire, using raw JSON. If our classes and the JSON
 * drift apart, these tests fail: they are contract tests.
 */
final class RabbitTestSupport {

    private RabbitTestSupport() {
    }

    /** Publishes a JSON document exactly as another service would. */
    static void publishJson(RabbitTemplate rabbit, String exchange, String routingKey, String json) {
        MessageProperties props = new MessageProperties();
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        rabbit.send(exchange, routingKey, new Message(json.getBytes(StandardCharsets.UTF_8), props));
    }

    /** A temporary queue bound to an exchange: lets a test see what the service published. */
    static final class EventCapture {
        private final RabbitTemplate rabbit;
        private final JsonMapper json;
        private final String queue;

        EventCapture(AmqpAdmin admin, RabbitTemplate rabbit, JsonMapper json, String exchange, String pattern) {
            this.rabbit = rabbit;
            this.json = json;
            // Not AnonymousQueue: that one is auto-delete, and RabbitMQ deletes an auto-delete queue as soon as its
            // last consumer leaves. Every rabbit.receive() attaches a consumer and then removes it.
            // Exclusive + not auto-delete: lives until this connection closes.
            Queue q = new Queue("test.capture." + UUID.randomUUID(), false, true, false);
            this.queue = admin.declareQueue(q);
            admin.declareBinding(BindingBuilder.bind(q).to(new TopicExchange(exchange)).with(pattern));
        }

        /** Waits for the event with this routing key and orderId; skips events of other tests. */
        @SuppressWarnings("unchecked")
        Received await(String routingKey, Long orderId) {
            Instant deadline = Instant.now().plus(Duration.ofSeconds(15));
            while (Instant.now().isBefore(deadline)) {
                Message m = rabbit.receive(queue, 500);
                if (m == null) {
                    continue;
                }
                Map<String, Object> body = json.readValue(m.getBody(), Map.class);
                if (routingKey.equals(m.getMessageProperties().getReceivedRoutingKey())
                        && Objects.equals(String.valueOf(orderId), String.valueOf(body.get("orderId")))) {
                    return new Received(m.getMessageProperties(), body);
                }
            }
            throw new AssertionError("No " + routingKey + " event for order " + orderId + " within 15s");
        }
    }

    record Received(MessageProperties properties, Map<String, Object> body) {
    }
}
