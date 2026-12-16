-- Same table as order-service's V2, but in inventory's own database.
-- The outbox CODE is shared (the outbox module); the DATA never is.

create table outbox_event (
    id             uuid primary key,
    aggregate_type varchar(64)                 not null,
    aggregate_id   varchar(64)                 not null,
    exchange       varchar(255)                not null,
    routing_key    varchar(255)                not null,
    payload        jsonb                       not null,
    created_at     timestamp(6) with time zone not null,
    published_at   timestamp(6) with time zone
);

create index outbox_event_unpublished_idx on outbox_event (created_at) where published_at is null;
