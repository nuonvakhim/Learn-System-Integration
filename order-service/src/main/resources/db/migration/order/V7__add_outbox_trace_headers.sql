-- Step 9: the trace context (W3C "traceparent", "tracestate", baggage) of the transaction that recorded the event.
-- The relay publishes later, on another thread, so without it the trace would end at the outbox table.
-- NULL when there was no trace (e.g. tracing off) or for rows written before this migration.
alter table outbox_event add column trace_headers jsonb;
