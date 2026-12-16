package com.example.systemintegration.inventory.messaging;

import com.example.systemintegration.inventory.InventoryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Inventory reacts to order events. This replaces Step 1-3's OrderConfirmationListener, which simulated this
 * downstream system inside order-service. The Step 2 learning hooks ("poison", "flaky") moved here with it.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderEventsListener {

    private final InventoryService inventoryService;

    /** Delivery attempts per order (demo only, in-memory). Counted before any failure, so tests can check retries. */
    private final Map<Long, AtomicInteger> attempts = new ConcurrentHashMap<>();

    @RabbitListener(queues = RabbitConfig.ORDER_CREATED_QUEUE)
    public void onOrderCreated(OrderCreatedEvent event) {
        int attempt = attempts.computeIfAbsent(event.orderId(), k -> new AtomicInteger()).incrementAndGet();
        log.info("Received order.created for order {} (eventId={}, attempt {})", event.orderId(), event.eventId(), attempt);

        // Permanent failure: retrying cannot help, so the retry policy excludes this exception -> DLQ at once.
        if ("poison".equalsIgnoreCase(event.product())) {
            throw new AmqpRejectAndDontRequeueException("Cannot process product 'poison' -> dead-letter");
        }
        // Transient failure: fails twice, then succeeds -> the retry with backoff recovers it.
        if ("flaky".equalsIgnoreCase(event.product()) && attempt <= 2) {
            throw new IllegalStateException("Simulated transient failure, attempt " + attempt);
        }
        inventoryService.reserve(event);
    }

    @RabbitListener(queues = RabbitConfig.ORDER_CANCELLED_QUEUE)
    public void onOrderCancelled(OrderCancelledEvent event) {
        log.info("Received order.cancelled for order {} (eventId={})", event.orderId(), event.eventId());
        inventoryService.release(event);
    }

    /** How many times this order's OrderCreated was delivered (for tests and learning). */
    public int attemptsFor(Long orderId) {
        AtomicInteger count = attempts.get(orderId);
        return count == null ? 0 : count.get();
    }
}
