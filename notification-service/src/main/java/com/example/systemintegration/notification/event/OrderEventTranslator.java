package com.example.systemintegration.notification.event;

import lombok.RequiredArgsConstructor;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.messaging.Message;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * <b>Message Translator</b> (EIP): wire format (JSON bytes + AMQP routing key) to our own types.
 * Everything after this step works with {@link OrderEvent}, not with JSON or RabbitMQ details.
 *
 * <p>Which type to read is decided by the routing key, because order-service doesn't put a type header on its
 * messages. That's normal: the routing key IS the event type in this system.
 */
@Component
@RequiredArgsConstructor
public class OrderEventTranslator {

    public static final String ORDER_CONFIRMED = "order.confirmed";
    public static final String ORDER_REJECTED = "order.rejected";
    public static final String ORDER_CANCELLED = "order.cancelled";

    private final JsonMapper json;

    public OrderEvent translate(Message<?> message) {
        String routingKey = message.getHeaders().get(AmqpHeaders.RECEIVED_ROUTING_KEY, String.class);
        Class<? extends OrderEvent> type = switch (routingKey) {
            case ORDER_CONFIRMED -> OrderEvent.Confirmed.class;
            case ORDER_REJECTED -> OrderEvent.Rejected.class;
            case ORDER_CANCELLED -> OrderEvent.Cancelled.class;
            case null, default -> throw new IllegalArgumentException("Unsupported event type: " + routingKey);
        };
        if (!(message.getPayload() instanceof byte[] body)) {
            throw new IllegalArgumentException("Expected a JSON body (byte[]), got " + message.getPayload().getClass());
        }
        return json.readValue(body, type);
    }
}
