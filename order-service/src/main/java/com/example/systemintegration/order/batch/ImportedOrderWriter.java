package com.example.systemintegration.order.batch;

import com.example.systemintegration.order.OrderService;
import lombok.RequiredArgsConstructor;
import org.springframework.batch.infrastructure.item.Chunk;
import org.springframework.batch.infrastructure.item.ItemWriter;
import org.springframework.stereotype.Component;

/**
 * Step 8, the "W": saves a whole chunk of orders. It is called once per chunk (10 orders by default), inside the
 * chunk's transaction, so the orders, their OrderCreated outbox rows and the job's progress (how many lines are
 * done) are committed together. A crash can never leave "orders saved but progress not", or the reverse.
 * <p>
 * If one order fails (a duplicate external_ref inside the chunk), the whole chunk rolls back. Spring Batch then
 * "scans" it: it writes the items again <b>one per transaction</b> to find the bad one and skip only that one.
 */
@Component
@RequiredArgsConstructor
class ImportedOrderWriter implements ItemWriter<ImportedOrder> {

    private final OrderService orderService;

    @Override
    public void write(Chunk<? extends ImportedOrder> chunk) {
        for (ImportedOrder order : chunk) {
            orderService.importOrder(order.externalRef(), order.request());
        }
    }
}
