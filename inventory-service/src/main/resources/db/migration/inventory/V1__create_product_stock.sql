-- inventory-service owns its own database. order-service can never read or write these tables;
-- the only way in is through messages.

create table product_stock (
    product   varchar(255) primary key,
    available integer not null check (available >= 0)  -- last line of defence: stock can never go negative
);

insert into product_stock (product, available) values
    ('Keyboard', 100),
    ('Mouse',    100),
    ('Monitor',   20),
    ('Desk',       5),
    ('Chair',     50),
    ('flaky',    100);  -- learning hook (Step 2): fails twice, then succeeds
