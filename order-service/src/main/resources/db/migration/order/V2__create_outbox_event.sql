-- Step 3: Transactional Outbox.
-- A row is inserted in the SAME transaction as the business change (e.g. a new order).
-- OutboxRelay publishes unpublished rows to RabbitMQ and then sets published_at.

create table outbox_event (
    id             uuid primary key,                 -- = eventId, also sent as the AMQP message-id
    aggregate_type varchar(64)                 not null,  -- e.g. 'Order'
    aggregate_id   varchar(64)                 not null,  -- e.g. the order id
    exchange       varchar(255)                not null,
    routing_key    varchar(255)                not null,
    payload        jsonb                       not null,
    created_at     timestamp(6) with time zone not null,
    published_at   timestamp(6) with time zone           -- null = still waiting to be published
);

-- The relay only looks for unpublished rows, oldest first. A partial index keeps that query fast
-- even when millions of published rows accumulate.
create index outbox_event_unpublished_idx on outbox_event (created_at) where published_at is null;
