package com.example.systemintegration.inventory.messaging;

import com.rabbitmq.client.GetResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Step 2, Part D: once the cause is fixed, move dead-lettered messages back for processing.
 *
 * <p>At-least-once: each message is read with manual ack, republished, confirmed by the broker, and only then
 * acked (removed from the DLQ). A crash in between can replay a message twice, which is safe because the
 * consumer is idempotent.
 *
 * <p>Step 4: messages go back to the <b>queue that failed</b> (header {@value RabbitConfig#X_ORIGINAL_QUEUE}), sent
 * through the default exchange, which routes by queue name. Replaying to "orders.events" instead would deliver
 * the event again to every service subscribed to it.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeadLetterReplayer {

    private static final long CONFIRM_TIMEOUT_MS = 5_000;
    private static final String DEFAULT_EXCHANGE = "";

    private final RabbitTemplate rabbitTemplate;

    /**
     * Replays at most {@code max} messages that are in the DLQ <em>right now</em>. A message that fails again
     * returns to the DLQ, and the limit (taken at the start) stops this call from picking it up again.
     *
     * @return number of messages republished
     */
    public int replay(int max) {
        Integer replayed = rabbitTemplate.execute(channel -> {
            long limit = Math.min(max, channel.messageCount(RabbitConfig.DEAD_LETTER_QUEUE));
            int count = 0;
            while (count < limit) {
                GetResponse response = channel.basicGet(RabbitConfig.DEAD_LETTER_QUEUE, false); // manual ack
                if (response == null) {
                    break;
                }
                long tag = response.getEnvelope().getDeliveryTag();
                String targetQueue = originalQueue(response);
                if (targetQueue == null) {
                    log.warn("Dead letter without {} header, leaving it for manual inspection", RabbitConfig.X_ORIGINAL_QUEUE);
                    channel.basicNack(tag, false, true); // back to the DLQ
                    break;
                }
                channel.basicPublish(DEFAULT_EXCHANGE, targetQueue, response.getProps(), response.getBody());
                channel.waitForConfirmsOrDie(CONFIRM_TIMEOUT_MS); // broker has the copy...
                channel.basicAck(tag, false);                     // ...only then remove the original
                count++;
            }
            return count;
        });
        log.info("Replayed {} message(s) from {}", replayed, RabbitConfig.DEAD_LETTER_QUEUE);
        return replayed == null ? 0 : replayed;
    }

    private static String originalQueue(GetResponse response) {
        Map<String, Object> headers = response.getProps().getHeaders();
        Object queue = headers == null ? null : headers.get(RabbitConfig.X_ORIGINAL_QUEUE);
        return queue == null ? null : queue.toString(); // AMQP strings arrive as LongString
    }
}
