package com.example.systemintegration.outbox;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.amqp.rabbit.core.RabbitOperations;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;

/**
 * Read side of the Transactional Outbox ("polling publisher"): moves events from the database to RabbitMQ.
 *
 * <pre>
 *  every 500 ms:
 *    BEGIN
 *      lock up to 100 unpublished rows   (FOR UPDATE SKIP LOCKED)
 *      publish them, wait for broker confirms (max 5 s)
 *      set published_at
 *    COMMIT
 * </pre>
 *
 * Delivery guarantee: <b>at least once</b>. If the broker confirmed but the commit fails (crash, DB down),
 * the rows are still unpublished and get sent again next time. Every consumer must therefore be idempotent
 * (the message-id = eventId can be used for de-duplication).
 *
 * Step 9: each event is published inside a span of the trace that recorded it ({@link OutboxTracing}), and the
 * time it waited in the table is recorded ({@code outbox.events.delay}): the outbox's "lag", the number to alert on.
 *
 * Failure handling: if the broker is down, the transaction rolls back and the batch is simply tried again on
 * the next tick. Events wait safely in the DB, and the order API keeps working.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxRelay {

    static final int BATCH_SIZE = 100;
    static final long CONFIRM_TIMEOUT_MS = 5_000;

    private final OutboxRepository repository;
    private final RabbitTemplate rabbitTemplate;
    // TransactionTemplate instead of @Transactional on a method of this class: a call from relay() to another
    // method of the same bean (self-invocation) bypasses Spring's proxy, so @Transactional would be IGNORED.
    private final TransactionTemplate transactionTemplate;
    private final OutboxTracing tracing;          // Step 9
    private final OutboxMetrics metrics;          // Step 9

    @Scheduled(fixedDelayString = "${outbox.relay.fixed-delay-ms:500}")
    public void relay() {
        try {
            Integer published = transactionTemplate.execute(status -> publishNextBatch());
            if (published != null && published > 0) {
                log.info("Outbox relay published {} event(s)", published);
            }
        } catch (RuntimeException e) {
            // Rolled back: rows stay unpublished and are retried on the next tick (fixed delay = rate limit).
            log.warn("Outbox relay failed, will retry: {}", e.toString());
        }
    }

    private int publishNextBatch() {
        List<OutboxEvent> batch = repository.lockNextUnpublished(BATCH_SIZE);
        if (batch.isEmpty()) {
            return 0;
        }
        // invoke(): all sends + the confirm wait run on ONE channel.
        // Publisher confirms (enabled in OutboxAutoConfiguration) = the broker acknowledges it has taken responsibility
        // for the messages. Without them, "send succeeded" only means "written to the local socket".
        rabbitTemplate.invoke(ops -> {
            for (OutboxEvent event : batch) {
                publish(ops, event);
            }
            ops.waitForConfirmsOrDie(CONFIRM_TIMEOUT_MS); // throws on nack or timeout -> rollback
            return null;
        });
        Instant now = Instant.now();
        batch.forEach(event -> event.markPublished(now)); // flushed by JPA dirty checking on commit
        metrics.published(batch, now);
        return batch.size();
    }

    /**
     * Step 9: send one event inside a span of its own trace. The RabbitTemplate (observation enabled) opens a "send"
     * span under it and writes {@code traceparent} on the message, so the consumer continues the same trace.
     */
    private void publish(RabbitOperations ops, OutboxEvent event) {
        long delayMillis = Duration.between(event.getCreatedAt(), Instant.now()).toMillis();
        Span span = tracing.startPublishSpan(event, delayMillis);
        try (Tracer.SpanInScope ignored = tracing.inScope(span)) {
            ops.send(event.getExchange(), event.getRoutingKey(), toMessage(event));
        } catch (RuntimeException e) {
            if (span != null) {
                span.error(e);
            }
            throw e;
        } finally {
            if (span != null) {
                span.end();
            }
        }
    }

    private static Message toMessage(OutboxEvent event) {
        MessageProperties props = new MessageProperties();
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        props.setContentEncoding(StandardCharsets.UTF_8.name());
        props.setDeliveryMode(MessageDeliveryMode.PERSISTENT); // survives a broker restart
        props.setMessageId(event.getId().toString());         // consumers can de-duplicate on this
        props.setTimestamp(Date.from(event.getCreatedAt()));
        props.setHeader("x-aggregate-type", event.getAggregateType());
        props.setHeader("x-aggregate-id", event.getAggregateId());
        return new Message(event.getPayload().getBytes(StandardCharsets.UTF_8), props);
    }
}
