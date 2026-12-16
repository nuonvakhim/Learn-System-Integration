package com.example.systemintegration.notification.flow;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.integration.amqp.support.AmqpMessageHeaderErrorMessageStrategy;
import org.springframework.messaging.support.ErrorMessage;
import org.springframework.stereotype.Component;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The end of the flow's <b>error channel</b> (EIP "Dead Letter Channel"). Whatever failed anywhere in the flow
 * arrives here as an {@link ErrorMessage}; we park the ORIGINAL RabbitMQ message in the DLQ, with the reason in
 * headers, using the same header names as Step 2's RepublishMessageRecoverer.
 *
 * <p>It also makes the Idempotent Receiver forget the message. Otherwise a replay from the DLQ (same message id)
 * would be thrown away as a "duplicate" of an attempt that never succeeded.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class DeadLetterPublisher {

    private static final Pattern BEAN_NAME = Pattern.compile("bean '([^']+)'");

    private final RabbitTemplate rabbitTemplate;
    private final IdempotencyStore idempotencyStore;

    void publish(ErrorMessage errorMessage) {
        Throwable failure = errorMessage.getPayload();
        // The inbound adapter puts the raw AMQP message in the error message's headers (only when an error channel
        // is set). Without it, throwing here lets the container reject the message: the queue's own DLX catches it.
        Message raw = errorMessage.getHeaders().get(AmqpMessageHeaderErrorMessageStrategy.AMQP_RAW_MESSAGE, Message.class);
        if (raw == null) {
            throw new IllegalStateException("No raw AMQP message on the error message", failure);
        }
        MessageProperties props = raw.getMessageProperties();
        if (props.getMessageId() != null) {
            idempotencyStore.release(props.getMessageId());
        }
        Throwable rootCause = NestedExceptionUtils.getMostSpecificCause(failure);
        props.setHeader("x-exception-message", String.valueOf(rootCause.getMessage()));
        props.setHeader("x-exception-type", rootCause.getClass().getName());
        props.setHeader("x-failed-component", failedComponent(failure)); // which step of the flow failed
        props.setHeader("x-original-routing-key", props.getReceivedRoutingKey());
        props.setDeliveryMode(MessageDeliveryMode.PERSISTENT);

        rabbitTemplate.send(RabbitConfig.DEAD_LETTER_EXCHANGE, RabbitConfig.DEAD_LETTER_QUEUE, raw);
        log.warn("Notification for message {} ({}) dead-lettered: {}", props.getMessageId(),
                props.getReceivedRoutingKey(), rootCause.toString());
    }

    /**
     * Spring Integration names the failing HANDLER bean in its exception messages, e.g.
     * "orderNotificationFlow.subFlow#1.http:outbound-gateway#0" (flow, sub-flow #1, HTTP gateway). Note: that is the
     * generated handler name, not the endpoint id given with {@code e.id(...)}; the integration graph shows the ids.
     */
    private static String failedComponent(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            Matcher bean = BEAN_NAME.matcher(String.valueOf(t.getMessage()));
            if (bean.find()) {
                return bean.group(1);
            }
        }
        return "unknown";
    }
}
