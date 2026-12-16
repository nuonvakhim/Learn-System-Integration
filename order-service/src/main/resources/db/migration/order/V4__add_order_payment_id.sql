-- Step 5: the payment gateway's charge id, kept so refunds and support questions can find the charge.
alter table orders add column payment_id varchar(64);
