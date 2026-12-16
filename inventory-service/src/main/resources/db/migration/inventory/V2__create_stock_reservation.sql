-- One row per order = one decision per order. The primary key on order_id makes the consumer idempotent:
-- a duplicate OrderCreated finds the existing row (or fails the insert) instead of reserving twice.

create table stock_reservation (
    order_id   bigint primary key,
    product    varchar(255)                not null,
    quantity   integer                     not null,
    status     varchar(32)                 not null,  -- RESERVED, REJECTED, RELEASED
    reason     varchar(255),                          -- why REJECTED
    created_at timestamp(6) with time zone not null,
    updated_at timestamp(6) with time zone not null
);
