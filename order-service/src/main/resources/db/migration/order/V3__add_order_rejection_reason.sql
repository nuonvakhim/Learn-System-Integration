-- Step 4: the schema evolves through a new migration. V1 and V2 are never edited.
alter table orders add column rejection_reason varchar(255);
