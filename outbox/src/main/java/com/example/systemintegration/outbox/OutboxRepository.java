package com.example.systemintegration.outbox;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface OutboxRepository extends JpaRepository<OutboxEvent, UUID> {

    /**
     * Locks the oldest unpublished events. Must run inside a transaction.
     * <p>{@code FOR UPDATE SKIP LOCKED}: if you run 2+ app instances, each relay takes a different set of rows
     * instead of waiting on (or double-publishing) the rows another instance is working on.
     */
    @Query(value = """
            select * from outbox_event
            where published_at is null
            order by created_at
            limit :limit
            for update skip locked
            """, nativeQuery = true)
    List<OutboxEvent> lockNextUnpublished(@Param("limit") int limit);

    List<OutboxEvent> findByAggregateTypeAndAggregateId(String aggregateType, String aggregateId);

    long countByPublishedAtIsNull();
}
