package com.example.systemintegration.outbox;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

/**
 * One event waiting to be (or already) published to the message broker.
 * Generic on purpose: the relay doesn't know about orders. It only knows "send this JSON to this exchange".
 */
@Entity
@Table(name = "outbox_event")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class OutboxEvent {

    @Id
    private UUID id;

    @Column(nullable = false)
    private String aggregateType;

    @Column(nullable = false)
    private String aggregateId;

    @Column(nullable = false)
    private String exchange;

    @Column(nullable = false)
    private String routingKey;

    @JdbcTypeCode(SqlTypes.JSON) // stored as jsonb: you can query it in SQL while debugging
    @Column(nullable = false)
    private String payload;

    @Column(nullable = false)
    private Instant createdAt;

    private Instant publishedAt;

    @JdbcTypeCode(SqlTypes.JSON) // Step 9: the trace context of the transaction that recorded it (see OutboxTracing)
    private String traceHeaders;

    OutboxEvent(UUID id, String aggregateType, String aggregateId,
                String exchange, String routingKey, String payload, String traceHeaders) {
        this.id = id;
        this.aggregateType = aggregateType;
        this.aggregateId = aggregateId;
        this.exchange = exchange;
        this.routingKey = routingKey;
        this.payload = payload;
        this.traceHeaders = traceHeaders;
        this.createdAt = Instant.now();
    }

    void markPublished(Instant when) {
        this.publishedAt = when;
    }
}
