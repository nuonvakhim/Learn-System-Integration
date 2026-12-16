package com.example.systemintegration.order;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Step 9: business metrics. Technical metrics (HTTP latency, JVM, connection pools) come for free; these answer the
 * questions the business asks: how many orders came in, through which channel, and how did they end?
 * <pre>
 *   orders.received{channel="api"|"import"}   (not "orders.created": see below)
 *   orders.status.changes{status="confirmed"|"rejected"|"cancelled"}
 * </pre>
 * Counted <b>after commit</b>: a counter incremented inside a transaction that then rolls back would count an order
 * that does not exist. (Metrics are not transactional; the database is.)
 * <p>
 * Names: Prometheus (OpenMetrics) reserves the suffixes _total, _created, _count, _sum, _bucket and _info. A counter
 * named "orders.created" is exported as {@code orders_total}: the client strips "_created", silently.
 * <p>
 * Tags must have few possible values ("low cardinality"). A tag like orderId or customerName would create one time
 * series per order and eventually take down the metrics backend: that kind of detail belongs in traces and logs.
 */
@Component
@RequiredArgsConstructor
public class OrderMetrics {

    private final MeterRegistry registry;

    void created(String channel) {
        afterCommit(() -> registry.counter("orders.received", "channel", channel).increment());
    }

    void statusChanged(OrderStatus status) {
        afterCommit(() -> registry.counter("orders.status.changes", "status", status.name().toLowerCase()).increment());
    }

    private static void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }
}
