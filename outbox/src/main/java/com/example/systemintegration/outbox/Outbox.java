package com.example.systemintegration.outbox;

import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.util.UUID;

/**
 * Write side of the Transactional Outbox: records an event in the database instead of sending it.
 */
@Component
@RequiredArgsConstructor
public class Outbox {

    private final EntityManager entityManager;
    private final JsonMapper jsonMapper;
    private final OutboxTracing tracing; // Step 9

    /**
     * {@code MANDATORY}: throws if there is no surrounding transaction. The whole point of the outbox is that
     * the event row commits or rolls back <em>together with</em> the business change. Calling this outside a
     * transaction would silently bring the dual-write problem back, so it is not allowed.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void append(UUID eventId, String aggregateType, String aggregateId,
                       String exchange, String routingKey, Object event) {
        String payload = jsonMapper.writeValueAsString(event);
        // persist (not repository.save): the id is assigned by us, and save() would run a SELECT first to decide
        // between INSERT and UPDATE.
        // Step 9: also write down the current trace, so the relay can continue it (see OutboxTracing).
        entityManager.persist(new OutboxEvent(eventId, aggregateType, aggregateId, exchange, routingKey, payload,
                tracing.captureCurrent()));
    }
}
